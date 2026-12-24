// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { cellText, isReadOnly, MAX_LIMIT, querySchema, toQueryInput } from './sql-query';

describe('SQL query — form (contract addition pending, ADR 0020 §5)', () => {
  it('a single READ: SELECT or WITH, comments and a final “;” tolerated', () => {
    expect(isReadOnly('SELECT 1')).toBe(true);
    expect(isReadOnly('  with t as (select 1) select * from t;  ')).toBe(true);
    expect(isReadOnly('-- consommation\nSELECT region FROM curated.conso_temperature')).toBe(true);
    expect(isReadOnly("SELECT 'a;b' AS text")).toBe(true);
  });

  it('a write or a second statement is refused before any round trip', () => {
    expect(isReadOnly('DELETE FROM curated.conso_temperature')).toBe(false);
    expect(isReadOnly('SELECT 1; DROP TABLE curated.conso_temperature')).toBe(false);
    expect(isReadOnly('/* SELECT */ INSERT INTO t VALUES (1)')).toBe(false);
    expect(isReadOnly('')).toBe(false);
  });

  it('schema: the query and an integer limit between 1 and the cap', () => {
    expect(querySchema.safeParse({ sql: 'SELECT 1', limit: 100 }).success).toBe(true);
    const messages = (value: unknown) =>
      querySchema.safeParse(value).error?.issues.map((issue) => `${issue.path.join('.')}:${issue.message}`);
    expect(messages({ sql: 'UPDATE t SET a = 1', limit: 100 })).toEqual(['sql:invalid']);
    expect(messages({ sql: 'SELECT 1', limit: 0 })).toEqual(['limit:positive']);
    expect(messages({ sql: 'SELECT 1', limit: MAX_LIMIT + 1 })).toEqual(['limit:positive']);
    expect(messages({ sql: 'SELECT 1', limit: 2.5 })).toEqual(['limit:positive']);
  });

  it('body sent: trimmed SQL, without a final “;”, numeric limit', () => {
    expect(toQueryInput({ sql: '  SELECT 1;  ', limit: 10 })).toEqual({ sql: 'SELECT 1', limit: 10 });
  });

  it('cell: explicit NULL, objects as JSON', () => {
    expect(cellText(null)).toBe('NULL');
    expect(cellText(12.5)).toBe('12.5');
    expect(cellText({ a: 1 })).toBe('{"a":1}');
  });
});
