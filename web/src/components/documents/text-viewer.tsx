import * as React from "react";
import { Spinner } from "@/components/ui/misc";

/** A text file, shown as it reads. */
export function TextViewer({ url }: { url: string }) {
  const [text, setText] = React.useState<string | null>(null);
  React.useEffect(() => {
    // Stepping quickly through documents (J / K) mustn't show an earlier one's text.
    const ctl = new AbortController();
    setText(null);
    fetch(url, { credentials: "same-origin", signal: ctl.signal })
      .then((r) => (r.ok ? r.text() : Promise.reject(new Error(String(r.status)))))
      .then(setText)
      .catch(() => !ctl.signal.aborted && setText("Couldn't load the file."));
    return () => ctl.abort();
  }, [url]);
  if (text === null) return <div className="flex h-full items-center justify-center"><Spinner /></div>;
  return (
    <div className="h-full overflow-auto scrollbar-thin bg-surface-3 p-4">
      <pre className="mx-auto max-w-3xl whitespace-pre-wrap rounded-md bg-surface p-6 font-mono text-[13px] leading-relaxed shadow-md">{text}</pre>
    </div>
  );
}
