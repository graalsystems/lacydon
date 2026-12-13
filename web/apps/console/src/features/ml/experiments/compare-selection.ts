// SPDX-License-Identifier: Apache-2.0
/**
 * Sélection des runs comparés — dans l'URL (`?runs=`), pour qu'une comparaison se partage par un
 * lien et se capture. Fonctions pures, testées par `compare-selection.test.ts`.
 *
 * **Trois runs au plus.** Chaque run comparé porte une teinte de la palette de graphiques du thème
 * (`--color-chart-1..3`), une forme de marqueur (rond, carré, losange) et un motif de trait (plein,
 * tirets, pointillés). Depuis DA-6, la palette est propre aux graphiques et reste distincte sous
 * deutéranopie, protanopie et tritanopie (ΔE OKLab × 100 ≥ 10 entre toutes les paires, tenu par
 * `@graalsystems/tokens`, voir CONTRAST.md) ; au-delà de trois courbes, un graphique devient illisible
 * bien avant que la palette s'épuise. La couleur reste doublée : forme, trait, libellé direct et
 * légende portent l'identité (WCAG 1.4.1).
 *
 * **La couleur suit le run, pas son rang.** Retirer un run ne repeint pas les autres : la sélection
 * garde des emplacements fixes, un emplacement libéré reste vide (`runs=,run_b,run_c`) et le
 * prochain run ajouté le reprend.
 */
export const MAX_COMPARED = 3;

/** Emplacements 0..2 → un identifiant de run, ou `null` pour un emplacement libre. */
export type RunSelection = readonly (string | null)[];

const trimTail = (slots: (string | null)[]): (string | null)[] => {
  const out = [...slots];
  while (out.length > 0 && out.at(-1) === null) out.pop();
  return out;
};

/** `?runs=a,,c` (ou un tableau) → emplacements. Un doublon libère son emplacement. */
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

/** Emplacements → valeur de `?runs=` ; `undefined` quand la sélection est vide. */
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

/** Ajoute un run au premier emplacement libre ; sans place, la sélection est rendue telle quelle. */
export function addRun(selection: RunSelection, runId: string): (string | null)[] {
  if (selection.includes(runId)) return [...selection];
  const free = selection.indexOf(null);
  if (free >= 0) return selection.map((id, index) => (index === free ? runId : id));
  if (selection.length >= MAX_COMPARED) return [...selection];
  return [...selection, runId];
}

/** Retire un run : son emplacement devient libre, les autres runs gardent le leur (et leur couleur). */
export function removeRun(selection: RunSelection, runId: string): (string | null)[] {
  return trimTail(selection.map((id) => (id === runId ? null : id)));
}

/**
 * Nouvelle sélection d'après la liste cochée par l'utilisateur (`ToggleGroup`, ordre quelconque) :
 * les runs décochés libèrent leur emplacement, les nouveaux prennent les places libres.
 */
export function applyToggle(selection: RunSelection, checked: readonly string[]): (string | null)[] {
  let next: (string | null)[] = [...selection];
  for (const id of selectedIds(selection)) if (!checked.includes(id)) next = removeRun(next, id);
  for (const id of checked) if (!next.includes(id)) next = addRun(next, id);
  return trimTail(next);
}

/**
 * Sélection par défaut quand l'URL n'en porte pas : les runs les plus récents (au plus trois),
 * dans l'ordre de la liste reçue.
 */
export function defaultSelection(runs: readonly { id?: string; start?: string }[]): string[] {
  return [...runs]
    .filter((run): run is { id: string; start?: string } => Boolean(run.id))
    .sort((a, b) => (b.start ?? '').localeCompare(a.start ?? ''))
    .slice(0, MAX_COMPARED)
    .map((run) => run.id);
}
