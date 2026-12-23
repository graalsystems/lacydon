// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { fetchAllPages, toPage } from './page';

describe('toPage', () => {
  it('reads the contract shape (total / pages), not that of Spring Data', () => {
    expect(
      toPage({ content: ['a', 'b'], number: 1, size: 2, total: 5, pages: 3, first: false, last: false }),
    ).toEqual({ items: ['a', 'b'], total: 5, page: 1, size: 2, pages: 3 });
  });

  it('ALSO reads the Spring Data page that the backend actually emits (totalElements / totalPages)', () => {
    // Shape measured on graal-api on 2026-09-25: GET /projects/{id}/jobs?page=0&size=5
    expect(
      toPage({
        content: ['a'],
        number: 0,
        size: 5,
        totalElements: 7,
        totalPages: 2,
        numberOfElements: 1,
        first: true,
        last: false,
      }),
    ).toEqual({ items: ['a'], total: 7, page: 0, size: 5, pages: 2 });
  });

  it('deduces the number of pages when the backend does not give it', () => {
    const page = toPage({ content: ['a'], number: 0, size: 2, total: 5 });
    expect(page.pages).toBe(3);
  });

  it('tolerates an empty page', () => {
    expect(toPage({ content: [], number: 0, size: 0, total: 0 })).toEqual({
      items: [],
      total: 0,
      page: 0,
      size: 0,
      pages: 1,
    });
  });

  it('normalizes a bare array (GET /projects, GET /roles) into a single page', () => {
    expect(toPage(['a', 'b', 'c'])).toEqual({ items: ['a', 'b', 'c'], total: 3, page: 0, size: 3, pages: 1 });
    expect(toPage([])).toEqual({ items: [], total: 0, page: 0, size: 0, pages: 1 });
  });
});

describe('fetchAllPages', () => {
  const pageOf = (content: string[], number: number, total: number, size = 2) => ({
    content,
    number,
    size,
    total,
    pages: Math.ceil(total / size),
  });

  it('reads all pages, in order, beyond the first (GET /streams, 2026-10-30)', async () => {
    const asked: number[] = [];
    const pages = [pageOf(['a', 'b'], 0, 5), pageOf(['c', 'd'], 1, 5), pageOf(['e'], 2, 5)];
    const all = await fetchAllPages((page) => {
      asked.push(page);
      return Promise.resolve(pages[page] ?? pageOf([], page, 5));
    });
    expect(asked).toEqual([0, 1, 2]);
    expect(all).toEqual({ items: ['a', 'b', 'c', 'd', 'e'], total: 5, page: 0, size: 5, pages: 1 });
  });

  it('stops at maxPages (total says how many exist) and on an empty page', async () => {
    const bounded = await fetchAllPages(
      (page) => Promise.resolve(pageOf([`x${page}`, `y${page}`], page, 10)),
      {
        maxPages: 2,
      },
    );
    expect(bounded.items).toEqual(['x0', 'y0', 'x1', 'y1']);
    expect(bounded.total).toBe(10);
    const shortened = await fetchAllPages((page) =>
      Promise.resolve(page === 0 ? pageOf(['a', 'b'], 0, 6) : pageOf([], page, 6)),
    );
    expect(shortened.items).toEqual(['a', 'b']);
  });

  it('a bare array is a single page', async () => {
    const asked: number[] = [];
    const all = await fetchAllPages((page) => {
      asked.push(page);
      return Promise.resolve(['a', 'b', 'c']);
    });
    expect(asked).toEqual([0]);
    expect(all.items).toEqual(['a', 'b', 'c']);
  });
});
