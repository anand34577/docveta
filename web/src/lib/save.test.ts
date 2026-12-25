import { expect, test } from "vitest";
import { ApiError } from "./api";
import { saveQueue } from "./save";
import type { DocPatch } from "./queries";
import type { Document } from "./types";

const base = { title: "Bill", language: "en", physical_location: "", version: 1, tags: [], correspondent: null, document_type: null, space: { id: "s" }, custom_fields: [] } as unknown as Document;

/** A server that refuses edits made on an older version, answering after a moment. */
function server() {
  let doc = base;
  let seen = base;
  return {
    get doc() {
      return doc;
    },
    someoneElse: (patch: Partial<Document>) => (doc = { ...doc, ...patch, version: doc.version + 1 }),
    save: saveQueue({
      latest: () => seen,
      send: async (patch: DocPatch, version: number) => {
        await new Promise((r) => setTimeout(r, 5));
        if (version !== doc.version) throw new ApiError(412, "edit_conflict", "changed");
        return (seen = doc = { ...doc, ...patch, version: doc.version + 1 } as Document);
      },
      reload: async () => (seen = doc),
    }),
  };
}

test("two edits in quick succession are both saved", async () => {
  const s = server();
  await Promise.all([s.save({ physical_location: "Shelf 9" }), s.save({ language: "hi" })]);
  expect(s.doc).toMatchObject({ physical_location: "Shelf 9", language: "hi" });
});

test("someone else's edit to another detail doesn't get in the way, nor get lost", async () => {
  const s = server();
  s.someoneElse({ title: "Electricity bill" });
  await s.save({ language: "hi" });
  expect(s.doc).toMatchObject({ title: "Electricity bill", language: "hi" });
});

test("the same detail changed by someone else is a conflict, and the next edit still works", async () => {
  const s = server();
  s.someoneElse({ title: "Theirs" });
  await expect(s.save({ title: "Mine" })).rejects.toMatchObject({ status: 412 });
  expect(s.doc.title).toBe("Theirs");
  await s.save({ title: "Mine after all" });
  expect(s.doc.title).toBe("Mine after all");
});
