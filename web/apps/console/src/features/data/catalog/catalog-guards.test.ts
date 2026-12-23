// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { bucketCreateGuard } from '../buckets/bucket-forms';
import { warehouseCreateGuard } from '../warehouses/warehouse-forms';
import { catalogCreateGuard } from './catalog-guards';

describe('creation permissions of data resources (ADR 0096)', () => {
  it('a layer is created under /catalog/create on the tenant', () => {
    expect(catalogCreateGuard('energie-demo', undefined)).toEqual({
      permission: '/catalog/create',
      resource: { type: 'tenant', id: 'energie-demo' },
    });
  });

  it('a database, a table, a field: /catalog/edit on the LAYER, by its id when known', () => {
    expect(catalogCreateGuard('t', { level: 'layer', layer: 'raw' }, 'uuid-raw')).toEqual({
      permission: '/catalog/edit',
      resource: { type: 'catalog', id: 'uuid-raw' },
    });
    expect(catalogCreateGuard('t', { level: 'table', layer: 'raw', database: 'db', table: 'x' })).toEqual({
      permission: '/catalog/edit',
      resource: { type: 'catalog', id: 'raw' },
    });
  });

  it('bucket and warehouse: /<r>/create on the tenant, same vocabulary', () => {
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
