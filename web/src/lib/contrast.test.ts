import { expect, test } from "vitest";
import css from "../index.css?raw";

// Measures the design tokens themselves, so a colour tweak can't quietly make text hard to read.

function tokens(selector: string): Record<string, number> {
  const block = css.slice(css.indexOf(`${selector} {`), css.indexOf("}", css.indexOf(`${selector} {`)));
  return Object.fromEntries([...block.matchAll(/--([\w-]+): oklch\(([\d.]+) ([\d.]+) ([\d.]+)\);/g)].map(([, name, l, c, h]) => [name, luminance(+l, +c, +h)]));
}

function luminance(L: number, C: number, h: number): number {
  const a = C * Math.cos((h * Math.PI) / 180);
  const b = C * Math.sin((h * Math.PI) / 180);
  const l = (L + 0.3963377774 * a + 0.2158037573 * b) ** 3;
  const m = (L - 0.1055613458 * a - 0.0638541728 * b) ** 3;
  const s = (L - 0.0894841775 * a - 1.291485548 * b) ** 3;
  const rgb = [4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s, -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s, -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s];
  const [r, g, bl] = rgb.map((x) => Math.min(1, Math.max(0, x)));
  return 0.2126 * r + 0.7152 * g + 0.0722 * bl;
}

const pairs = [
  ...["fg", "muted", "subtle"].flatMap((t) => ["bg", "surface", "surface-2", "surface-3", "sidebar"].map((b) => [t, b])),
  ["accent", "surface"], ["accent-fg", "accent"], ["accent-soft-fg", "accent-soft"],
  ["danger", "surface"], ["danger", "danger-soft"], ["success", "surface"], ["success", "success-soft"],
  ["warning", "surface"], ["warning", "warning-soft"],
];

test.each([":root", ".dark"])("text is readable (WCAG AA) in %s", (theme) => {
  const t = tokens(theme);
  const low = pairs
    .map(([a, b]) => [`${a} on ${b}`, (Math.max(t[a], t[b]) + 0.05) / (Math.min(t[a], t[b]) + 0.05)] as const)
    .filter(([, ratio]) => !(ratio >= 4.5));
  expect(low).toEqual([]);
});
