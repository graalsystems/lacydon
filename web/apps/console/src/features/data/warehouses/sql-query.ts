// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { z } from 'zod';
import type { FormValues } from '@/components/patterns';

/**
 * SQL query on a warehouse: `POST /datawarehouses/{datawarehouseId}/queries`
 * (`queryDataWarehouse`, ADR 0020 §5, in the contract since 2026-10-01). Read-only, page
 * bounded by the server, enforced timeout; a `trino` warehouse is a schema of the platform's
 * Trino, an external engine is queried over JDBC.
 *
 * The types follow `DataWarehouseQuery` and `DataWarehouseQueryResult` of `merged.yaml`; the mock
 * (`mocks/data-handlers.ts`) is validated against this same schema by `handlers.contract.test.ts`.
 * The orval client of `@graal/api` is neither versioned nor exported (generation as a spike, see
 * `packages/api/src/index.ts`): the call goes through `apiFetch`, like the other screens.
 */
export type QueryInput = { sql: string; limit: number; page?: number };
export type QueryResult = {
  columns: { name?: string; type?: string }[];
  rows: unknown[][];
  /** True when rows follow this page: the screen says so, it does not suggest a total. */
  truncated?: boolean;
  page?: number;
  size?: number;
  elapsed_ms?: number;
};

export const runQuery = (warehouseId: string, input: QueryInput) =>
  apiFetch<QueryResult>({
    url: `/datawarehouses/${encodeURIComponent(warehouseId)}/queries`,
    method: 'POST',
    data: input,
    resource: 'query',
  });

/** Row cap of a page on the console side; the server imposes its own (`graal.datawarehouse.query.max-rows`). */
export const MAX_LIMIT = 1_000;
export const DEFAULT_LIMIT = 100;

/**
 * The form only sends a READ, a single statement: the server will reject the rest,
 * but a user should not have to wait for a round trip to learn it.
 */
export const querySchema = z.object({
  sql: z.custom<string>((value) => typeof value === 'string' && isReadOnly(value), 'invalid'),
  limit: z.custom<number>(
    (value) => typeof value === 'number' && Number.isInteger(value) && value >= 1 && value <= MAX_LIMIT,
    'positive',
  ),
});

/** Same families as the server (`ReadOnlySqlClassifier`); `EXPLAIN ANALYZE` executes, hence rejected. */
export function isReadOnly(sql: string): boolean {
  const statement = stripComments(sql).trim().replace(/;\s*$/u, '');
  if (!/^(select|with|values|show|describe|desc|explain)\b/iu.test(statement)) return false;
  if (/^explain\s+analyze\b/iu.test(statement)) return false;
  // A second statement after a `;` (outside a string literal) is not a read-only query.
  return !/;/u.test(statement.replace(/'(?:[^']|'')*'/gu, "''"));
}

function stripComments(sql: string): string {
  return sql.replace(/--[^\n]*/gu, '').replace(/\/\*[\s\S]*?\*\//gu, '');
}

export function toQueryInput(values: FormValues): QueryInput {
  return {
    sql: String(values['sql'] ?? '')
      .trim()
      .replace(/;\s*$/u, ''),
    limit: Number(values['limit'] ?? DEFAULT_LIMIT),
  };
}

/** A result cell as text: explicit `NULL`, numbers and booleans as is. */
export function cellText(value: unknown): string {
  if (value === null || value === undefined) return 'NULL';
  if (typeof value === 'object') return JSON.stringify(value);
  return String(value);
}
