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

describe('onglets du catalogue', () => {
  it('une table a les huit onglets du standard, Vue d’ensemble par défaut', () => {
    expect(tabsFor('table')).toEqual([
      'overview',
      'schema',
      'preview',
      'statistics',
      'history',
      'lineage',
      'usage',
      'definition',
    ]);
    expect(defaultCatalogTab('table')).toBe('overview');
    expect(tabsFor('layer')).toEqual(['content', 'summary', 'definition']);
    expect(tabsFor('field')).toEqual(['summary', 'definition']);
  });

  it('les anciens liens d’une table tombent sur leurs successeurs', () => {
    expect(resolveCatalogTab('table', 'content')).toBe('schema');
    expect(resolveCatalogTab('table', 'summary')).toBe('overview');
    expect(resolveCatalogTab('database', 'preview')).toBe('content');
    expect(resolveCatalogTab('field', undefined)).toBe('summary');
    expect(catalogSearch({ tab: 'history' })).toEqual({ tab: 'history' });
    expect(catalogSearch({ tab: 'rien' })).toEqual({});
  });
});

describe('recherche du catalogue', () => {
  it('l’URL porte chaque critère, une valeur vide est retirée', () => {
    expect(
      parseCatalogSearch({
        search: ' conso ',
        column: '',
        tag: 'energie',
        include_dropped: 'true',
        autre: 'x',
      }),
    ).toEqual({ search: 'conso', tag: 'energie', include_dropped: true });
    expect(hasSearchCriteria({})).toBe(false);
    expect(hasSearchCriteria({ certification: 'certified' })).toBe(true);
  });

  it('seuls les critères posés partent au serveur', () => {
    expect(searchQueryParams({ search: 'conso', owner: 'user:u1', include_dropped: true })).toEqual({
      search: 'conso',
      owner: 'user:u1',
      include_dropped: true,
    });
  });

  it('un principal se lit et s’écrit en user:<id> / group:<id>', () => {
    expect(parsePrincipal('group:grp_dsi')).toEqual({ type: 'group', id: 'grp_dsi' });
    expect(parsePrincipal('none')).toBeUndefined();
    expect(principalKey({ type: 'user', id: 'u1' })).toBe('user:u1');
  });
});
