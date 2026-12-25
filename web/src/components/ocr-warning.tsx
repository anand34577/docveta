import * as React from "react";
import { Link, useLocation } from "@tanstack/react-router";
import { AlertTriangle, X } from "lucide-react";
import { useStats } from "@/lib/queries";
import { useCurrentUser } from "@/components/app-shell";

const KEY = "docveta.ocr-warning-hidden-until";
const hiddenUntil = () => {
  try {
    return Number(localStorage.getItem(KEY)) || 0;
  } catch {
    return 0;
  }
};

/** Shown when nothing can read scanned text: uploads still work, but scans wait in the queue. */
export function OcrWarning() {
  const stats = useStats();
  const me = useCurrentUser();
  const [hidden, setHidden] = React.useState(() => hiddenUntil() > Date.now());
  const path = useLocation({ select: (l) => l.pathname });
  // Where scans are added and looked for; settings and single documents stay free of it.
  const here = path === "/" || path === "/inbox" || path === "/documents";
  if (!here || hidden || !stats.data || stats.data.ocr_available !== false) return null;
  const dismiss = () => {
    try {
      localStorage.setItem(KEY, String(Date.now() + 7 * 864e5)); // back in a week if still not set up
    } catch {
      /* private mode: hidden until reload */
    }
    setHidden(true);
  };
  return (
    <div role="status" className="flex items-start gap-3 border-b border-warning/30 bg-warning-soft page-x py-2.5 text-sm text-warning">
      <AlertTriangle className="mt-0.5 size-4 shrink-0" />
      <p className="flex-1">
        <span className="font-medium">Scans and photos can't be searched yet.</span> <span className="hidden sm:inline">Nothing is set up to read their text. Most PDFs work already. </span>
        {me.is_admin ? (
          <Link to="/admin/$section" params={{ section: "processing" }} className="font-medium underline underline-offset-2">
            Set up text reading
          </Link>
        ) : (
          "Ask your administrator to set it up."
        )}
      </p>
      <button type="button" onClick={dismiss} aria-label="Hide for a week" title="Hide for a week" className="-my-1 -mr-1 rounded-md p-1 hover:bg-warning/15">
        <X className="size-4" />
      </button>
    </div>
  );
}
