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

describe('catalog — REST paths and console URLs', () => {
  const field = {
    level: 'field',
    layer: 'raw',
    database: 'energie_demo',
    table: 'eco2mix',
    field: 'tmoy',
  } as const;

  it('each level points to the contract operation, parents included', () => {
    expect(collectionUrl(undefined)).toBe('/layers');
    expect(collectionUrl({ level: 'layer', layer: 'raw' })).toBe('/layers/raw/databases');
    expect(entryUrl({ level: 'table', layer: 'raw', database: 'energie_demo', table: 'eco2mix' })).toBe(
      '/layers/raw/databases/energie_demo/tables/eco2mix',
    );
    expect(entryUrl(field)).toBe('/layers/raw/databases/energie_demo/tables/eco2mix/fields/tmoy');
  });

  it('parent, child and level match each other', () => {
    expect(childLevel(undefined)).toBe('layer');
    expect(childLevel(parentOf(field))).toBe('field');
    expect(childPath(parentOf(field), 'tmoy')).toEqual(field);
    expect(parentOf({ level: 'layer', layer: 'raw' })).toBeUndefined();
  });

  it('console URLs use the technical names, encoded', () => {
    expect(consoleHref('energie-demo', field)).toBe('/energie-demo/catalog/raw/energie_demo/eco2mix/tmoy');
    expect(parentHref('energie-demo', undefined)).toBe('/energie-demo/catalog');
    expect(consoleHref('t', { level: 'layer', layer: 'a b' })).toBe('/t/catalog/a%20b');
  });

  it('an entry named “new” goes through its id (the segment of the creation forms)', () => {
    expect(segmentOf({ id: 'uuid-1', technical_name: 'raw' })).toBe('raw');
    expect(segmentOf({ id: 'uuid-2', technical_name: 'new' })).toBe('uuid-2');
    expect(segmentOf({})).toBeUndefined();
  });

  it('cache keys are prefixed by the tenant and distinguish levels', () => {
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
