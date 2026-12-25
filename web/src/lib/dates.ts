/** A real calendar date (2026-12-31); anything else in the address or an old saved view is left out. */
export function isoDate(v: unknown): string | undefined {
  if (typeof v !== "string" || !/^\d{4}-\d{2}-\d{2}$/.test(v)) return undefined;
  const t = Date.parse(v + "T00:00:00Z");
  return Number.isFinite(t) && new Date(t).toISOString().startsWith(v) && !v.startsWith("0000") ? v : undefined;
}
