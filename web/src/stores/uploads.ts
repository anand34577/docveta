import { create } from "zustand";
import { ApiError, uploadDocument } from "@/lib/api";
import { invalidateDocuments, invalidateDocumentsLive, keys, queryClient } from "@/lib/queries";
import type { Document, Me } from "@/lib/types";

export type UploadStatus = "queued" | "uploading" | "done" | "duplicate" | "error";

export interface UploadItem {
  id: string;
  file: File;
  spaceId?: string;
  status: UploadStatus;
  progress: number;
  error?: string;
  doc?: Document;
  duplicateOf?: { id: string; title: string };
  /** Upload it although the same file is already in Docveta. */
  allowDuplicate?: boolean;
  controller?: AbortController;
}

interface UploadState {
  items: UploadItem[];
  add: (files: File[], spaceId?: string, source?: string) => void;
  /** Files waiting for the person to choose a space. */
  pending: { files: File[]; source?: string } | null;
  /** Start uploading, asking which space first when there is a choice. */
  request: (files: File[], source?: string) => void;
  choose: (spaceId: string, remember: boolean) => void;
  cancelChoice: () => void;
  retry: (id: string, allowDuplicate?: boolean) => void;
  /** Every file that failed again, or every duplicate anyway. */
  retryAll: (status: "error" | "duplicate") => void;
  remove: (id: string) => void;
  /** Stops tracking every file with this outcome. */
  removeAll: (status: "error" | "duplicate") => void;
  /** Stops what is uploading or waiting; finished files stay listed. */
  cancelAll: () => void;
  clearFinished: () => void;
}

const CONCURRENCY = 3;
let seq = 0;
const sources = new Map<string, string>();

const ASK_KEY = "docveta.uploadAsk"; // "0" once someone ticks "always upload here"
const LAST_KEY = "docveta.uploadSpace";
export const shouldAsk = () => {
  try {
    return localStorage.getItem(ASK_KEY) !== "0";
  } catch {
    return true;
  }
};

const isActive = (i: UploadItem) => i.status === "queued" || i.status === "uploading";
export const activeUploads = (items: UploadItem[]) => items.filter(isActive).length;

export const useUploads = create<UploadState>((set, get) => {
  const update = (id: string, patch: Partial<UploadItem>) =>
    set((s) => ({ items: s.items.map((i) => (i.id === id ? { ...i, ...patch } : i)) }));

  const pump = () => {
    const { items } = get();
    const active = items.filter((i) => i.status === "uploading").length;
    const next = items.filter((i) => i.status === "queued").slice(0, Math.max(0, CONCURRENCY - active));
    next.forEach((item) => void run(item));
  };

  const run = async (item: UploadItem) => {
    const controller = new AbortController();
    update(item.id, { status: "uploading", progress: 0, error: undefined, controller });
    try {
      const doc = await uploadDocument<Document>({
        file: item.file,
        spaceId: item.spaceId,
        allowDuplicate: item.allowDuplicate,
        source: sources.get(item.id),
        signal: controller.signal,
        onProgress: (p) => update(item.id, { progress: p }),
      });
      update(item.id, { status: "done", progress: 1, doc, controller: undefined });
      // With more on the way the lists catch up every couple of seconds, not after each file.
      if (activeUploads(get().items)) invalidateDocumentsLive(queryClient);
      else invalidateDocuments(queryClient);
    } catch (e) {
      if ((e as Error).name === "AbortError") {
        set((s) => ({ items: s.items.filter((i) => i.id !== item.id) }));
      } else if (e instanceof ApiError && e.code === "duplicate_document") {
        update(item.id, {
          status: "duplicate",
          error: e.message,
          duplicateOf: { id: String(e.extra.document_id), title: String(e.extra.title) },
          controller: undefined,
        });
      } else {
        update(item.id, { status: "error", error: (e as Error).message, controller: undefined });
      }
    } finally {
      pump();
    }
  };

  return {
    items: [],
    pending: null,
    request: (files, source) => {
      const me = queryClient.getQueryData<Me>(keys.me);
      const writable = (me?.spaces ?? []).filter((s) => s.role !== "viewer");
      let last: string | null = null;
      try {
        last = localStorage.getItem(LAST_KEY);
      } catch {
        /* private mode */
      }
      if (writable.length <= 1 || (!shouldAsk() && writable.some((s) => s.id === last))) {
        get().add(files, writable.length <= 1 ? writable[0]?.id : last ?? undefined, source);
      } else set({ pending: { files, source } });
    },
    choose: (spaceId, remember) => {
      const p = get().pending;
      if (!p) return;
      try {
        localStorage.setItem(LAST_KEY, spaceId);
        localStorage.setItem(ASK_KEY, remember ? "0" : "1");
      } catch {
        /* private mode */
      }
      set({ pending: null });
      get().add(p.files, spaceId, p.source);
    },
    cancelChoice: () => set({ pending: null }),
    add: (files, spaceId, source) => {
      const items = files.map<UploadItem>((file) => {
        const id = `u${++seq}`;
        if (source) sources.set(id, source);
        return { id, file, spaceId, status: "queued", progress: 0 };
      });
      set((s) => ({ items: [...s.items, ...items] }));
      pump();
    },
    retry: (id, allowDuplicate) => {
      const before = get().items.find((i) => i.id === id)?.allowDuplicate;
      update(id, { status: "queued", progress: 0, error: undefined, duplicateOf: undefined, allowDuplicate: allowDuplicate ?? before });
      pump();
    },
    retryAll: (status) => {
      set((s) => ({
        items: s.items.map((i) => (i.status === status ? { ...i, status: "queued", progress: 0, error: undefined, duplicateOf: undefined, allowDuplicate: i.allowDuplicate || status === "duplicate" } : i)),
      }));
      pump();
    },
    removeAll: (status) => set((s) => ({ items: s.items.filter((i) => i.status !== status) })),
    cancelAll: () => {
      const active = get().items.filter(isActive);
      set((s) => ({ items: s.items.filter((i) => !isActive(i)) }));
      active.forEach((i) => i.controller?.abort());
    },
    remove: (id) => {
      const item = get().items.find((i) => i.id === id);
      item?.controller?.abort();
      set((s) => ({ items: s.items.filter((i) => i.id !== id) }));
    },
    clearFinished: () => set((s) => ({ items: s.items.filter(isActive) })),
  };
});
