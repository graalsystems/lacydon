// SPDX-License-Identifier: Apache-2.0
import type { AnyRoute } from '@tanstack/react-router';

type Search = Record<string, unknown>;

/**
 * Makes each page read what its route accepts. The router lays the result of `validateSearch` over the query as it was
 * typed: a value that the route leaves out (`?tab=gone`, `?page=-1`) would still reach the page. Only the routes without
 * children: what a parent does not know may be for its child.
 */
export function readOnlyValidSearch(route: AnyRoute): void {
  const children = Object.values((route.children ?? {}) as Record<string, AnyRoute>);
  const validate = route.options.validateSearch as ((search: Search) => Search) | undefined;
  if (children.length === 0 && validate) {
    route.options.validateSearch = (search: Search) => ({
      ...Object.fromEntries(Object.keys(search).map((key) => [key, undefined])),
      ...validate(search),
    });
  }
  children.forEach(readOnlyValidSearch);
}

/** A text of the query. The router reads `?search=2024`, as somebody types it, as a number. */
export const searchText = (value: unknown): string =>
  typeof value === 'string' || typeof value === 'number' || typeof value === 'boolean' ? String(value) : '';
