// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { bucketCreateGuard } from '../buckets/bucket-forms';
import { warehouseCreateGuard } from '../warehouses/warehouse-forms';
import { catalogCreateGuard } from './catalog-guards';

describe('droits de création des ressources de données (ADR 0096)', () => {
  it('une couche se crée sous /catalog/create sur le locataire', () => {
    expect(catalogCreateGuard('energie-demo', undefined)).toEqual({
      permission: '/catalog/create',
      resource: { type: 'tenant', id: 'energie-demo' },
    });
  });

  it('une base, une table, un champ : /catalog/edit sur la COUCHE, par son identifiant quand il est connu', () => {
    expect(catalogCreateGuard('t', { level: 'layer', layer: 'raw' }, 'uuid-raw')).toEqual({
      permission: '/catalog/edit',
      resource: { type: 'catalog', id: 'uuid-raw' },
    });
    expect(catalogCreateGuard('t', { level: 'table', layer: 'raw', database: 'db', table: 'x' })).toEqual({
      permission: '/catalog/edit',
      resource: { type: 'catalog', id: 'raw' },
    });
  });

  it('bucket et entrepôt : /<r>/create sur le locataire, même vocabulaire', () => {
    expect(bucketCreateGuard('t')).toEqual({
      permission: '/bucket/create',
      resource: { type: 'tenant', id: 't' },
    });
    expect(warehouseCreateGuard('t')).toEqual({
      permission: '/datawarehouse/create',
      resource: { type: 'tenant', id: 't' },
    });
  });
});
