import * as React from "react";
import { useQueryClient } from "@tanstack/react-query";
import { CheckCheck, Combine, Download, FilePenLine, FolderInput, FolderMinus, Library, MoreHorizontal, RotateCcw, RotateCw, Sparkles, Tag, Trash2, X } from "lucide-react";
import { toast } from "sonner";
import { api, downloadZip, errorMessage, ZIP_MAX } from "@/lib/api";
import { docParams, invalidateDocuments, useAIEnabled, useTaxonomy } from "@/lib/queries";
import { useSelection } from "@/stores/ui";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent, DialogFooter, DropdownMenu, DropdownMenuContent, DropdownMenuItem, DropdownMenuTrigger } from "@/components/ui/overlay";
import { Field, Input, Select } from "@/components/ui/input";
import { SuggestInput } from "@/components/ui/suggest-input";
import { DateInput } from "@/components/ui/date-input";
import { Checkbox, TagChip, useScrollEdges } from "@/components/ui/misc";
import { confirm } from "@/components/ui/confirm";
import { useCurrentUser } from "@/components/app-shell";
import { compareNames, formatCount, overlayOpen, spaceLabel } from "@/lib/utils";
import type { Collection, DocQuery, Document, DocumentList, TaxonomyKind } from "@/lib/types";
import { AddToCollectionDialog } from "@/components/collections";

interface BulkResult {
  succeeded: number;
  failed: { id: string; message: string }[];
}

/** Documents per request: each takes a few milliseconds, and a request must finish before a proxy gives up on it. */
const BULK_CHUNK = 500;

/** Runs a bulk action a chunk at a time, saying how far it got when there are many. */
async function bulkInChunks(ids: string[], action: string, update: Record<string, unknown>, progress?: string | number): Promise<BulkResult> {
  const res: BulkResult = { succeeded: 0, failed: [] };
  for (let i = 0; i < ids.length; i += BULK_CHUNK) {
    const r = await api.post<BulkResult>("/documents/bulk", { ids: ids.slice(i, i + BULK_CHUNK), action, update });
    res.succeeded += r.succeeded;
    res.failed.push(...r.failed);
    if (progress !== undefined) toast.loading(`${Math.min(i + BULK_CHUNK, ids.length).toLocaleString()} of ${ids.length.toLocaleString()} done…`, { id: progress });
  }
  return res;
}

/** The most documents "Select all" picks: beyond this, narrow the list down first. */
const SELECT_MAX = 5000;

/** Every document the list matches (up to SELECT_MAX), not just the ones scrolled to so far. */
async function matchingIds(query: DocQuery): Promise<string[]> {
  const ids = new Set<string>();
  let cursor: string | null | undefined;
  do {
    const page: DocumentList = await api.get("/documents", { ...docParams(query, cursor), limit: 200, total: "false" });
    for (const d of page.items) ids.add(d.id);
    cursor = page.next_cursor;
  } while (cursor && ids.size < SELECT_MAX);
  return [...ids].slice(0, SELECT_MAX);
}

interface BulkBarProps {
  items: Document[]; // loaded so far
  total?: number; // all that match
  query: DocQuery;
  trash?: boolean;
  collection?: Collection;
}

