// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  catalogKeys,
  childLevel,
  childPath,
  collectionUrl,
  consoleHref,
  entryUrl,
  parentHref,
  parentOf,
  segmentOf,
} from './catalog-api';

describe('catalogue — chemins REST et URL de la console', () => {
  const field = {
    level: 'field',
    layer: 'raw',
    database: 'energie_demo',
    table: 'eco2mix',
    field: 'tmoy',
  } as const;

  it('chaque niveau pointe sur l’opération du contrat, parents compris', () => {
    expect(collectionUrl(undefined)).toBe('/layers');
    expect(collectionUrl({ level: 'layer', layer: 'raw' })).toBe('/layers/raw/databases');
    expect(entryUrl({ level: 'table', layer: 'raw', database: 'energie_demo', table: 'eco2mix' })).toBe(
      '/layers/raw/databases/energie_demo/tables/eco2mix',
    );
    expect(entryUrl(field)).toBe('/layers/raw/databases/energie_demo/tables/eco2mix/fields/tmoy');
  });

  it('parent, enfant et niveau se répondent', () => {
    expect(childLevel(undefined)).toBe('layer');
    expect(childLevel(parentOf(field))).toBe('field');
    expect(childPath(parentOf(field), 'tmoy')).toEqual(field);
    expect(parentOf({ level: 'layer', layer: 'raw' })).toBeUndefined();
  });

  it('les URL de la console reprennent les noms techniques, encodés', () => {
    expect(consoleHref('energie-demo', field)).toBe('/energie-demo/catalog/raw/energie_demo/eco2mix/tmoy');
    expect(parentHref('energie-demo', undefined)).toBe('/energie-demo/catalog');
    expect(consoleHref('t', { level: 'layer', layer: 'a b' })).toBe('/t/catalog/a%20b');
  });

  it('une entrée nommée « new » passe par son identifiant (le segment des formulaires de création)', () => {
    expect(segmentOf({ id: 'uuid-1', technical_name: 'raw' })).toBe('raw');
    expect(segmentOf({ id: 'uuid-2', technical_name: 'new' })).toBe('uuid-2');
    expect(segmentOf({})).toBeUndefined();
  });

  it('les clés de cache sont préfixées par le tenant et distinguent les niveaux', () => {
    expect(catalogKeys.children('t', { level: 'layer', layer: 'raw' })).toEqual([
      't',
      'catalog',
      'children',
      'raw',
    ]);
    expect(catalogKeys.entry('t', field)).toEqual([
      't',
      'catalog',
      'entry',
      'field',
      'raw',
      'energie_demo',
      'eco2mix',
      'tmoy',
    ]);
    expect(catalogKeys.entry('t', { level: 'layer', layer: 'raw' })[0]).toBe('t');
  });
});
