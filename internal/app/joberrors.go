package app

import (
	"context"
	"fmt"
	"time"

	"github.com/riverqueue/river"
	"github.com/riverqueue/river/rivertype"
)

// jobErrors tells people when background work on their document has failed for good.
type jobErrors struct{ a *App }

func (h jobErrors) HandleError(ctx context.Context, job *rivertype.JobRow, err error) *river.ErrorHandlerResult {
	if job.Attempt < job.MaxAttempts {
		return nil // it will be tried again
	}
	// The job's own time may be used up: that can be why it failed.
	ctx, cancel := context.WithTimeout(context.WithoutCancel(ctx), 30*time.Second)
	defer cancel()
	h.a.Log.Error("job failed for good", "kind", job.Kind, "job", job.ID, "err", err)
	if e := h.a.Pipeline.GiveUp(ctx, job.Kind, job.EncodedArgs); e != nil {
		h.a.Log.Error("mark document failed", "job", job.ID, "err", e)
	}
	return nil
}

func (h jobErrors) HandlePanic(ctx context.Context, job *rivertype.JobRow, v any, _ string) *river.ErrorHandlerResult {
	return h.HandleError(ctx, job, fmt.Errorf("panic: %v", v))
}
