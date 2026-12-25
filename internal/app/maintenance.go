package app

import (
	"context"
	"hash/maphash"
	"slices"
	"time"

	"github.com/google/uuid"
	"github.com/jackc/pgx/v5"
	"github.com/jackc/pgx/v5/pgxpool"
	"github.com/riverqueue/river"

	"github.com/anand34577/docveta/internal/jobs"
	"github.com/anand34577/docveta/internal/platform/db"
)

// MaintenanceWorker runs periodic housekeeping: trash purge, session cleanup, temp
// cleanup, worker offline alerts, low-storage alerts and blob garbage collection.
type MaintenanceWorker struct {
	river.WorkerDefaults[jobs.MaintenanceArgs]
	A *App
}

func (w *MaintenanceWorker) Timeout(*river.Job[jobs.MaintenanceArgs]) time.Duration {
	return 30 * time.Minute
}

func (w *MaintenanceWorker) Work(ctx context.Context, _ *river.Job[jobs.MaintenanceArgs]) error {
	a := w.A
	log := a.Log.With("job", "maintenance")
	if n, err := a.Documents.PurgeExpired(ctx, time.Now().Add(-a.Cfg.TrashRetention)); err != nil {
		log.Error("purge trash", "err", err)
	} else if n > 0 {
		log.Info("purged expired trash", "documents", n)
	}
	if err := a.Identity.CleanupSessions(ctx); err != nil {
		log.Error("cleanup sessions", "err", err)
	}
	if n, err := pruneNotifications(ctx, a.Pool); err != nil {
		log.Error("prune notifications", "err", err)
	} else if n > 0 {
		log.Info("removed old notifications", "count", n)
	}
	a.FS.CleanTemp(24 * time.Hour)
	a.Uploads.Cleanup(ctx)
	if err := w.workerAlerts(ctx); err != nil {
		log.Error("worker alerts", "err", err)
	}
	w.storageAlert(ctx)
	if n, err := a.CustomFields.SendDue(ctx, a.Queue); err != nil {
		log.Error("date reminders", "err", err)
	} else if n > 0 {
		log.Info("sent date reminders", "count", n)
	}
	if n, err := a.sendDigests(ctx); err != nil {
		log.Error("weekly summaries", "err", err)
	} else if n > 0 {
		log.Info("sent weekly summaries", "count", n)
	}
	if err := w.gcBlobs(ctx); err != nil {
		log.Error("blob gc", "err", err)
	}
	// pgvector installed after documents were embedded: copy their vectors over, a slice per run.
	if n, err := a.AI.BackfillVectors(ctx, 20000); err != nil {
		log.Error("copy vectors to pgvector", "err", err)
	} else if n > 0 {
		log.Info("copied vectors to pgvector", "chunks", n)
	}
	return nil
}

func (w *MaintenanceWorker) workerAlerts(ctx context.Context) error {
	a := w.A
	cfg, _ := a.Pipeline.Settings(ctx, systemPrincipal())
	rows, err := a.Pool.Query(ctx, `UPDATE workers SET offline_notified=true
		WHERE enabled AND NOT offline_notified AND last_seen_at IS NOT NULL AND last_seen_at < now() - make_interval(mins => $1)
		RETURNING name`, cfg.WorkerOfflineMinutes)
	if err != nil {
		return err
	}
	names, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return err
	}
	for _, n := range names {
		_ = a.Queue.Emit(ctx, jobs.Event{Type: "worker.offline", Title: "Processing worker \"" + n + "\" is offline",
			Body: "Documents waiting for text recognition will be delayed until it's back, or until a fallback engine takes over.",
			Link: "/admin/processing", Severity: "warning", ToAdmins: true})
	}
	return nil
}

// storageAlert warns admins at most once a day when free space is low.
func (w *MaintenanceWorker) storageAlert(ctx context.Context) {
	a := w.A
	free := a.Store.FreeBytes()
	if free < 0 || free > 5<<30 {
		return
	}
	var last time.Time
	if ok, _ := a.Settings.Get(ctx, "maintenance.storage_alert_at", &last); ok && time.Since(last) < 24*time.Hour {
		return
	}
	_ = a.Settings.Set(ctx, "maintenance.storage_alert_at", time.Now(), uuid.Nil)
	_ = a.Queue.Emit(ctx, jobs.Event{Type: "storage.low", Title: "Docveta is running low on disk space",
		Body: "Less than 5 GB is free where documents are stored. Free up space or add storage soon.", Link: "/admin/system",
		Severity: "warning", ToAdmins: true})
}

// pruneNotifications removes in-app notifications older than half a year, a batch at a time:
// each processed document can notify everyone in its space, so kept forever they only grow.
func pruneNotifications(ctx context.Context, pool *pgxpool.Pool) (int64, error) {
	const batch = 5000
	var total int64
	for {
		tag, err := pool.Exec(ctx, `DELETE FROM notifications WHERE id IN (
			SELECT id FROM notifications WHERE created_at < now() - interval '180 days' LIMIT $1)`, batch)
		if err != nil {
			return total, err
		}
		total += tag.RowsAffected()
		if tag.RowsAffected() < batch {
			return total, nil
		}
	}
}

// blobGCGrace keeps blobs for a while after nothing points to them any more, so backups (DB
// first, then blobs) are always consistent, and in-flight uploads are never collected.
const blobGCGrace = 7 * 24 * time.Hour

