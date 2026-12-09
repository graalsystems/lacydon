// SPDX-License-Identifier: Apache-2.0
/**
 * Pagination du contrat (`common-v100.yaml#/components/schemas/Page`) : `total` est le nombre
 * total d'éléments et `pages` le nombre de pages.
 *
 * Mesuré le 2026-09-25 sur `graal-api` (main 9578bd0) : le backend sérialisait **la page Spring
 * Data** telle quelle — `totalElements`, `totalPages`, `numberOfElements`, `pageable`, `empty` —
 * et non la forme du contrat (`GET /projects/{id}/jobs?page=0&size=5` → `{"content":[],…,
 * "totalElements":0,"totalPages":0}`), écart signalé dans `docs/handoff/J3-13.md`. La cause était
 * le module Jackson de Feign, dont les mixins écrasaient `PageMixin` : depuis le chantier C6
 * (2026-09-27), qui a retiré Feign, la page sort dans la forme du contrat (`total`, `pages`,
 * `content`), figée côté backend par `PageWireFormatTest`. Les deux formes restent acceptées ici,
 * pour une API d'avant C6.
 *
 * Certaines listes du contrat sont des **tableaux nus** (`GET /projects`, `GET /roles`…) : elles
 * se normalisent aussi, en une page unique — un écran de liste n'a pas à savoir laquelle il lit.
 */
export type SpringPage<T> = {
  content: T[];
  number: number;
  size: number;
  total?: number;
  pages?: number;
  /** Forme Spring Data, celle qu'émettait le backend avant le chantier C6. */
  totalElements?: number;
  totalPages?: number;
  numberOfElements?: number;
  first?: boolean;
  last?: boolean;
};

export type PageParams = { page?: number; size?: number; sort?: string[] };

export type NormalizedPage<T> = { items: T[]; total: number; page: number; size: number; pages: number };

/** Normalise une réponse paginée du contrat (ou un tableau nu) vers la forme attendue par les patterns de liste. */
export function toPage<T>(payload: SpringPage<T> | T[]): NormalizedPage<T> {
  if (Array.isArray(payload)) {
    return { items: payload, total: payload.length, page: 0, size: payload.length, pages: 1 };
  }
  const items = payload.content ?? [];
  const size = payload.size ?? items.length;
  const total = payload.total ?? payload.totalElements ?? items.length;
  return {
    items,
    total,
    page: payload.number ?? 0,
    size,
    pages: payload.pages ?? payload.totalPages ?? (size > 0 ? Math.max(1, Math.ceil(total / size)) : 1),
  };
}

/**
 * Lit TOUTES les pages d'une liste paginée du contrat (`GET /streams`, 2026-10-30) pour un écran qui cherche et trie
 * côté client : la première page dit combien il y en a (`pages`), les suivantes sont lues dans l'ordre. Borné à
 * `maxPages` (garde-fou contre une liste sans fin ; `total` dit alors combien existent). Une page vide arrête la
 * lecture (liste raccourcie entre deux appels). Un tableau nu est une page unique.
 */
export async function fetchAllPages<T>(
  fetchPage: (page: number) => Promise<SpringPage<T> | T[]>,
  options: { maxPages?: number } = {},
): Promise<NormalizedPage<T>> {
  const maxPages = Math.max(1, options.maxPages ?? 50);
  const first = toPage(await fetchPage(0));
  const items = [...first.items];
  const last = Math.min(first.pages, maxPages);
  for (let page = 1; page < last; page += 1) {
    const next = toPage(await fetchPage(page));
    if (next.items.length === 0) break;
    items.push(...next.items);
  }
  return { items, total: Math.max(first.total, items.length), page: 0, size: items.length, pages: 1 };
}
