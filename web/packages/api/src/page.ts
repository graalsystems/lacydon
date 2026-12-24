// SPDX-License-Identifier: Apache-2.0
/**
 * Contract pagination (`common-v100.yaml#/components/schemas/Page`): `total` is the total
 * number of elements and `pages` the number of pages.
 *
 * Measured on 2026-09-25 on `graal-api` (main 9578bd0): the backend serialized **the Spring
 * Data page** as is — `totalElements`, `totalPages`, `numberOfElements`, `pageable`, `empty` —
 * and not the contract shape (`GET /projects/{id}/jobs?page=0&size=5` → `{"content":[],…,
 * "totalElements":0,"totalPages":0}`), a gap reported in `docs/handoff/J3-13.md`. The cause was
 * Feign's Jackson module, whose mixins overwrote `PageMixin`: since workstream C6
 * (2026-09-27), which removed Feign, the page comes out in the contract shape (`total`, `pages`,
 * `content`), pinned on the backend side by `PageWireFormatTest`. Both shapes remain accepted here,
 * for an API from before C6.
 *
 * Some lists of the contract are **bare arrays** (`GET /projects`, `GET /roles`…): they are
 * normalized too, into a single page — a list screen does not have to know which one it reads.
 */
export type SpringPage<T> = {
  content: T[];
  number: number;
  size: number;
  total?: number;
  pages?: number;
  /** Spring Data shape, the one the backend emitted before workstream C6. */
  totalElements?: number;
  totalPages?: number;
  numberOfElements?: number;
  first?: boolean;
  last?: boolean;
};

export type PageParams = { page?: number; size?: number; sort?: string[] };

export type NormalizedPage<T> = { items: T[]; total: number; page: number; size: number; pages: number };

/** Normalizes a paginated response of the contract (or a bare array) into the shape expected by the list patterns. */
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
 * Reads ALL the pages of a paginated list of the contract (`GET /streams`, 2026-10-30) for a screen that
 * searches and sorts on the client side: the first page says how many there are (`pages`), the following ones
 * are read in order. Bounded to `maxPages` (guardrail against an endless list; `total` then says how many
 * exist). An empty page stops the reading (list shortened between two calls). A bare array is a single page.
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
