import { ApiError } from "./api";
import type { DocPatch } from "./queries";
import type { Document } from "./types";

/** What a document has now for one field of a patch, in the patch's own terms. */
function current(doc: Document, field: string, patch: DocPatch): unknown {
  switch (field) {
    case "correspondent_id":
      return doc.correspondent?.id ?? null;
    case "document_type_id":
      return doc.document_type?.id ?? null;
    case "tag_ids":
      return doc.tags.map((t) => t.id).sort();
    case "space_id":
      return doc.space.id;
    case "custom_fields":
      return (doc.custom_fields ?? []).filter((f) => f.field_id in (patch.custom_fields ?? {}));
    default:
      return (doc as unknown as Record<string, unknown>)[field];
  }
}

/** Did someone change any of the fields this patch is about? */
export function sameFieldsChanged(before: Document, after: Document, patch: DocPatch): boolean {
  return Object.keys(patch).some((f) => JSON.stringify(current(before, f, patch)) !== JSON.stringify(current(after, f, patch)));
}

export interface SaveTo {
  /** The document as last loaded or saved. */
  latest: () => Document;
  send: (patch: DocPatch, version: number) => Promise<Document>;
  reload: () => Promise<Document>;
}

/**
 * Saves edits one after the other, each on top of the one before: sent side by side, the second
 * would be refused as if someone else had changed the document. When someone really has, the
 * edit still goes in unless it is about the very field they changed.
 */
export function saveQueue(to: SaveTo): (patch: DocPatch) => Promise<Document> {
  let last: Promise<unknown> = Promise.resolve();
  const save = async (patch: DocPatch) => {
    const before = to.latest();
    try {
      return await to.send(patch, before.version);
    } catch (e) {
      if (!(e instanceof ApiError) || e.status !== 412) throw e;
      const now = await to.reload();
      if (sameFieldsChanged(before, now, patch)) throw e;
      return to.send(patch, now.version);
    }
  };
  return (patch) => {
    const next = last.then(() => save(patch));
    last = next.catch(() => undefined); // one failed save doesn't hold up the next
    return next;
  };
}
