// SPDX-License-Identifier: Apache-2.0
import { fetchAllPages, type SpringPage } from '@graal/api';
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { PreconditionError } from '../api/errors.ts';
import { defineTool, type ToolContext } from './types.ts';
import { id, pick } from './shared.ts';

/**
 * `query_sql` (ADR 0020 §5, ADR 0033 amended on 2026-10-06): a READ SQL query on a
 * data warehouse of the tenant, through `POST /datawarehouses/{id}/queries` (`queryDataWarehouse`).
 *
 * Three barriers, from the cheapest to the authoritative one:
 * 1. here, BEFORE the network: a single statement, starting with SELECT, WITH, SHOW, DESCRIBE or
 *    EXPLAIN (not EXPLAIN ANALYZE, which executes);
 * 2. graal-api: same allowlist, `/datawarehouse/read` permission, and refusal of any table outside
 *    the warehouse (400 `DATAWAREHOUSE_QUERY_FORBIDDEN`, uniform whether the object exists or not);
 * 3. the engine: Trino on the tenant's schema only, or a read-only JDBC connection.
 *
 * The output is sized for a model's context: `max_rows` (50 by default, 1000 at most,
 * the server cap `graal.datawarehouse.query.max-rows`) and cells cut at
 * `max_cell_chars`. The server already cuts a cell at 64 KiB and a page at 8 MiB (`truncated`).
 */

/** Page cap of graal-api (`DataWarehouseManager`, `graal.datawarehouse.query.max-rows`). */
export const SERVER_MAX_ROWS = 1000;

const READ_KEYWORDS = new Set(['SELECT', 'WITH', 'SHOW', 'DESCRIBE', 'EXPLAIN']);

/** Removes leading SQL comments (`-- …` and `/* … *\/`) and whitespace. */
function stripLeadingComments(sql: string): string {
  let rest = sql;
  for (;;) {
    const trimmed = rest.trimStart();
    if (trimmed.startsWith('--')) {
      const end = trimmed.indexOf('\n');
      rest = end < 0 ? '' : trimmed.slice(end + 1);
    } else if (trimmed.startsWith('/*')) {
      const end = trimmed.indexOf('*/');
      rest = end < 0 ? '' : trimmed.slice(end + 2);
    } else {
      return trimmed;
    }
  }
}

/**
 * The reason for a refusal, or `undefined` if the statement is an allowed read. Deliberately
 * stricter than the server: a `;` followed by anything other than whitespace is refused, even inside a
 * string — the agent rewrites, it does not work around.
 */
export function readOnlyViolation(sql: string): string | undefined {
  const body = stripLeadingComments(sql);
  if (!body) return 'empty statement';
  const withoutFinal = body.replace(/;\s*$/u, '');
  if (withoutFinal.includes(';')) return 'one statement only (no `;` between statements)';
  const keyword = /^[A-Za-z]+/u.exec(withoutFinal)?.[0]?.toUpperCase();
  if (!keyword || !READ_KEYWORDS.has(keyword)) {
    return `only SELECT, WITH, SHOW, DESCRIBE or EXPLAIN are allowed (got ${keyword ?? 'nothing'})`;
  }
  if (keyword === 'EXPLAIN' && /^EXPLAIN\s+(\([^)]*\)\s*)?ANALYZE\b/iu.test(withoutFinal)) {
    return 'EXPLAIN ANALYZE executes the statement: use EXPLAIN';
  }
  return undefined;
}

type QueryResult = {
  columns?: Array<{ name?: string; type?: string }>;
  rows?: unknown[][];
  truncated?: boolean;
  page?: number;
  size?: number;
  elapsed_ms?: number;
};

type Warehouse = {
  id?: string;
  name?: string;
  type?: string;
  status?: string;
  created?: string;
  infrastructure_id?: unknown;
  options?: { type?: unknown; host?: unknown } | null;
};

const isText = (value: unknown) => typeof value === 'string' && value.trim() !== '';

/**
 * Rank of a default candidate warehouse (lower = preferred), `undefined` if it is not Trino.
 * The engine is `options.type`; the top-level `type` is the MODE (`managed` | `external`),
 * as read by graal-api (`DataWarehouseManager#isPlatformTrino`: `managed` and `TrinoOptions`)
 * and the console (`warehouseEngine(options.type)`, `warehouseKind(type)`). On dev (2026-10-15),
 * the platform warehouse is `{ type: 'managed', options: { type: 'trino' } }`: looking for
 * `type === 'trino'` did not find it. The top-level `type: 'trino'` (old shape) is still
 * accepted as a last resort. A managed one with an infrastructure and a host is the tenant's own engine
 * (`DataWarehouseEngines#isDedicatedTrino`); without them it is a schema of the platform's former Trino (ADR 0104).
 */
export function trinoRank(warehouse: Warehouse): number | undefined {
  if (typeof warehouse.id !== 'string' || !warehouse.id) return undefined;
  const engine = warehouse.options?.type;
  if (engine === 'trino') {
    if (warehouse.type !== 'managed') return 2;
    return isText(warehouse.infrastructure_id) && isText(warehouse.options?.host) ? 0 : 1;
  }
  if (warehouse.type === 'trino' && (engine === undefined || engine === null)) return 3;
  return undefined;
}

/**
 * The tenant's Trino, when the caller does not name a warehouse: among those of the best rank, a running one, and the
 * oldest of them, as graal-api chooses it (`DataWarehouseManager#findTenantTrino`, ADR 0104). Every page is read: the
 * list is newest first, and the engine is among the oldest.
 */
