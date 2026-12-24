import type { Document } from "./types";
import { browserImage, fileKind } from "./utils";

/** The copy of a document a browser can show, and so print; null when there is none. */
function printable(doc: Document): { url: string; kind: "pdf" | "image" | "text" } | null {
  const file = (kind: string) => `/api/v1/documents/${doc.id}/file?kind=${kind}&v=${doc.version}`;
  const kind = fileKind(doc.mime_type);
  if (doc.has_derived) return { url: file("derived"), kind: kind === "image" ? "image" : "pdf" };
  if (kind === "pdf" || kind === "text") return { url: file("original"), kind };
  if (kind === "image" && browserImage(doc.mime_type)) return { url: file("original"), kind };
  return doc.has_archive ? { url: file("archive"), kind: "pdf" } : null;
}

export const canPrint = (doc: Document) => printable(doc) !== null;

/**
 * Opens the print dialog for a document (not for the app's page around it). Phones, and browsers
 * that won't print a PDF from inside a page, get the file in a new tab, which has its own print.
 */
export async function printDocument(doc: Document): Promise<void> {
  const target = printable(doc);
  if (!target) throw new Error("This file type can't be printed from the browser. Download it instead.");
  if (window.matchMedia("(pointer: coarse)").matches) {
    window.open(target.url, "_blank", "noopener");
    return;
  }
  document.querySelector("iframe[data-print]")?.remove();
  const frame = document.createElement("iframe");
  frame.dataset.print = "";
  frame.title = "Print";
  // Not display:none: some browsers print nothing from a frame without a layout.
  frame.style.cssText = "position:fixed;right:0;bottom:0;width:1px;height:1px;border:0;opacity:0;pointer-events:none";
  const loaded = new Promise<void>((resolve, reject) => {
    frame.onload = () => resolve();
    frame.onerror = () => reject(new Error("The document couldn't be loaded"));
  });
  if (target.kind === "pdf") frame.src = target.url;
  document.body.append(frame);
  if (target.kind === "pdf") await loaded;
  else await fill(frame.contentDocument!, target, doc.title);
  try {
    frame.contentWindow!.focus();
    frame.contentWindow!.print();
  } catch {
    window.open(target.url, "_blank", "noopener");
  }
}

/** A plain page holding just the picture (fitted to the paper) or the text. */
async function fill(page: globalThis.Document, target: { url: string; kind: string }, title: string) {
  page.title = title;
  if (target.kind === "image") {
    const img = page.createElement("img");
    img.src = target.url;
    img.style.cssText = "display:block;margin:auto;max-width:100%;max-height:100vh";
    page.body.style.margin = "0";
    page.body.append(img);
    await img.decode();
    return;
  }
  const res = await fetch(target.url, { credentials: "same-origin" });
  if (!res.ok) throw new Error("The document couldn't be loaded");
  const pre = page.createElement("pre");
  pre.style.cssText = "white-space:pre-wrap;font:11pt/1.5 monospace";
  pre.textContent = await res.text();
  page.body.append(pre);
}
