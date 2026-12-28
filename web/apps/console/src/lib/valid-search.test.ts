// SPDX-License-Identifier: Apache-2.0
import { createMemoryHistory, createRouter, type AnyRoute } from '@tanstack/react-router';
import { beforeAll, describe, expect, it } from 'vitest';
import { routeTree } from '@/routeTree.gen';
import { readSearch } from './read-search';
import { readOnlyValidSearch, searchText } from './valid-search';

type Search = Record<string, unknown>;

const router = createRouter({ routeTree, history: createMemoryHistory() });

/** What the page at this address reads (`Route.useSearch()`). */
const read = (pathname: string, search: Search) =>
  router.matchRoutes(pathname, search).at(-1)!.search as Search;

const leaves = (route: AnyRoute): AnyRoute[] => {
  const children = Object.values((route.children ?? {}) as Record<string, AnyRoute>);
  return children.length ? children.flatMap(leaves) : [route];
};

/** Every page and every key its route looks at, with what the page reads of it. */
const known = () =>
  leaves(routeTree).flatMap((route) => {
    const validate = route.options.validateSearch as ((search: Search) => Search) | undefined;
    if (!validate) return [];
    const keys = new Set<string>();
    validate(new Proxy({}, { get: (_, key) => void keys.add(String(key)) }));
    const address = route.fullPath.replace(/\$\w*/gu, 'x');
    return [...keys].map((key) => ({
      name: `${route.fullPath}?${key}=`,
      read: (value: unknown) => read(address, { [key]: value })[key],
    }));
  });

describe('the query a page reads', () => {
  beforeAll(() => readOnlyValidSearch(routeTree));

  it('is the one its route accepts', () => {
    expect(read('/acme/me', { tab: 'following' })['tab']).toBe('following');
    expect(read('/acme/me', { tab: 'gone' })['tab']).toBeUndefined();
    expect(read('/acme/bridges', { page: 2 })['page']).toBe(2);
    expect(read('/acme/bridges', { page: -1 })['page']).toBeUndefined();
  });

  it('never holds a value its route leaves out, on any page', () => {
    const typed = { typed: true };
    const all = known();
    for (const key of all) expect(key.read(typed), key.name).not.toEqual(typed);
    expect(all.length).toBeGreaterThan(50);
  });

  it('is a text on every page that takes a free text, even when it is made of digits', () => {
    const texts = known().filter((key) => String(key.read('zz')).includes('zz'));
    for (const key of texts) {
      expect(typeof key.read(2024), key.name).toBe('string');
      expect(key.read(2024), key.name).toContain('2024');
    }
    expect(texts.map((key) => key.name)).toContain('/$tenant/catalog/?search=');
    expect(texts.length).toBeGreaterThan(20);
  });

  it('is a text where a text is expected, digits included', () => {
    expect(read('/acme/glossary', { search: 2024 })['search']).toBe('2024');
    expect(read('/acme/lineage', { search: 2024 })['search']).toBe('2024');
    expect(read('/acme/search', { q: 2024 })['q']).toBe('2024');
    expect(read('/acme/buckets/b', { path: 2024 })['path']).toBe('2024/');
    expect(read('/login', { tenant: 123 })['tenant']).toBe('123');
    expect([null, undefined, {}, ['a']].map(searchText)).toEqual(['', '', '', '']);
  });

  it('keeps every character of a version or of a long identifier', () => {
    expect(readSearch('?version=1.10&q=12345678901234567890&search=007&code=1e3')).toEqual({
      version: '1.10',
      q: '12345678901234567890',
      search: '007',
      code: '1e3',
    });
    expect(readSearch('?page=2&ratio=1.5&open=true&q=%222024%22&ids=%5B%22a%22%5D')).toEqual({
      page: 2,
      ratio: 1.5,
      open: true,
      q: '2024',
      ids: ['a'],
    });
  });
});
