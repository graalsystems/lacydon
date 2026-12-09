// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { fetchAllPages, toPage } from './page';

describe('toPage', () => {
  it('lit la forme du contrat (total / pages), pas celle de Spring Data', () => {
    expect(
      toPage({ content: ['a', 'b'], number: 1, size: 2, total: 5, pages: 3, first: false, last: false }),
    ).toEqual({ items: ['a', 'b'], total: 5, page: 1, size: 2, pages: 3 });
  });

  it('lit AUSSI la page Spring Data que le backend émet réellement (totalElements / totalPages)', () => {
    // Forme mesurée sur graal-api le 2026-09-25 : GET /projects/{id}/jobs?page=0&size=5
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

  it('déduit le nombre de pages quand le backend ne le donne pas', () => {
    const page = toPage({ content: ['a'], number: 0, size: 2, total: 5 });
    expect(page.pages).toBe(3);
  });

  it('tolère une page vide', () => {
    expect(toPage({ content: [], number: 0, size: 0, total: 0 })).toEqual({
      items: [],
      total: 0,
      page: 0,
      size: 0,
      pages: 1,
    });
  });

  it('normalise un tableau nu (GET /projects, GET /roles) en page unique', () => {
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

  it('lit toutes les pages, dans l’ordre, au-delà de la première (GET /streams, 2026-10-30)', async () => {
    const asked: number[] = [];
    const pages = [pageOf(['a', 'b'], 0, 5), pageOf(['c', 'd'], 1, 5), pageOf(['e'], 2, 5)];
    const all = await fetchAllPages((page) => {
      asked.push(page);
      return Promise.resolve(pages[page] ?? pageOf([], page, 5));
    });
    expect(asked).toEqual([0, 1, 2]);
    expect(all).toEqual({ items: ['a', 'b', 'c', 'd', 'e'], total: 5, page: 0, size: 5, pages: 1 });
  });

  it('s’arrête à maxPages (total dit combien existent) et sur une page vide', async () => {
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

  it('un tableau nu est une page unique', async () => {
    const asked: number[] = [];
    const all = await fetchAllPages((page) => {
      asked.push(page);
      return Promise.resolve(['a', 'b', 'c']);
    });
    expect(asked).toEqual([0]);
    expect(all.items).toEqual(['a', 'b', 'c']);
  });
});
