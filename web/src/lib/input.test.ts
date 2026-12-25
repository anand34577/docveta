import { expect, test } from "vitest";
import { isoDate } from "./dates";
import { safeRedirect } from "./redirect";

test("only real dates are taken from an address", () => {
  expect(isoDate("2026-02-28")).toBe("2026-02-28");
  for (const bad of ["hello", "2026-02-30", "2026-13-01", "0000-01-01", "", undefined, 5]) expect(isoDate(bad)).toBeUndefined();
});

test("signing in never leads to another site", () => {
  expect(safeRedirect("/documents/1")).toBe("/documents/1");
  for (const bad of ["https://evil.example", "//evil.example", "/\\evil.example", "javascript:alert(1)"]) expect(safeRedirect(bad)).toBeUndefined();
});