/** Floating action bar for selected documents. */
export function BulkBar({ items, total, query, trash, collection }: BulkBarProps) {
  const { ids, clear, set } = useSelection();
  const qc = useQueryClient();
  const [dialog, setDialog] = React.useState<null | "details" | "tags" | "move" | "merge" | "collect">(null);
  const [selecting, setSelecting] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const bar = useScrollEdges<HTMLDivElement>();
  const selected = items.filter((d) => ids.has(d.id));
  const ai = useAIEnabled().data;
  const n = ids.size;

  React.useEffect(() => () => clear(), [clear]);
  React.useEffect(() => {
    // Esc clears the selection, unless it's closing one of the bar's dialogs or a menu.
    const onKey = (e: KeyboardEvent) => e.key === "Escape" && n > 0 && !dialog && !overlayOpen() && clear();
    window.addEventListener("keydown", onKey);
    return () => window.removeEventListener("keydown", onKey);
  }, [n, clear, dialog]);

  const shown = JSON.stringify(query);
  const shownNow = React.useRef(shown);
  shownNow.current = shown;

  if (n === 0) return null;

  const selectable = Math.min(Math.max(total ?? 0, items.length), SELECT_MAX);
  const selectAll = async () => {
    if (selectable <= items.length) return set(items.slice(0, selectable).map((d) => d.id));
    setSelecting(true);
    try {
      const all = await matchingIds(query);
      // The list may have changed, or the selection been cleared, while asking.
      if (shownNow.current === shown && useSelection.getState().ids.size > 0) set(all);
    } catch (e) {
      toast.error(errorMessage(e));
    } finally {
      setSelecting(false);
    }
  };

  const run = async (action: string, update?: Record<string, unknown>, success?: string) => {
    setBusy(true);
    const chosen = [...ids];
    const progress = chosen.length > BULK_CHUNK ? toast.loading("Working…") : undefined;
    try {
      const res = await bulkInChunks(chosen, action, update ?? {}, progress);
      if (progress !== undefined) toast.dismiss(progress);
      invalidateDocuments(qc);
      // Moving to Trash is the bulk action that's easiest to hit by mistake: offer the way back.
      const undo =
        action === "trash" && res.succeeded > 0
          ? {
              label: "Undo",
              onClick: () => {
                const failed = new Set(res.failed.map((f) => f.id));
                bulkInChunks(chosen.filter((id) => !failed.has(id)), "restore", {}).then(
                  () => invalidateDocuments(qc),
                  (e) => toast.error(errorMessage(e)),
                );
              },
            }
          : undefined;
      if (res.failed.length) toast.warning(`${res.succeeded} done, ${res.failed.length} failed`, { description: res.failed[0].message, action: undo });
      else toast.success(success ?? `Updated ${res.succeeded} document${res.succeeded === 1 ? "" : "s"}`, { action: undo });
      clear();
      setDialog(null);
    } catch (e) {
      // Chunks done before the failure stay done: show them.
      toast.error(errorMessage(e), { id: progress });
      invalidateDocuments(qc);
    } finally {
      setBusy(false);
    }
  };

  return (
    <>
      <div ref={bar} className="fixed inset-x-3 bottom-20 z-40 mx-auto flex max-w-3xl items-center gap-1 scroll-x rounded-xl border border-border bg-surface p-1.5 shadow-lg animate-pop lg:bottom-6">
        <Button size="sm" variant="ghost" onClick={clear} aria-label="Clear selection">
          <X />
        </Button>
        <span className="whitespace-nowrap px-1 text-sm font-medium">{formatCount(n)} selected</span>
        {selectable > n && (
          <Button size="sm" variant="link" className="px-2" loading={selecting} onClick={selectAll}>
            {(total ?? 0) > SELECT_MAX ? "Select first" : "Select all"} {formatCount(selectable)}
          </Button>
        )}
        <div className="flex-1" />
        {trash ? (
          <>
            <Button size="sm" variant="ghost" loading={busy} onClick={() => run("restore", undefined, "Restored")}>
              <RotateCcw /> Restore
            </Button>
            <Button
              size="sm"
              variant="danger-ghost"
              onClick={async () => {
                if (await confirm({ title: `Delete ${n} document${n > 1 ? "s" : ""} forever?`, body: "This can't be undone.", confirmLabel: "Delete forever", destructive: true }))
                  void run("purge", undefined, "Deleted permanently");
              }}
            >
              <Trash2 /> Delete forever
            </Button>
          </>
        ) : (
          <>
            <Button size="sm" variant="ghost" loading={busy} onClick={() => run("update", { inbox: false }, "Marked as reviewed")}>
              <CheckCheck /> <span className="hidden sm:inline">Reviewed</span>
            </Button>
            <Button size="sm" variant="ghost" onClick={() => setDialog("tags")}>
              <Tag /> <span className="hidden sm:inline">Tags</span>
            </Button>
            <Button size="sm" variant="ghost" onClick={() => setDialog("details")} title="Set the sender, type, date or place of all of them">
              <FilePenLine /> <span className="hidden sm:inline">Details</span>
            </Button>
            {n === 1 ? (
              <Button size="sm" variant="ghost" asChild>
                <a href={`/api/v1/documents/${[...ids][0]}/file?kind=original&download=1`} aria-label="Download" title="Download">
                  <Download />
                </a>
              </Button>
            ) : (
              <Button
                size="sm"
                variant="ghost"
                aria-label={`Download ${n} documents as a ZIP file`}
                title="Download as one ZIP file"
                onClick={() => {
                  if (n > ZIP_MAX) return void toast.error(`Choose up to ${ZIP_MAX} documents for one download.`);
                  downloadZip([...ids]);
                  toast.success(`Preparing a ZIP of ${n} documents`, { description: "The download starts in a moment." });
                }}
              >
                <Download /> <span className="hidden sm:inline">ZIP</span>
              </Button>
            )}
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button size="sm" variant="ghost" aria-label="More actions" title="More actions">
                  <MoreHorizontal />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent>
                <DropdownMenuItem onSelect={() => setDialog("collect")}>
                  <Library /> Add to collection
                </DropdownMenuItem>
                <DropdownMenuItem onSelect={() => setDialog("move")}>
                  <FolderInput /> Move to another space
                </DropdownMenuItem>
                {n > 1 && selected.length === n && selected.every((d) => d.mime_type === "application/pdf" || d.mime_type.startsWith("image/")) && (
                  <DropdownMenuItem onSelect={() => setDialog("merge")}>
                    <Combine /> Merge into one PDF
                  </DropdownMenuItem>
                )}
                {collection?.can_edit && (
                  <DropdownMenuItem
                    onSelect={async () => {
                      try {
                        const r = await api.post<{ count: number }>(`/collections/${collection.id}/documents/remove`, { ids: [...ids] });
                        invalidateDocuments(qc);
                        qc.invalidateQueries({ queryKey: ["collections"] });
                        toast.success(`Took ${r.count} out of ${collection.name}`, { description: "The documents themselves are still in your library." });
                        clear();
                      } catch (e) {
                        toast.error(errorMessage(e));
                      }
                    }}
                  >
                    <FolderMinus /> Remove from {collection.name}
                  </DropdownMenuItem>
                )}
                {ai?.chat && (
                  <DropdownMenuItem onSelect={() => run("suggest", undefined, `Asked AI to suggest tags, type and sender for ${n} document${n === 1 ? "" : "s"}. Suggestions appear on each document.`)}>
                    <Sparkles /> Suggest tags & type with AI
                  </DropdownMenuItem>
                )}
                <DropdownMenuItem
                  onSelect={async () => {
                    if (await confirm({ title: `Process ${n} document${n === 1 ? "" : "s"} again?`, body: "Text is read again from the original file, then tags and details are suggested again.", confirmLabel: "Process again" }))
                      void run("reprocess", undefined, `Processing ${n} document${n === 1 ? "" : "s"} again`);
                  }}
                >
                  <RotateCw /> Process again
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
            <Button size="sm" variant="danger-ghost" loading={busy} aria-label="Move to Trash" onClick={() => run("trash", undefined, `Moved ${n} to Trash`)}>
              <Trash2 /> <span className="hidden sm:inline">Move to Trash</span>
            </Button>
          </>
        )}
      </div>
      {dialog === "tags" && <TagsDialog busy={busy} onClose={() => setDialog(null)} onApply={(add, remove) => run("update", { add_tag_names: add, remove_tag_names: remove })} />}
      {dialog === "details" && <DetailsDialog count={n} busy={busy} onClose={() => setDialog(null)} onApply={(update) => run("update", update)} />}
      {dialog === "merge" && <MergeDialog ids={[...ids]} titleHint={selected[0]?.title ?? ""} onClose={() => setDialog(null)} onDone={() => { invalidateDocuments(qc); clear(); setDialog(null); }} />}
      {dialog === "collect" && <AddToCollectionDialog ids={[...ids]} onClose={() => setDialog(null)} onDone={() => { clear(); setDialog(null); }} />}
      {dialog === "move" && <MoveDialog busy={busy} onClose={() => setDialog(null)} onApply={(space) => run("update", { space_id: space }, "Moved")} />}
    </>
  );
}

