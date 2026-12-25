// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { parseTableName, qualifiedName, selectAllSql } from './table-identifier';

describe('table-identifier', () => {
  it('reads the names in front of the table, a catalog on Trino only', () => {
    expect(parseTableName('orders', 'trino')).toEqual({ table: 'orders' });
    expect(parseTableName('raw.events', 'postgresql')).toEqual({ schema: 'raw', table: 'events' });
    expect(parseTableName('raw.events.v2', 'postgresql')).toEqual({ schema: 'raw', table: 'events.v2' });
    expect(parseTableName('tiny.nation', 'trino')).toEqual({ schema: 'tiny', table: 'nation' });
    expect(parseTableName('iceberg.t_x.orders', 'trino')).toEqual({
      catalog: 'iceberg',
      schema: 't_x',
      table: 'orders',
    });
    expect(parseTableName('iceberg.t_x.orders.v2', 'trino')).toEqual({
      catalog: 'iceberg',
      schema: 't_x',
      table: 'orders.v2',
    });
  });

  it('writes each name on its own, quoted for the engine', () => {
    expect(selectAllSql(parseTableName('iceberg.t_x.orders', 'trino'), 'trino')).toBe(
      'SELECT * FROM "iceberg"."t_x"."orders" LIMIT 100',
    );
    expect(selectAllSql(parseTableName('dbo.events', 'sqlserver'), 'sqlserver', 10)).toBe(
      'SELECT TOP 10 * FROM [dbo].[events]',
    );
    expect(qualifiedName(parseTableName('raw.a"b', 'postgresql'), 'postgresql')).toBe('"raw"."a""b"');
  });
});