// supersededRuns are the OCR runs whose task results nothing will read again. A failed run
// that is still the document's latest isn't one: retrying its failed tasks merges their new
// result with the pages its other tasks (embedded text, pages that worked) already have.
const supersededRuns = `SELECT r.id FROM ocr_runs r WHERE NOT r.is_current AND (r.status IN ('done','cancelled')
	OR EXISTS (SELECT 1 FROM ocr_runs n WHERE n.document_id = r.document_id AND (n.created_at, n.id) > (r.created_at, r.id)))`

func (w *MaintenanceWorker) gcBlobs(ctx context.Context) error {
	a := w.A
	var last time.Time
	if ok, _ := a.Settings.Get(ctx, "maintenance.blob_gc_at", &last); ok && time.Since(last) < 24*time.Hour {
		return nil
	}
	refs, err := referencedBlobHashes(ctx, a.Pool)
	if err != nil {
		return err
	}
	cutoff := time.Now().Add(-blobGCGrace)
	since, err := orphanBlobs(ctx, a.Pool)
	if err != nil {
		return err
	}
	removed := 0
	orphans := []string{}
	err = a.Store.Walk(ctx, func(key string, mod time.Time) error {
		if _, ok := slices.BinarySearch(refs, maphash.String(blobSeed, key)); ok {
			return nil
		}
		// A file's age says when it was stored (or uploaded again), not when its last document
		// went: that is counted from the first time it is found here.
		if t, known := since[key]; !known || t.After(cutoff) || mod.After(cutoff) {
			orphans = append(orphans, key)
			return nil
		}
		if err := a.Store.Delete(ctx, key); err != nil {
			return err
		}
		removed++
		return nil
	})
	if err != nil {
		return err
	}
	if err := db.InTx(ctx, a.Pool, func(tx pgx.Tx) error {
		if _, err := tx.Exec(ctx, `DELETE FROM orphan_blobs WHERE NOT (blob_key = ANY($1))`, orphans); err != nil {
			return err
		}
		_, err := tx.Exec(ctx, `INSERT INTO orphan_blobs (blob_key) SELECT unnest($1::text[]) ON CONFLICT DO NOTHING`, orphans)
		return err
	}); err != nil {
		return err
	}
	// Old OCR task results of superseded runs are no longer needed once a newer run is current.
	if _, err := a.Pool.Exec(ctx, `UPDATE processing_tasks SET result_blob_key=NULL
		WHERE result_blob_key IS NOT NULL AND finished_at < now() - interval '30 days'
		  AND ocr_run_id IN (`+supersededRuns+`)`); err != nil {
		return err
	}
	if _, err := a.Pool.Exec(ctx, `DELETE FROM processing_tasks WHERE status IN ('done','cancelled') AND finished_at < now() - interval '90 days'
		AND ocr_run_id IN (`+supersededRuns+`)`); err != nil {
		return err
	}
	if removed > 0 {
		a.Log.Info("blob gc", "removed", removed)
	}
	return a.Settings.Set(ctx, "maintenance.blob_gc_at", time.Now(), uuid.Nil)
}

// orphanBlobs returns the blobs earlier runs found unreferenced, and since when.
func orphanBlobs(ctx context.Context, pool *pgxpool.Pool) (map[string]time.Time, error) {
	rows, err := pool.Query(ctx, `SELECT blob_key, since FROM orphan_blobs`)
	if err != nil {
		return nil, err
	}
	out := map[string]time.Time{}
	var k string
	var t time.Time
	_, err = pgx.ForEachRow(rows, []any{&k, &t}, func() error { out[k] = t; return nil })
	return out, err
}

// referencedBlobsSQL lists every blob key the database still points to (files, OCR results).
const referencedBlobsSQL = `SELECT blob_key FROM document_files
		UNION SELECT result_blob_key FROM processing_tasks WHERE result_blob_key IS NOT NULL
		UNION SELECT result_blob_key FROM ocr_runs WHERE result_blob_key IS NOT NULL
		UNION SELECT payload->>'ocr_result_key' FROM processing_tasks WHERE payload ? 'ocr_result_key'`

var blobSeed = maphash.MakeSeed()

// referencedBlobHashes returns the referenced blob keys as sorted 64-bit hashes, read as they
// stream in: a million documents' keys take 30 MB this way instead of several hundred. A
// collision can only keep an unused file, never remove one in use.
func referencedBlobHashes(ctx context.Context, pool *pgxpool.Pool) ([]uint64, error) {
	rows, err := pool.Query(ctx, referencedBlobsSQL)
	if err != nil {
		return nil, err
	}
	defer rows.Close()
	var hs []uint64
	for rows.Next() {
		var k string
		if err := rows.Scan(&k); err != nil {
			return nil, err
		}
		hs = append(hs, maphash.String(blobSeed, k))
	}
	if err := rows.Err(); err != nil {
		return nil, err
	}
	slices.Sort(hs)
	return hs, nil
}

// ReferencedBlobs returns every blob key the database still points to. Used by `docveta doctor`.
func ReferencedBlobs(ctx context.Context, pool *pgxpool.Pool) (map[string]struct{}, error) {
	rows, err := pool.Query(ctx, referencedBlobsSQL)
	if err != nil {
		return nil, err
	}
	keys, err := pgx.CollectRows(rows, pgx.RowTo[string])
	if err != nil {
		return nil, err
	}
	refs := make(map[string]struct{}, len(keys))
	for _, k := range keys {
		refs[k] = struct{}{}
	}
	return refs, nil
}