/** Tag names work across spaces: each document's own space gets the tag (created if missing). */
function TagsDialog({ busy, onClose, onApply }: { busy: boolean; onClose: () => void; onApply: (add: string[], remove: string[]) => void }) {
  const [add, setAdd] = React.useState<string[]>([]);
  const [remove, setRemove] = React.useState<string[]>([]);
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent title="Change tags" description="Works across spaces: each document gets the tag in its own space." size="sm">
        <div className="space-y-4">
          <TagNames label="Add tags" value={add} onChange={setAdd} placeholder="Type a tag and press Enter" />
          <TagNames label="Remove tags" value={remove} onChange={setRemove} placeholder="Type a tag to remove" />
        </div>
        <DialogFooter>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" loading={busy} disabled={!add.length && !remove.length} onClick={() => onApply(add, remove)}>
            Apply
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function TagNames({ label, value, onChange, placeholder }: { label: string; value: string[]; onChange: (v: string[]) => void; placeholder: string }) {
  const [text, setText] = React.useState("");
  const names = useNames("tags");
  const commit = (picked?: string) => {
    const n = (picked ?? text).trim().replace(/,$/, "").trim();
    if (n && !value.some((v) => v.toLowerCase() === n.toLowerCase())) onChange([...value, n]);
    setText("");
  };
  return (
    <div>
      <div className="mb-1.5 text-[13px] font-medium">{label}</div>
      {value.length > 0 && (
        <div className="mb-2 flex flex-wrap gap-1">
          {value.map((v) => (
            <TagChip key={v} name={v} onRemove={() => onChange(value.filter((x) => x !== v))} />
          ))}
        </div>
      )}
      <SuggestInput
        suggestions={names.filter((n) => !value.some((v) => v.toLowerCase() === n.toLowerCase()))}
        onPick={commit}
        value={text}
        placeholder={placeholder}
        onChange={(e) => (e.target.value.endsWith(",") ? commit(e.target.value) : setText(e.target.value))}
        onKeyDown={(e) => {
          if (e.key === "Enter") {
            e.preventDefault();
            commit();
          }
        }}
        onBlur={() => commit()}
      />
    </div>
  );
}

/** Sets the same sender, type, date or paper location on every selected document. Only what is filled in changes. */
function DetailsDialog({ count, busy, onClose, onApply }: { count: number; busy: boolean; onClose: () => void; onApply: (update: Record<string, unknown>) => void }) {
  const [sender, setSender] = React.useState("");
  const [type, setType] = React.useState("");
  const [date, setDate] = React.useState<string | null>(null);
  const [place, setPlace] = React.useState("");
  const [cleared, setCleared] = React.useState<Set<string>>(new Set());
  const senders = useNames("correspondents");
  const types = useNames("document-types");

  const values: Record<string, string | null> = { correspondent_name: sender.trim(), document_type_name: type.trim(), document_date: date, physical_location: place.trim() };
  const update: Record<string, string | null> = {};
  for (const [key, value] of Object.entries(values)) {
    if (cleared.has(key)) update[key] = null;
    else if (value) update[key] = value;
  }
  const row = (key: string, label: string, id: string, field: React.ReactNode) => (
    <div>
      <div className="mb-1.5 flex items-center justify-between gap-2 text-[13px]">
        <label htmlFor={id} className="font-medium">
          {label}
        </label>
        <label className="flex items-center gap-1.5 text-xs text-muted">
          <Checkbox
            checked={cleared.has(key)}
            aria-label={`Clear: ${label}`}
            onCheckedChange={(v) => {
              const next = new Set(cleared);
              if (v) next.add(key);
              else next.delete(key);
              setCleared(next);
            }}
          />
          Clear it
        </label>
      </div>
      {field}
    </div>
  );
  const placeholder = (key: string) => (cleared.has(key) ? "Will be cleared" : "Leave as it is");
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent title={`Edit ${formatCount(count)} document${count === 1 ? "" : "s"}`} description="Only what you fill in changes. New names are created for you." size="sm">
        <form
          onSubmit={(e) => {
            e.preventDefault();
            // A date that couldn't be read says so under its field; it must not be skipped quietly.
            const bad = e.currentTarget.querySelector<HTMLElement>('[aria-invalid="true"]');
            if (bad) bad.focus();
            else if (Object.keys(update).length) onApply(update);
            else toast("Fill in what should change, or tick Clear it.");
          }}
          className="space-y-4"
        >
          {row("correspondent_name", "Who are they from?", "bd-from", <SuggestInput id="bd-from" suggestions={senders} value={cleared.has("correspondent_name") ? "" : sender} disabled={cleared.has("correspondent_name")} maxLength={100} placeholder={placeholder("correspondent_name")} onChange={(e) => setSender(e.target.value)} />)}
          {row("document_type_name", "What are they?", "bd-type", <SuggestInput id="bd-type" suggestions={types} value={cleared.has("document_type_name") ? "" : type} disabled={cleared.has("document_type_name")} maxLength={100} placeholder={placeholder("document_type_name")} onChange={(e) => setType(e.target.value)} />)}
          {row("document_date", "Date on the documents", "bd-date", <DateInput id="bd-date" value={cleared.has("document_date") ? null : date} disabled={cleared.has("document_date")} placeholder={placeholder("document_date")} onChange={setDate} />)}
          {row("physical_location", "Where are the paper originals?", "bd-place", <Input id="bd-place" value={cleared.has("physical_location") ? "" : place} disabled={cleared.has("physical_location")} maxLength={200} placeholder={placeholder("physical_location")} onChange={(e) => setPlace(e.target.value)} />)}
          <DialogFooter>
            <Button onClick={onClose}>Cancel</Button>
            <Button type="submit" variant="primary" loading={busy}>
              Apply
            </Button>
          </DialogFooter>
        </form>
      </DialogContent>
    </Dialog>
  );
}

