// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { PreconditionError } from '../api/errors.ts';
import { defineTool, type ToolContext } from './types.ts';
import { id, items, pick } from './shared.ts';

/**
 * `query_sql` (ADR 0020 §5, ADR 0033 amendée le 2026-10-06) : une requête SQL de LECTURE sur un
 * entrepôt de données du locataire, par `POST /datawarehouses/{id}/queries` (`queryDataWarehouse`).
 *
 * Trois barrières, de la moins chère à celle qui fait foi :
 * 1. ici, AVANT le réseau : une seule instruction, qui commence par SELECT, WITH, SHOW, DESCRIBE ou
 *    EXPLAIN (pas EXPLAIN ANALYZE, qui exécute) ;
 * 2. graal-api : même liste blanche, droit `/datawarehouse/read`, et refus de toute table hors de
 *    l'entrepôt (400 `DATAWAREHOUSE_QUERY_FORBIDDEN`, uniforme que l'objet existe ou non) ;
 * 3. le moteur : Trino sur le seul schéma du locataire, ou une connexion JDBC en lecture seule.
 *
 * La sortie est taillée pour le contexte d'un modèle : `max_rows` (50 par défaut, 1000 au plus,
 * le plafond du serveur `graal.datawarehouse.query.max-rows`) et des cellules coupées à
 * `max_cell_chars`. Le serveur coupe déjà une cellule à 64 Kio et une page à 8 Mio (`truncated`).
 */

/** Plafond de page de graal-api (`DataWarehouseManager`, `graal.datawarehouse.query.max-rows`). */
export const SERVER_MAX_ROWS = 1000;

const READ_KEYWORDS = new Set(['SELECT', 'WITH', 'SHOW', 'DESCRIBE', 'EXPLAIN']);

/** Retire les commentaires SQL de tête (`-- …` et `/* … *\/`) et les blancs. */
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
 * Le motif d'un refus, ou `undefined` si l'instruction est une lecture admise. Volontairement
 * plus strict que le serveur : un `;` suivi d'autre chose qu'un blanc est refusé, même dans une
 * chaîne — l'agent réécrit, il ne contourne pas.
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

type Warehouse = { id?: string; name?: string; type?: string; options?: { type?: unknown } | null };

/**
 * Rang d'un entrepôt candidat par défaut (plus petit = préféré), `undefined` s'il n'est pas Trino.
 * Le moteur est `options.type` ; le `type` de premier niveau est le MODE (`managed` | `external`),
 * comme le lisent graal-api (`DataWarehouseManager#isPlatformTrino` : `managed` et `TrinoOptions`)
 * et la console (`warehouseEngine(options.type)`, `warehouseKind(type)`). Sur dev (2026-10-15),
 * l'entrepôt de la plateforme est `{ type: 'managed', options: { type: 'trino' } }` : chercher
 * `type === 'trino'` ne le trouvait pas. Le `type: 'trino'` de premier niveau (forme ancienne) reste
 * accepté en dernier recours.
 */
export function trinoRank(warehouse: Warehouse): number | undefined {
  if (typeof warehouse.id !== 'string' || !warehouse.id) return undefined;
  const engine = warehouse.options?.type;
  if (engine === 'trino') return warehouse.type === 'managed' ? 0 : 1;
  if (warehouse.type === 'trino' && (engine === undefined || engine === null)) return 2;
  return undefined;
}

/** L'entrepôt Trino de la plateforme pour le locataire, quand l'appelant n'en nomme pas. */
async function defaultWarehouse(
  context: ToolContext,
): Promise<{ id: string; name?: string; type?: string; engine: 'trino' }> {
  const { data } = await context.api.call<unknown>({
    method: 'GET',
    path: '/datawarehouses',
    query: { page: 0, size: 200 },
    accept: MEDIA.datawarehouse,
  });
  let best: { warehouse: Warehouse & { id: string }; rank: number } | undefined;
  for (const warehouse of items<Warehouse>(data).items) {
    const rank = trinoRank(warehouse);
    if (rank !== undefined && (!best || rank < best.rank)) {
      best = { warehouse: warehouse as Warehouse & { id: string }, rank };
    }
  }
  if (!best) {
    throw new PreconditionError(
      `Le locataire « ${context.tenant.tenant} » n'a aucun entrepôt Trino lisible par l'agent.`,
      'Nommer un entrepôt (`datawarehouse_id`, voir `list_datawarehouses`), ou demander le rôle /datawarehouse/read sur celui du locataire.',
    );
  }
  const { id, name, type } = best.warehouse;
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
      when: 'datawarehouse_id omis : l’entrepôt Trino du locataire (options.type trino, managed d’abord)',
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
