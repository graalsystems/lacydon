// SPDX-License-Identifier: Apache-2.0
/**
 * Selection of the compared runs — in the URL (`?runs=`), so that a comparison is shared by a
 * link and can be screenshotted. Pure functions, tested by `compare-selection.test.ts`.
 *
 * **Three runs at most.** Each compared run carries a hue of the theme's chart palette
 * (`--color-chart-1..3`), a marker shape (circle, square, diamond) and a line pattern (solid,
 * dashes, dots). Since DA-6, the palette is specific to charts and stays distinct under
 * deuteranopia, protanopia and tritanopia (ΔE OKLab × 100 ≥ 10 between all pairs, held by
 * `@graalsystems/tokens`, see CONTRAST.md); beyond three curves, a chart becomes unreadable
 * long before the palette runs out. Color stays doubled: shape, line, direct label and
 * legend carry identity (WCAG 1.4.1).
 *
 * **Color follows the run, not its rank.** Removing a run does not repaint the others: the selection
 * keeps fixed slots, a freed slot stays empty (`runs=,run_b,run_c`) and the
 * next run added takes it back.
 */
export const MAX_COMPARED = 3;

/** Slots 0..2 → a run id, or `null` for a free slot. */
export type RunSelection = readonly (string | null)[];

const trimTail = (slots: (string | null)[]): (string | null)[] => {
  const out = [...slots];
  while (out.length > 0 && out.at(-1) === null) out.pop();
  return out;
};

/** `?runs=a,,c` (or an array) → slots. A duplicate frees its slot. */
export function parseSelection(raw: unknown): (string | null)[] {
  const parts =
    typeof raw === 'string' ? raw.split(',') : Array.isArray(raw) ? raw.map((part) => String(part)) : [];
  const seen = new Set<string>();
  const slots = parts.slice(0, MAX_COMPARED).map((part) => {
    const id = part.trim();
    if (id === '' || seen.has(id)) return null;
    seen.add(id);
    return id;
  });
  return trimTail(slots);
}

/** Slots → value of `?runs=`; `undefined` when the selection is empty. */
export function serializeSelection(selection: RunSelection): string | undefined {
  const slots = trimTail([...selection]);
  return slots.length === 0 ? undefined : slots.map((id) => id ?? '').join(',');
}

export const selectedIds = (selection: RunSelection): string[] =>
  selection.filter((id): id is string => id !== null);

export const slotOf = (selection: RunSelection, runId: string): number | undefined => {
  const index = selection.indexOf(runId);
  return index < 0 ? undefined : index;
};

/** Adds a run to the first free slot; without room, the selection is returned as is. */
export function addRun(selection: RunSelection, runId: string): (string | null)[] {
  if (selection.includes(runId)) return [...selection];
  const free = selection.indexOf(null);
  if (free >= 0) return selection.map((id, index) => (index === free ? runId : id));
  if (selection.length >= MAX_COMPARED) return [...selection];
  return [...selection, runId];
}

/** Removes a run: its slot becomes free, the other runs keep theirs (and their color). */
export function removeRun(selection: RunSelection, runId: string): (string | null)[] {
  return trimTail(selection.map((id) => (id === runId ? null : id)));
}

/**
 * New selection from the list checked by the user (`ToggleGroup`, any order):
 * unchecked runs free their slot, new ones take the free places.
 */
export function applyToggle(selection: RunSelection, checked: readonly string[]): (string | null)[] {
  let next: (string | null)[] = [...selection];
  for (const id of selectedIds(selection)) if (!checked.includes(id)) next = removeRun(next, id);
  for (const id of checked) if (!next.includes(id)) next = addRun(next, id);
  return trimTail(next);
}

/**
 * Default selection when the URL carries none: the most recent runs (at most three),
 * in the order of the received list.
 */
export function defaultSelection(runs: readonly { id?: string; start?: string }[]): string[] {
  return [...runs]
    .filter((run): run is { id: string; start?: string } => Boolean(run.id))
    .sort((a, b) => (b.start ?? '').localeCompare(a.start ?? ''))
    .slice(0, MAX_COMPARED)
    .map((run) => run.id);
}