/** The names in use across all spaces, each once. */
function useNames(kind: TaxonomyKind): string[] {
  const all = useTaxonomy(kind);
  return React.useMemo(() => {
    const byKey = new Map((all.data ?? []).map((t) => [t.name.toLowerCase(), t.name]));
    return [...byKey.values()].sort(compareNames);
  }, [all.data]);
}

/** Combine the selected documents into one new PDF, in the order they were selected. */
function MergeDialog({ ids, titleHint, onClose, onDone }: { ids: string[]; titleHint: string; onClose: () => void; onDone: () => void }) {
  const [title, setTitle] = React.useState(`${titleHint} (merged)`);
  const [trash, setTrash] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const go = async () => {
    setBusy(true);
    try {
      await api.post("/documents/merge", { ids, title: title.trim(), trash_originals: trash });
      toast.success(`Merged ${ids.length} documents`);
      onDone();
    } catch (e) {
      toast.error(errorMessage(e));
    } finally {
      setBusy(false);
    }
  };
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent title={`Merge ${ids.length} documents`} description="Creates one new PDF with all their pages, one after another." size="sm">
        <div className="space-y-4">
          <Field label="Title of the new document" htmlFor="merge-title">
            <Input id="merge-title" value={title} onChange={(e) => setTitle(e.target.value)} autoFocus />
          </Field>
          <label className="flex items-center gap-2 text-sm">
            <Checkbox checked={trash} onCheckedChange={(v) => setTrash(v === true)} /> Move the originals to Trash afterwards
          </label>
        </div>
        <DialogFooter>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" loading={busy} disabled={!title.trim()} onClick={go}>
            Merge
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}

function MoveDialog({ busy, onClose, onApply }: { busy: boolean; onClose: () => void; onApply: (spaceId: string) => void }) {
  const me = useCurrentUser();
  const writable = me.spaces.filter((s) => s.role !== "viewer");
  const [space, setSpace] = React.useState(writable[0]?.id ?? "");
  return (
    <Dialog open onOpenChange={(o) => !o && onClose()}>
      <DialogContent title="Move to another space" description="Tags, correspondent and type are matched by name in the new space (created if missing)." size="sm">
        <Select value={space} onChange={(e) => setSpace(e.target.value)} aria-label="Space to move to">
          {writable.map((s) => (
            <option key={s.id} value={s.id}>
              {spaceLabel(s)}
            </option>
          ))}
        </Select>
        <DialogFooter>
          <Button onClick={onClose}>Cancel</Button>
          <Button variant="primary" loading={busy} onClick={() => onApply(space)}>
            Move
          </Button>
        </DialogFooter>
      </DialogContent>
    </Dialog>
  );
}
