// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  hasSearchCriteria,
  parseCatalogSearch,
  parsePrincipal,
  principalKey,
  searchQueryParams,
} from './catalog-api';
import { catalogSearch, defaultCatalogTab, resolveCatalogTab, tabsFor } from './catalog-tabs';

describe('catalog tabs', () => {
  it('a table has its nine tabs, “Vue d’ensemble” by default', () => {
    expect(tabsFor('table')).toEqual([
      'overview',
      'schema',
      'preview',
      'statistics',
      'history',
      'lineage',
      'usage',
      'access',
      'definition',
    ]);
    expect(defaultCatalogTab('table')).toBe('overview');
    expect(tabsFor('layer')).toEqual(['content', 'summary', 'access', 'definition']);
    expect(tabsFor('field')).toEqual(['summary', 'definition']);
  });

  it('old links of a table land on their successors', () => {
    expect(resolveCatalogTab('table', 'content')).toBe('schema');
    expect(resolveCatalogTab('table', 'summary')).toBe('overview');
    expect(resolveCatalogTab('database', 'preview')).toBe('content');
    expect(resolveCatalogTab('field', undefined)).toBe('summary');
    expect(catalogSearch({ tab: 'history' })).toEqual({ tab: 'history' });
    expect(catalogSearch({ tab: 'rien' })).toEqual({});
  });
});

describe('catalog search', () => {
  it('the URL carries each criterion, an empty value is removed', () => {
    expect(
      parseCatalogSearch({
        search: ' conso ',
        column: '',
        tag: 'energie',
        include_dropped: 'true',
        otherValue: 'x',
      }),
    ).toEqual({ search: 'conso', tag: 'energie', include_dropped: true });
    expect(hasSearchCriteria({})).toBe(false);
    expect(hasSearchCriteria({ certification: 'certified' })).toBe(true);
  });

  it('only the set criteria are sent to the server', () => {
    expect(searchQueryParams({ search: 'conso', owner: 'user:u1', include_dropped: true })).toEqual({
      search: 'conso',
      owner: 'user:u1',
      include_dropped: true,
    });
  });

  it('a principal is read and written as user:<id> / group:<id>', () => {
    expect(parsePrincipal('group:grp_dsi')).toEqual({ type: 'group', id: 'grp_dsi' });
    expect(parsePrincipal('none')).toBeUndefined();
    expect(principalKey({ type: 'user', id: 'u1' })).toBe('user:u1');
  });
});
