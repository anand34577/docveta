import { Link, type ErrorComponentProps } from "@tanstack/react-router";
import { RefreshCw, TriangleAlert } from "lucide-react";
import { errorMessage } from "@/lib/api";
import { Button } from "@/components/ui/button";
import { EmptyState } from "@/components/ui/misc";

/** Pages load on demand; after an update the server no longer has the parts an open tab asks for. */
const isMissingPart = (e: unknown) => /dynamically imported module|module script|preload CSS/i.test(errorMessage(e));

/** Shown in place of a page that broke, so the rest of the app (or a reload) is still at hand. */
export function ErrorPage({ error }: ErrorComponentProps) {
  const outdated = isMissingPart(error);
  return (
    <div role="alert">
      <EmptyState
        icon={outdated ? <RefreshCw /> : <TriangleAlert />}
        title={outdated ? "This page couldn't be loaded" : "Something went wrong on this page"}
        className="min-h-[60vh]"
        action={
          <div className="flex gap-2">
            <Button variant="primary" onClick={() => window.location.reload()}>
              Reload
            </Button>
            <Button asChild>
              <Link to="/">Go home</Link>
            </Button>
          </div>
        }
      >
        {outdated ? "Docveta may have been updated since you opened it, or the connection dropped. Reloading usually fixes it." : `Your documents are safe. Reload to try again. (${errorMessage(error)})`}
      </EmptyState>
    </div>
  );
}