async function defaultWarehouse(
  context: ToolContext,
): Promise<{ id: string; name?: string; type?: string; engine: 'trino' }> {
  const { items: all } = await fetchAllPages<Warehouse>(async (page) => {
    const { data } = await context.api.call<SpringPage<Warehouse>>({
      method: 'GET',
      path: '/datawarehouses',
      query: { page, size: 200 },
      accept: MEDIA.datawarehouse,
    });
    return data;
  });
  const created = (warehouse: Warehouse) => Date.parse(warehouse.created ?? '') || Number.MAX_SAFE_INTEGER;
  const [best] = all
    .filter((warehouse): warehouse is Warehouse & { id: string } => trinoRank(warehouse) !== undefined)
    .toSorted(
      (a, b) =>
        (trinoRank(a) ?? 0) - (trinoRank(b) ?? 0) ||
        Number(b.status === 'running') - Number(a.status === 'running') ||
        created(a) - created(b),
    );
  if (!best) {
    throw new PreconditionError(
      `Tenant "${context.tenant.tenant}" has no Trino warehouse readable by the agent.`,
      'Name a warehouse (`datawarehouse_id`, see `list_datawarehouses`), or ask for the /datawarehouse/read role on the tenant’s one.',
    );
  }
  const { id, name, type } = best;
  return { id, ...(name ? { name } : {}), ...(type ? { type } : {}), engine: 'trino' };
}

export function trimCell(value: unknown, max: number): { value: unknown; cut: boolean } {
  if (typeof value === 'string' && value.length > max) return { value: `${value.slice(0, max)}…`, cut: true };
  return { value, cut: false };
}

export const querySql = defineTool({
  name: 'query_sql',
  title: 'Run a read-only SQL query',
  description:
    'Run ONE read-only SQL statement (SELECT, WITH, SHOW, DESCRIBE, EXPLAIN) on a data warehouse of the ' +
    'tenant — by default its Trino warehouse (engine `options.type` trino, the managed one first), which sees the Iceberg tables of the tenant schema. Returns the ' +
    'columns with their types and up to `max_rows` rows (default 50); `has_more` tells that another `page` ' +
    'follows. Writes (INSERT, CREATE, DROP...) are refused before any call. Tables outside the warehouse are ' +
    'refused by graal (query_refused). To query a catalog table, never guess its SQL name: write the ' +
    '`qualified_name` that `get_table` returns (e.g. `SELECT * FROM iceberg.t_acme.sales LIMIT 10`), with the ' +
    'column names of its `columns`; a table without `qualified_name` is not reachable through SQL.',
  readOnly: true,
  inputShape: {
    sql: z.string().min(1).max(100_000).describe('One read-only SQL statement.'),
    datawarehouse_id: id(
      'Data warehouse id (see `list_datawarehouses`). Omitted: the Trino one (options.type trino).',
    ).optional(),
    max_rows: z
      .number()
      .int()
      .min(1)
      .max(SERVER_MAX_ROWS)
      .optional()
      .describe(`Rows per page (default 50, at most ${SERVER_MAX_ROWS}).`),
    page: z.number().int().min(0).optional().describe('Page number, starting at 0.'),
    max_cell_chars: z
      .number()
      .int()
      .min(16)
      .max(65_536)
      .optional()
      .describe('Longer text cells are cut (default 1000 characters).'),
  },
  operations: [
    { method: 'POST', path: '/datawarehouses/{datawarehouseId}/queries', operationId: 'queryDataWarehouse' },
    {
      method: 'GET',
      path: '/datawarehouses',
      operationId: 'findDataWarehouses',
      when: 'datawarehouse_id omitted: the tenant’s Trino warehouse (options.type trino, managed first)',
    },
  ],
  async run(context, args) {
    const violation = readOnlyViolation(args.sql);
    if (violation) throw new TypeError(`Refused before sending: ${violation}.`);
    const warehouse = args.datawarehouse_id ? { id: args.datawarehouse_id } : await defaultWarehouse(context);
    const limit = args.max_rows ?? 50;
    const page = args.page ?? 0;
    const { data } = await context.api.call<QueryResult>({
      method: 'POST',
      path: `/datawarehouses/${encodeURIComponent(warehouse.id)}/queries`,
      contentType: MEDIA.query,
      accept: MEDIA.query,
      body: { sql: args.sql, limit, page },
    });
    const maxCell = args.max_cell_chars ?? 1000;
    let cutCells = 0;
    const rows = (data?.rows ?? []).slice(0, limit).map((row) =>
      (Array.isArray(row) ? row : [row]).map((cell) => {
        const trimmed = trimCell(cell, maxCell);
        if (trimmed.cut) cutCells += 1;
        return trimmed.value;
      }),
    );
    return {
      datawarehouse: pick(warehouse, ['id', 'name', 'type', 'engine']),
      columns: (data?.columns ?? []).map((column) => pick(column, ['name', 'type'])),
      row_count: rows.length,
      rows,
      page: data?.page ?? page,
      has_more: data?.truncated === true,
      ...(data?.truncated ? { next_page: (data?.page ?? page) + 1 } : {}),
      ...(cutCells > 0 ? { cells_cut: cutCells, cell_limit_chars: maxCell } : {}),
      ...(data?.elapsed_ms === undefined ? {} : { elapsed_ms: data.elapsed_ms }),
    };
  },
});

export const sqlReadTools = [querySql];
