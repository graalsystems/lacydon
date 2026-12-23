// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { z } from 'zod';
import { OutOfScopeError } from '../api/errors.ts';
import { JSON_PATCH, MEDIA } from '../api/media.ts';
import { REDACTED } from '../api/redact.ts';
import { recipientsFor } from '../notify.ts';
import { scrubUriCredentials } from './lineage.ts';
import { trimCell } from './sql.ts';
import { defineTool, type ContractOperation, type ToolContext } from './types.ts';
import { items, notification, NOTIFY_OPERATIONS, pick } from './shared.ts';

/**
 * Data catalog, from discovery to query (governance layer, contract 929e8437,
 * 2026-10-19).
 *
 * The path of an agent, without guessing anything: `search_catalog` (facets) → `get_table` (columns,
 * `qualified_name`, owner, tags, certification, glossary, quality, status) → `preview_table`
 * → `query_sql` with the `qualified_name`. Around it: Iceberg statistics and history, glossary.
 *
 * Seven reads (`search_catalog`, `get_table`, `preview_table`, `get_table_statistics`,
 * `get_table_history`, `list_glossary_terms`, `get_glossary_term`) and five writes
 * (`set_table_owner`, `set_table_tags`, `set_column_classification`, `certify_table`,
 * `synchronize_catalog`): the writes follow `set_table_description` — read before patch,
 * RFC 6902 JSON Patch, "nothing to change" refusal without writing, "Agent" notification; the agent's
 * policy (ADR 0080 §6) is applied to them by graal-api, as to any write (`governed`).
 *
 * Designating a level: graal-api resolves a layer, a database, a table or a column by its `id`
 * OR its `technical_name`, never by its displayed `name` ("Raw" is not `raw`: 404, measured on
 * 2026-09-28). `withCatalogKeys` first tries as is; on a 404, it rereads the lists of the level
 * and accepts the displayed name (case-insensitive) if it is unique, then replays ONCE. Nothing is reread
 * as long as the key passed is the right one: the common case costs no extra call.
 *
 * Masking: a table location (`uri`, `public_uri`, Iceberg properties) that carried
 * credentials (`s3://key:secret@host`) has its secret part masked (`scrubUriCredentials`), in addition
 * to the `redactSecrets` net which only sees key NAMES.
 */

// --- masquage ------------------------------------------------------------------------------

/**
 * Property names that carry secrets, written in the Iceberg or driver manner
 * (`s3.secret-access-key`, `s3.session-token`, `adls.sas-token.<account>`, `connection.password`…):
 * the `redactSecrets` net only recognizes names with `_` (review of 2026-10-19). A Spark job can
 * set any table property: we normalize `.` and `-` before testing.
 */
const SECRET_PROPERTY =
  /(secret|password|passwd|token|credential|private_key|access_key|api_key|sas|signature)/;

const isSecretProperty = (key: string) => SECRET_PROPERTY.test(key.toLowerCase().replace(/[.-]/g, '_'));

/** Masks URIs with credentials AND values stored under a secret property name, at any depth. */
export function scrubCatalog(value: unknown, depth = 0): unknown {
  if (depth > 32 || value === null || typeof value !== 'object') return scrubUriCredentials(value);
  if (Array.isArray(value)) return value.map((item) => scrubCatalog(item, depth + 1));
  return Object.fromEntries(
    Object.entries(value as Record<string, unknown>).map(([key, inner]) => [
      key,
      isSecretProperty(key) ? REDACTED : scrubCatalog(inner, depth + 1),
    ]),
  );
}

// --- designation of a catalog level ----------------------------------------------------------

/**
 * Key of a catalog level: `id`, `technical_name` or displayed name (spaces allowed). It goes
 * into a path segment, encoded: we refuse whatever could change its shape.
 */
export const catalogKey = (what: string) =>
  z
    .string()
    .min(1)
    .max(200)
    // eslint-disable-next-line no-control-regex -- this is precisely what we reject
    .refine((value) => !/[/\\?#%\u0000-\u001f]/.test(value), `${what}: no '/', '\\', '?', '#', '%'`)
    .refine((value) => value.trim() === value && value !== '.' && value !== '..', `${what}: not a name`)
    .describe(what);

export type CatalogKeys = {
  layer: string;
  database?: string | undefined;
  table?: string | undefined;
  field?: string | undefined;
};

type Level = 'layer' | 'database' | 'table' | 'field';
const LEVELS: Level[] = ['layer', 'database', 'table', 'field'];

const enc = encodeURIComponent;

export function layerPath(keys: Pick<CatalogKeys, 'layer'>): string {
  return `/layers/${enc(keys.layer)}`;
}

export function tablePath(keys: CatalogKeys): string {
  return `/layers/${enc(keys.layer)}/databases/${enc(keys.database ?? '')}/tables/${enc(keys.table ?? '')}`;
}

/** The lists reread to accept a displayed name, per level (declared for `contract.test.ts`). */
const LIST_OPERATIONS: Record<Level, ContractOperation> = {
  layer: {
    method: 'GET',
    path: '/layers',
    operationId: 'findLayers',
    when: 'on 404: the layer designated by its display name',
  },
  database: {
    method: 'GET',
    path: '/layers/{layer_name}/databases',
    operationId: 'findDatabases',
    when: 'on 404: the database designated by its display name',
  },
  table: {
    method: 'GET',
    path: '/layers/{layer_name}/databases/{database_name}/tables',
    operationId: 'findTables1',
    when: 'on 404: the table designated by its display name',
  },
  field: {
    method: 'GET',
    path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}/fields',
    operationId: 'findFields',
    when: 'on 404: the column designated by its display name',
  },
};

/** The resolution operations down to and including the `deepest` level. */
export function resolveOperations(deepest: Level): ContractOperation[] {
  return LEVELS.slice(0, LEVELS.indexOf(deepest) + 1).map((level) => LIST_OPERATIONS[level]);
}

const LIST_OF: Record<Level, { media: string; path: (keys: CatalogKeys) => string; code: string }> = {
  layer: { media: MEDIA.layer, path: () => '/layers', code: 'LAYER_NOT_FOUND' },
  database: {
    media: MEDIA.database,
    path: (keys) => `/layers/${enc(keys.layer)}/databases`,
    code: 'DATABASE_NOT_FOUND',
  },
  table: {
    media: MEDIA.table,
    path: (keys) => `/layers/${enc(keys.layer)}/databases/${enc(keys.database ?? '')}/tables`,
    code: 'TABLE_NOT_FOUND',
  },
  field: { media: MEDIA.field, path: (keys) => `${tablePath(keys)}/fields`, code: 'FIELD_NOT_FOUND' },
};

type Entry = { id?: unknown; technical_name?: unknown; name?: unknown };

const str = (value: unknown): string | undefined => (typeof value === 'string' ? value : undefined);

/**
 * The key that graal-api resolves for certain: `technical_name`, otherwise `id` (never the displayed name,
 * which it does not resolve). It goes back into a path: revalidated by `catalogKey` (no `..`, no `/`…).
 */
const keyOf = (entry: Entry): string | undefined => {
  const key = str(entry.technical_name) ?? str(entry.id);
  return key !== undefined && catalogKey('key').safeParse(key).success ? key : undefined;
};

/** Displayed name of an entry, for messages. */
const labelOf = (entry: Entry): string | undefined =>
  str(entry.technical_name) ?? str(entry.id) ?? str(entry.name);

/** Exact on `id` or `technical_name`, otherwise case-insensitive on `technical_name` or `name`, if unique. */
export function matchCatalogEntry(entries: Entry[], wanted: string): Entry | Entry[] {
  const exact = entries.find((entry) => entry.id === wanted || entry.technical_name === wanted);
  if (exact) return exact;
  const lower = wanted.toLowerCase();
  const loose = entries.filter((entry) =>
    [entry.technical_name, entry.name].some((value) => str(value)?.toLowerCase() === lower),
  );
  return loose.length === 1 ? loose[0]! : loose;
}

/**
 * Rereads each designated level and returns keys that graal-api resolves. A level not found throws a
 * 404 with the `code` of the level, whose `hint` names what exists (at most 20 names).
 */
export async function resolveCatalogKeys(context: ToolContext, keys: CatalogKeys): Promise<CatalogKeys> {
  const resolved: CatalogKeys = { layer: keys.layer };
  for (const level of LEVELS) {
    const wanted = keys[level];
    if (wanted === undefined) break;
    const list = LIST_OF[level];
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: list.path(resolved),
      accept: list.media,
    });
    const entries = items<Entry>(data).items;
    const found = matchCatalogEntry(entries, wanted);
    if (Array.isArray(found)) {
      const names = (found.length > 0 ? found : entries)
        .map((entry) =>
          str(entry.name) && str(entry.name) !== labelOf(entry)
            ? `${labelOf(entry)} (${str(entry.name)})`
            : labelOf(entry),
        )
        .filter((name): name is string => name !== undefined)
        .slice(0, 20);
      const ambiguous = found.length > 1;
      throw new ApiError(
        404,
        {
          code: list.code,
          message: ambiguous
            ? `Several ${level}s are named '${wanted}': designate one by its technical_name or id.`
            : `No ${level} '${wanted}'${level === 'layer' ? '' : ` in ${describeKeys(resolved)}`}.`,
          hint:
            names.length > 0
              ? `Known ${level}s: ${names.join(', ')}.`
              : `No ${level} here: see search_catalog.`,
        },
        `${level} not found`,
      );
    }
    const key = keyOf(found);
    if (key === undefined) {
      // Neither `technical_name` nor `id` safe to replay in a path: we stop there.
      throw new ApiError(
        404,
        { code: list.code, message: `The ${level} '${wanted}' has no usable technical_name or id.` },
        `${level} not found`,
      );
    }
    resolved[level] = key;
  }
  return resolved;
}

function describeKeys(keys: CatalogKeys): string {
  return [keys.layer, keys.database, keys.table].filter(Boolean).join('.');
}

const sameKeys = (a: CatalogKeys, b: CatalogKeys) => LEVELS.every((level) => a[level] === b[level]);

/**
 * Calls `call` with the given keys; on a 404, resolves the levels through their lists (displayed
 * name accepted) and replays once with the resolved keys. If everything already exists under these keys, the
 * 404 says something else (the table has left the engine, for example): it is passed up as is.
 */
export async function withCatalogKeys<T>(
  context: ToolContext,
  keys: CatalogKeys,
  call: (keys: CatalogKeys) => Promise<T>,
): Promise<{ result: T; keys: CatalogKeys; resolved_from?: CatalogKeys }> {
  // A tool's arguments carry other fields: only the catalog keys count.
  const wanted: CatalogKeys = { layer: keys.layer };
  for (const level of LEVELS.slice(1)) if (keys[level] !== undefined) wanted[level] = keys[level];
  try {
    return { result: await call(wanted), keys: wanted };
  } catch (error) {
    if (!(error instanceof ApiError) || error.status !== 404) throw error;
    const resolved = await resolveCatalogKeys(context, wanted);
    if (sameKeys(resolved, wanted)) throw error;
    return { result: await call(resolved), keys: resolved, resolved_from: wanted };
  }
}

/**
 * What a result says about the targeted table: `target` carries the keys that graal-api resolved (to
 * be reused as is in the next call) and `resolved_from` the original displayed name.
 */
function located(found: { keys: CatalogKeys; resolved_from?: CatalogKeys }) {
  return {
    target: {
      layer: found.keys.layer,
      database: found.keys.database,
      table: found.keys.table,
      ...(found.keys.field === undefined ? {} : { column: found.keys.field }),
    },
    ...(found.resolved_from ? { resolved_from: found.resolved_from } : {}),
  };
}

const tableShape = {
  layer: catalogKey('Layer: technical_name, id or displayed name (from list_catalog or search_catalog).'),
  database: catalogKey('Database: technical_name, id or displayed name.'),
  table: catalogKey('Table: technical_name, id or displayed name.'),
};

const TABLE_OPERATION = {
  method: 'GET',
  path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}',
  operationId: 'findTableById',
} as const satisfies ContractOperation;

// --- projections -----------------------------------------------------------------------------

const TABLE_FIELDS = [
  'id',
  'name',
  'technical_name',
  'description',
  'type',
  'format',
  'qualified_name',
  'engine',
  'status',
  'dropped_at',
  'owner',
  'stewards',
  'tags',
  'glossary_terms',
  'certification',
  'uri',
  'public_uri',
  'properties',
  'metadata',
  'created',
  'updated',
] as const;

const COLUMN_FIELDS = [
  'name',
  'technical_name',
  'type',
  'trino_type',
  'nullable',
  'description',
  'classification',
  'tags',
  'glossary_terms',
  'status',
  'dropped_at',
  'position',
] as const;

type Loose = Record<string, unknown>;

/** Quality status of the last run that wrote the table: `metadata.quality_status` (like GET /tables). */
function qualityOf(table: Loose): string {
  const metadata = table['metadata'];
  const status = metadata && typeof metadata === 'object' ? (metadata as Loose)['quality_status'] : undefined;
  return typeof status === 'string' ? status : 'unknown';
}

function sortedColumns(fields: Loose[]): Loose[] {
  return [...fields].sort((a, b) => {
    const pa = typeof a['position'] === 'number' ? a['position'] : Number.MAX_SAFE_INTEGER;
    const pb = typeof b['position'] === 'number' ? b['position'] : Number.MAX_SAFE_INTEGER;
    return pa - pb;
  });
}

/** How to query the table: the engine's `qualified_name`, or why it is not possible. */
function queryHint(table: Loose) {
  const qualified = str(table['qualified_name']);
  if (table['status'] === 'dropped') {
    return {
      queryable: false,
      reason:
        'The table disappeared from the engine catalog (status dropped): its governance is kept, its data is not readable.',
    };
  }
  if (!qualified) {
    return {
      queryable: false,
      reason: 'No engine reference (no qualified_name): neither preview_table nor query_sql can read it.',
    };
  }
  return {
    queryable: true,
    qualified_name: qualified,
    example: `SELECT * FROM ${qualified} LIMIT 10`,
    next: 'preview_table for a sample, then query_sql with this qualified_name.',
  };
}

// --- reads --------------------------------------------------------------------------------

export const getTable = defineTool({
  name: 'get_table',
  title: 'Get a catalog table',
  description:
    'Everything needed to query one catalog table without guessing: its `qualified_name` (the full engine name ' +
    'to write in query_sql, e.g. iceberg.t_acme.sales) and `engine`, its columns (type, Trino type, nullable, ' +
    'description, classification, tags), owner, stewards, tags, certification, glossary terms, data quality status ' +
    'of the last run that wrote it, and status (active, or dropped from the engine). Layer, database and table ' +
    'are designated by technical_name, id or displayed name (from search_catalog or list_catalog).',
  readOnly: true,
  inputShape: {
    ...tableShape,
    include_dropped_columns: z
      .boolean()
      .optional()
      .describe('Also list columns that disappeared from the engine schema (default false).'),
  },
  operations: [
    TABLE_OPERATION,
    { ...LIST_OPERATIONS.field, when: 'the columns of the table' },
    ...resolveOperations('table'),
  ],
  async run(context, args) {
    const found = await withCatalogKeys(context, args, (keys) =>
      context.api.call<Loose>({ method: 'GET', path: tablePath(keys), accept: MEDIA.table }),
    );
    const { data: fieldData } = await context.api.call<unknown>({
      method: 'GET',
      path: `${tablePath(found.keys)}/fields`,
      accept: MEDIA.field,
    });
    const table = (found.result.data ?? {}) as Loose;
    const all = sortedColumns(items<Loose>(fieldData).items.map((field) => pick(field, COLUMN_FIELDS)));
    const dropped = all.filter((column) => column['status'] === 'dropped');
    const columns = args.include_dropped_columns
      ? all
      : all.filter((column) => column['status'] !== 'dropped');
    return scrubCatalog({
      ...located(found),
      table: pick(table, TABLE_FIELDS),
      quality_status: qualityOf(table),
      column_count: columns.length,
      columns,
      ...(dropped.length > 0 && !args.include_dropped_columns
        ? { dropped_columns: dropped.map((column) => column['name']) }
        : {}),
      query: queryHint(table),
    });
  },
});

const TAG = z
  .string()
  .regex(/^[a-z0-9_.:-]{1,64}$/, 'tag: lower case, [a-z0-9_.:-], 64 characters at most')
  .describe('A tag: lower case, [a-z0-9_.:-], 64 characters at most.');

const PRINCIPAL = z
  .string()
  .regex(/^(user|group):[A-Za-z0-9][A-Za-z0-9._@:-]{0,127}$/, 'owner: user:<id> or group:<id>');

const CERTIFICATIONS = ['certified', 'deprecated', 'none'] as const;
const QUALITIES = ['passed', 'warning', 'failed', 'unknown'] as const;
export const CLASSIFICATIONS = ['public', 'internal', 'confidential', 'sensitive', 'pii'] as const;

/** Free text sent as a query parameter: bounded, without control characters. */
const text = (what: string, max: number) =>
  z
    .string()
    .min(1)
    .max(max)
    // eslint-disable-next-line no-control-regex -- this is precisely what we reject
    .refine((value) => !/[\u0000-\u001f]/.test(value), `${what} must not contain control characters`)
    .describe(what);

const SEARCH_FIELDS = [
  'layer',
  'layer_id',
  'database',
  'database_id',
  'table',
  'table_id',
  'qualified_name',
  'format',
  'status',
  'description',
  'owner',
  'certification',
  'tags',
  'classifications',
  'matched_fields',
  'quality_status',
] as const;

export const searchCatalog = defineTool({
  name: 'search_catalog',
  title: 'Search the catalog',
  description:
    'Search the catalog across every layer the caller can read: table names, descriptions, tags, glossary terms ' +
    'and column names, with facet filters (layer, format, tag, owner, certification, quality, column ' +
    'classification, column name). Each hit gives layer, database, table, `qualified_name`, owner, certification, ' +
    'tags, classifications and data quality status; `facets: true` adds the counts per facet. Then get_table with ' +
    'the same layer, database and table for its columns and the qualified_name to use in query_sql.',
  readOnly: true,
  inputShape: {
    search: text(
      'Substring of a table name, description, tag, glossary term or column name. Omitted: the first tables.',
      200,
    ).optional(),
    layer: catalogKey('Only this layer: technical_name, id or displayed name.').optional(),
    format: z
      .string()
      .regex(/^[A-Za-z0-9_-]{1,32}$/, 'format: e.g. iceberg, parquet')
      .optional()
      .describe('Only this table format (iceberg, parquet…).'),
    tag: TAG.optional(),
    owner: PRINCIPAL.optional().describe('Only tables owned by user:<id> or group:<id>.'),
    certification: z.enum(CERTIFICATIONS).optional().describe('Only this certification status.'),
    quality: z
      .enum(QUALITIES)
      .optional()
      .describe('Only this data quality status (last run that wrote the table).'),
    classification: z
      .enum(CLASSIFICATIONS)
      .optional()
      .describe('Only tables with a column of this classification (e.g. pii).'),
    column: text('Only tables having a column whose name contains this text.', 128).optional(),
    include_dropped: z
      .boolean()
      .optional()
      .describe('Also tables that disappeared from the engine (status dropped). Default false.'),
    facets: z
      .boolean()
      .optional()
      .describe('Also return the counts per facet for the same filters (one more call).'),
    limit: z
      .number()
      .int()
      .min(1)
      .max(200)
      .optional()
      .describe('At most this many tables (1-200, default 50).'),
  },
  operations: [
    { method: 'GET', path: '/tables', operationId: 'searchCatalogTables' },
    { method: 'GET', path: '/tables/facets', operationId: 'findCatalogTableFacets', when: 'facets' },
    { ...LIST_OPERATIONS.layer, when: 'layer filter: its technical_name' },
  ],
  async run(context, args) {
    const layer =
      args.layer === undefined ? undefined : (await resolveCatalogKeys(context, { layer: args.layer })).layer;
    const filters = {
      ...(args.search === undefined ? {} : { search: args.search }),
      ...(layer === undefined ? {} : { layer }),
      ...(args.format === undefined ? {} : { format: args.format }),
      ...(args.tag === undefined ? {} : { tag: args.tag }),
      ...(args.owner === undefined ? {} : { owner: args.owner }),
      ...(args.certification === undefined ? {} : { certification: args.certification }),
      ...(args.quality === undefined ? {} : { quality: args.quality }),
      ...(args.classification === undefined ? {} : { classification: args.classification }),
      ...(args.column === undefined ? {} : { column: args.column }),
      ...(args.include_dropped === undefined ? {} : { include_dropped: args.include_dropped }),
    };
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/tables',
      query: { ...filters, ...(args.limit === undefined ? {} : { limit: args.limit }) },
      accept: MEDIA.table,
    });
    const tables = items<unknown>(data).items.map((table) => pick(table, SEARCH_FIELDS));
    let facets: Loose | undefined;
    if (args.facets) {
      const { data: counts } = await context.api.call<Loose>({
        method: 'GET',
        path: '/tables/facets',
        query: filters,
        accept: MEDIA.tablefacets,
      });
      facets = pick(counts, ['total', 'facets']);
    }
    return {
      ...(Object.keys(filters).length === 0 ? {} : { filters }),
      total: tables.length,
      tables,
      ...(facets ? { matching_total: facets['total'], facets: facets['facets'] } : {}),
      next: 'get_table with layer, database and table of a hit: columns and the qualified_name for query_sql.',
    };
  },
});

export const previewTable = defineTool({
  name: 'preview_table',
  title: 'Preview a catalog table',
  description:
    'A sample of the rows of one catalog table (SELECT * … LIMIT n through the Trino warehouse, under the rights ' +
    'of the caller): column names and types, then the rows. `limit` 1-100 (default 20). Long text cells are cut. ' +
    'A table without engine reference (no qualified_name in get_table) cannot be previewed; to filter or ' +
    'aggregate, use query_sql with the qualified_name.',
  readOnly: true,
  inputShape: {
    ...tableShape,
    limit: z.number().int().min(1).max(100).optional().describe('Rows, 1-100 (default 20).'),
    max_cell_chars: z
      .number()
      .int()
      .min(16)
      .max(65_536)
      .optional()
      .describe('Longer text cells are cut (default 1000 characters).'),
  },
  operations: [
    {
      method: 'GET',
      path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}/preview',
      operationId: 'previewTable',
    },
    ...resolveOperations('table'),
  ],
  async run(context, args) {
    const limit = args.limit ?? 20;
    const found = await withCatalogKeys(context, args, (keys) =>
      context.api.call<Loose>({
        method: 'GET',
        path: `${tablePath(keys)}/preview`,
        query: { limit },
        accept: MEDIA.tablepreview,
      }),
    );
    const preview = (found.result.data ?? {}) as Loose;
    const maxCell = args.max_cell_chars ?? 1000;
    let cutCells = 0;
    const rows = (Array.isArray(preview['rows']) ? (preview['rows'] as unknown[]) : [])
      .slice(0, limit)
      .map((row) =>
        (Array.isArray(row) ? row : [row]).map((cell) => {
          const trimmed = trimCell(cell, maxCell);
          if (trimmed.cut) cutCells += 1;
          return trimmed.value;
        }),
      );
    const columns = Array.isArray(preview['columns'])
      ? (preview['columns'] as unknown[]).map((column) => pick(column, ['name', 'type']))
      : [];
    return scrubCatalog({
      ...located(found),
      ...(str(preview['qualified_name']) ? { qualified_name: preview['qualified_name'] } : {}),
      columns,
      row_count: rows.length,
      rows,
      truncated: preview['truncated'] === true,
      ...(cutCells > 0 ? { cells_cut: cutCells, cell_limit_chars: maxCell } : {}),
    });
  },
});

export const getTableStatistics = defineTool({
  name: 'get_table_statistics',
  title: 'Get catalog table statistics',
  description:
    'Statistics of one catalog table from its Iceberg metadata, without scanning the data: rows, files and size ' +
    'of the current snapshot, partition spec, sort order, and per column the value, null and NaN counts, min and ' +
    'max (and the distinct count when a Trino ANALYZE wrote one). `complete: false` means the column metrics come ' +
    'from the first 10000 data files only.',
  readOnly: true,
  inputShape: tableShape,
  operations: [
    {
      method: 'GET',
      path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}/statistics',
      operationId: 'findTableStatistics',
    },
    ...resolveOperations('table'),
  ],
  async run(context, args) {
    const found = await withCatalogKeys(context, args, (keys) =>
      context.api.call<Loose>({
        method: 'GET',
        path: `${tablePath(keys)}/statistics`,
        accept: MEDIA.tablestatistics,
      }),
    );
    return {
      ...located(found),
      statistics: pick(found.result.data, [
        'snapshot_id',
        'record_count',
        'file_count',
        'delete_file_count',
        'total_size_bytes',
        'partition_spec',
        'sort_order',
        'columns',
        'files_scanned',
        'complete',
        'computed_at',
      ]),
    };
  },
});

export const getTableHistory = defineTool({
  name: 'get_table_history',
  title: 'Get catalog table history',
  description:
    'The Iceberg history of one catalog table (its snapshots), newest first: snapshot id, parent, commit time, ' +
    'operation (append, overwrite, replace, delete), whether it is the current one, and rows and files added or ' +
    'removed. Tells when and how the data last changed. `limit` 1-500 (default 50).',
  readOnly: true,
  inputShape: {
    ...tableShape,
    limit: z
      .number()
      .int()
      .min(1)
      .max(500)
      .optional()
      .describe('At most this many snapshots (1-500, default 50).'),
  },
  operations: [
    {
      method: 'GET',
      path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}/snapshots',
      operationId: 'findTableSnapshots',
    },
    ...resolveOperations('table'),
  ],
  async run(context, args) {
    const found = await withCatalogKeys(context, args, (keys) =>
      context.api.call<unknown>({
        method: 'GET',
        path: `${tablePath(keys)}/snapshots`,
        query: args.limit === undefined ? {} : { limit: args.limit },
        accept: MEDIA.tablesnapshot,
      }),
    );
    const snapshots = items<unknown>(found.result.data).items.map((snapshot) =>
      pick(snapshot, [
        'snapshot_id',
        'parent_id',
        'committed_at',
        'operation',
        'current',
        'schema_id',
        'summary',
      ]),
    );
    const current = snapshots.find((snapshot) => snapshot['current'] === true);
    return {
      ...located(found),
      total: snapshots.length,
      ...(current ? { current_snapshot_id: current['snapshot_id'] } : {}),
      snapshots,
    };
  },
});

const TERM_FIELDS = ['id', 'name', 'description', 'synonyms', 'owner', 'created', 'updated'] as const;

export const listGlossaryTerms = defineTool({
  name: 'list_glossary_terms',
  title: 'List glossary terms',
  description:
    'The business glossary of the tenant: each term with its id, name, description, synonyms and owner, by name. ' +
    'Filter with `search` (substring of the name, a synonym or the description). get_glossary_term gives the ' +
    'tables and columns a term is attached to.',
  readOnly: true,
  inputShape: {
    search: text('Substring of the name, a synonym or the description.', 200).optional(),
    limit: z
      .number()
      .int()
      .min(1)
      .max(500)
      .optional()
      .describe('At most this many terms (1-500, default 100).'),
  },
  operations: [{ method: 'GET', path: '/glossary/terms', operationId: 'findGlossaryTerms' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/glossary/terms',
      query: {
        ...(args.search === undefined ? {} : { search: args.search }),
        ...(args.limit === undefined ? {} : { limit: args.limit }),
      },
      accept: MEDIA.glossaryterm,
    });
    const terms = items<unknown>(data).items.map((term) => pick(term, TERM_FIELDS));
    return { ...(args.search === undefined ? {} : { search: args.search }), total: terms.length, terms };
  },
});

const TERM_ID = /^[A-Za-z0-9][A-Za-z0-9._:-]{0,127}$/;

export const getGlossaryTerm = defineTool({
  name: 'get_glossary_term',
  title: 'Get a glossary term',
  description:
    'One term of the business glossary (by id, or by its exact name or synonym): definition, synonyms, owner, ' +
    'and the tables and columns it is attached to, each with its layer, database, table and `qualified_name` — ' +
    'only those in layers the caller can read.',
  readOnly: true,
  inputShape: {
    term: text('Id of the term (from list_glossary_terms), or its exact name or a synonym.', 200),
  },
  operations: [
    { method: 'GET', path: '/glossary/terms/{term_id}', operationId: 'findGlossaryTermById' },
    { method: 'GET', path: '/glossary/terms/{term_id}/assets', operationId: 'findGlossaryTermAssets' },
    {
      method: 'GET',
      path: '/glossary/terms',
      operationId: 'findGlossaryTerms',
      when: 'term is not a known id: search by name or synonym',
    },
  ],
  async run(context, args) {
    const term = await findTerm(context, args.term);
    const termId = str(term['id']);
    if (termId === undefined || !TERM_ID.test(termId)) {
      throw new ApiError(404, {
        code: 'GLOSSARY_TERM_NOT_FOUND',
        message: 'The glossary term has no usable id.',
      });
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `/glossary/terms/${enc(termId)}/assets`,
      accept: MEDIA.glossaryterm,
    });
    const assets = items<unknown>(data).items.map((asset) =>
      pick(asset, ['kind', 'layer', 'layer_id', 'database', 'table', 'field', 'qualified_name']),
    );
    return { term: pick(term, TERM_FIELDS), asset_count: assets.length, assets };
  },
});

async function findTerm(context: ToolContext, wanted: string): Promise<Loose> {
  if (TERM_ID.test(wanted)) {
    try {
      const { data } = await context.api.call<Loose>({
        method: 'GET',
        path: `/glossary/terms/${enc(wanted)}`,
        accept: MEDIA.glossaryterm,
      });
      if (data && typeof data === 'object') return data;
    } catch (error) {
      if (!(error instanceof ApiError) || error.status !== 404) throw error;
    }
  }
  const { data } = await context.api.call<unknown>({
    method: 'GET',
    path: '/glossary/terms',
    query: { search: wanted },
    accept: MEDIA.glossaryterm,
  });
  const candidates = items<Loose>(data).items;
  const lower = wanted.toLowerCase();
  const exact = candidates.filter(
    (term) =>
      str(term['name'])?.toLowerCase() === lower ||
      (Array.isArray(term['synonyms']) && term['synonyms'].some((s) => str(s)?.toLowerCase() === lower)),
  );
  if (exact.length === 1) return exact[0]!;
  const names = (exact.length > 1 ? exact : candidates)
    .map((term) => `${term['name']} (${term['id']})`)
    .slice(0, 20);
  throw new ApiError(
    404,
    {
      code: 'GLOSSARY_TERM_NOT_FOUND',
      message:
        exact.length > 1
          ? `Several glossary terms match '${wanted}': designate one by its id.`
          : `No glossary term '${wanted}'.`,
      hint: names.length > 0 ? `Close terms: ${names.join(', ')}.` : 'See list_glossary_terms.',
    },
    'glossary term not found',
  );
}

// --- writes -------------------------------------------------------------------------------

type Patch = { op: 'add' | 'replace' | 'remove'; path: string; value?: unknown };

/** RFC 6902: `replace` requires the member to exist, `add` otherwise. */
const setOp = (present: unknown): 'add' | 'replace' =>
  present === undefined || present === null ? 'add' : 'replace';

/** Reads the table (displayed name accepted), refuses "nothing to change", applies the patch, notifies. */
async function patchTable(
  context: ToolContext,
  args: CatalogKeys,
  action: string,
  plan: (before: Loose) => { patch: Patch[]; unchanged?: string },
  message: { icon: string; subject: (qualified: string) => string; body: (qualified: string) => string },
  vars: Record<string, string> = {},
) {
  const found = await withCatalogKeys(context, args, (keys) =>
    context.api.call<Loose>({ method: 'GET', path: tablePath(keys), accept: MEDIA.table }),
  );
  const before = (found.result.data ?? {}) as Loose;
  const qualified = describeKeys(found.keys);
  const { patch, unchanged } = plan(before);
  if (unchanged !== undefined || patch.length === 0) {
    throw new OutOfScopeError(
      `Table ${qualified} ${unchanged ?? 'is already in this state'}.`,
      'No write issued: nothing to change.',
    );
  }
  const { data } = await context.api.call<Loose>({
    method: 'PATCH',
    path: tablePath(found.keys),
    contentType: JSON_PATCH,
    accept: MEDIA.table,
    body: patch,
  });
  const notified = await context.notify({
    icon: message.icon,
    subject: message.subject(qualified),
    body: message.body(qualified),
    vars: {
      action,
      layer: found.keys.layer,
      database: found.keys.database ?? '',
      table: found.keys.table ?? '',
      ...vars,
    },
    to: await recipientsFor(context.api, undefined),
  });
  return {
    ...located(found),
    table: scrubCatalog(pick(data, TABLE_FIELDS)),
    patch,
    ...notification(notified),
  };
}

const WRITE_TABLE_OPERATIONS: ContractOperation[] = [
  { ...TABLE_OPERATION, when: 'read before patch' },
  {
    method: 'PATCH',
    path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}',
    operationId: 'updateTable',
  },
  ...resolveOperations('table'),
  ...NOTIFY_OPERATIONS,
];

function parsePrincipal(value: string): { type: 'user' | 'group'; id: string } {
  const [type, ...rest] = value.split(':');
  return { type: type as 'user' | 'group', id: rest.join(':') };
}

export const setTableOwner = defineTool({
  name: 'set_table_owner',
  title: 'Set the owner of a catalog table',
  description:
    'Name the owner of a catalog table: a user (`user:<id>`, the internal user id, as `owner` in get_project) or ' +
    'a group (`group:<id>`). The data itself is not touched. Refused without any write when it is already the owner.',
  readOnly: false,
  inputShape: {
    ...tableShape,
    owner: PRINCIPAL.describe('New owner: user:<id> or group:<id>.'),
  },
  operations: WRITE_TABLE_OPERATIONS,
  async run(context, args) {
    const owner = parsePrincipal(args.owner);
    return patchTable(
      context,
      args,
      'set_table_owner',
      (before) => {
        const current = before['owner'] as { type?: unknown; id?: unknown } | undefined;
        if (current?.type === owner.type && current.id === owner.id) {
          return { patch: [], unchanged: `already has owner ${args.owner}` };
        }
        return { patch: [{ op: setOp(current), path: '/owner', value: owner }] };
      },
      {
        icon: 'user',
        subject: (qualified) => `Table owner: ${qualified}`,
        body: (qualified) => `An MCP agent named ${args.owner} owner of table ${qualified}.`,
      },
      { owner: args.owner },
    );
  },
});

export const setTableTags = defineTool({
  name: 'set_table_tags',
  title: 'Set the tags of a catalog table',
  description:
    'Tag a catalog table: `add` and/or `remove` some tags, or replace the whole list with `tags` (an empty list ' +
    'clears them). Tags are lower case, [a-z0-9_.:-], 64 characters at most, 50 at most per table. Refused without ' +
    'any write when nothing changes.',
  readOnly: false,
  inputShape: {
    ...tableShape,
    tags: z.array(TAG).max(50).optional().describe('The complete new list (replaces the current one).'),
    add: z.array(TAG).min(1).max(50).optional().describe('Tags to add to the current ones.'),
    remove: z.array(TAG).min(1).max(50).optional().describe('Tags to remove from the current ones.'),
  },
  operations: WRITE_TABLE_OPERATIONS,
  async run(context, args) {
    if (args.tags === undefined && args.add === undefined && args.remove === undefined) {
      throw new TypeError('Give `tags` (the new list), or `add` and/or `remove`.');
    }
    if (args.tags !== undefined && (args.add !== undefined || args.remove !== undefined)) {
      throw new TypeError('`tags` replaces the list: do not combine it with `add` or `remove`.');
    }
    return patchTable(
      context,
      args,
      'set_table_tags',
      (before) => {
        const current = Array.isArray(before['tags']) ? (before['tags'] as unknown[]).map(String) : [];
        const removed = new Set(args.remove ?? []);
        const next = [
          ...new Set(args.tags ?? [...current.filter((tag) => !removed.has(tag)), ...(args.add ?? [])]),
        ];
        if (next.length > 50) throw new TypeError(`50 tags at most per table (${next.length} asked).`);
        if (next.length === current.length && next.every((tag, index) => tag === current[index])) {
          return { patch: [], unchanged: 'already carries exactly these tags' };
        }
        return { patch: [{ op: setOp(before['tags']), path: '/tags', value: next }] };
      },
      {
        icon: 'tag',
        subject: (qualified) => `Table tags: ${qualified}`,
        body: (qualified) => `An MCP agent updated the tags of table ${qualified}.`,
      },
    );
  },
});

export const certifyTable = defineTool({
  name: 'certify_table',
  title: 'Certify a catalog table',
  description:
    'Set the certification of a catalog table: `certified` (a trusted source), `deprecated` (do not build on it) ' +
    'or `none`, with an optional note. graal records who did it and when. Refused without any write when the ' +
    'status and note are already these.',
  readOnly: false,
  inputShape: {
    ...tableShape,
    status: z.enum(CERTIFICATIONS).describe('certified, deprecated or none.'),
    note: z.string().min(1).max(2000).optional().describe('Why (e.g. the source it replaces).'),
  },
  operations: WRITE_TABLE_OPERATIONS,
  async run(context, args) {
    return patchTable(
      context,
      args,
      'certify_table',
      (before) => {
        const current = before['certification'] as { status?: unknown; note?: unknown } | undefined;
        if ((current?.status ?? 'none') === args.status && (current?.note ?? undefined) === args.note) {
          return { patch: [], unchanged: `is already in status ${args.status}` };
        }
        return {
          patch: [
            {
              op: setOp(current),
              path: '/certification',
              value: { status: args.status, ...(args.note === undefined ? {} : { note: args.note }) },
            },
          ],
        };
      },
      {
        icon: 'badge',
        subject: (qualified) => `Table certification: ${qualified}`,
        body: (qualified) => `An MCP agent moved table ${qualified} to status "${args.status}".`,
      },
      { status: args.status },
    );
  },
});

export const setColumnClassification = defineTool({
  name: 'set_column_classification',
  title: 'Classify a catalog column',
  description:
    'Classify one column of a catalog table: public, internal, confidential, sensitive or pii (`none` removes the ' +
    'classification). The classification is what the engine policies will read to mask a column: set pii only ' +
    'for personal data. Refused without any write when it is already this one.',
  readOnly: false,
  inputShape: {
    ...tableShape,
    column: catalogKey('Column: technical_name, id or displayed name (from get_table).'),
    classification: z
      .enum([...CLASSIFICATIONS, 'none'])
      .describe('The classification, or none to remove it.'),
  },
  operations: [
    {
      method: 'GET',
      path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}/fields/{field_name}',
      operationId: 'findFieldById',
      when: 'read before patch',
    },
    {
      method: 'PATCH',
      path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}/fields/{field_name}',
      operationId: 'updateField',
    },
    ...resolveOperations('field'),
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const fieldPath = (keys: CatalogKeys) => `${tablePath(keys)}/fields/${enc(keys.field ?? '')}`;
    const found = await withCatalogKeys(context, { ...args, field: args.column }, (keys) =>
      context.api.call<Loose>({ method: 'GET', path: fieldPath(keys), accept: MEDIA.field }),
    );
    const before = (found.result.data ?? {}) as Loose;
    const current = str(before['classification']);
    const qualified = `${describeKeys(found.keys)}.${found.keys.field}`;
    if ((current ?? 'none') === args.classification) {
      throw new OutOfScopeError(
        `Column ${qualified} is already classified "${args.classification}".`,
        'No write issued: nothing to change.',
      );
    }
    const patch: Patch[] =
      args.classification === 'none'
        ? [{ op: 'remove', path: '/classification' }]
        : [{ op: setOp(current), path: '/classification', value: args.classification }];
    const { data } = await context.api.call<Loose>({
      method: 'PATCH',
      path: fieldPath(found.keys),
      contentType: JSON_PATCH,
      accept: MEDIA.field,
      body: patch,
    });
    const notified = await context.notify({
      icon: 'shield',
      subject: `Column classified: ${qualified}`,
      body: `An MCP agent classified column ${qualified} "${args.classification}".`,
      vars: {
        action: 'set_column_classification',
        layer: found.keys.layer,
        database: found.keys.database ?? '',
        table: found.keys.table ?? '',
        column: found.keys.field ?? '',
        classification: args.classification,
      },
      to: await recipientsFor(context.api, undefined),
    });
    return { ...located(found), field: pick(data, COLUMN_FIELDS), patch, ...notification(notified) };
  },
});

/**
 * The layer of a write, resolved before it: `iceberg` (the synchronized layer, which graal-api creates
 * at the first synchronization) passes as is; otherwise the list of layers gives its key.
 */
async function resolveLayerForWrite(
  context: ToolContext,
  wanted: string,
): Promise<{ keys: CatalogKeys; resolved_from?: CatalogKeys }> {
  if (wanted === 'iceberg') return { keys: { layer: wanted } };
  try {
    const resolved = await resolveCatalogKeys(context, { layer: wanted });
    return resolved.layer === wanted
      ? { keys: resolved }
      : { keys: resolved, resolved_from: { layer: wanted } };
  } catch (error) {
    // "Iceberg" before the first synchronization: the layer does not exist yet.
    if (error instanceof ApiError && error.status === 404 && wanted.toLowerCase() === 'iceberg') {
      return { keys: { layer: 'iceberg' }, resolved_from: { layer: wanted } };
    }
    throw error;
  }
}

export const synchronizeCatalog = defineTool({
  name: 'synchronize_catalog',
  title: 'Synchronize the catalog with the engine',
  description:
    'Reconcile a catalog layer with the Iceberg catalog of the engine now (only the `iceberg` layer is ' +
    'synchronized): new tables and columns are added, tables and columns that disappeared are marked dropped, ' +
    'never deleted (their owner, tags and certification are kept). Returns the status (completed, failed, or queued ' +
    'behind a running one) and the counts. Use it when a table written by SQL or Spark is not found by search_catalog.',
  readOnly: false,
  inputShape: {
    layer: catalogKey('Layer to synchronize (default iceberg).').optional(),
  },
  operations: [
    { method: 'POST', path: '/layers/{layer_name}/synchronization', operationId: 'synchronizeLayer' },
    ...resolveOperations('layer'),
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    // A WRITE is not replayed on 404: with `approval_id`, the first POST would consume the
    // human approval (review of 2026-10-19). So the layer is resolved BEFORE the single POST.
    // `iceberg` may not exist yet (graal-api creates it at the first synchronization).
    const found = await resolveLayerForWrite(context, args.layer ?? 'iceberg');
    const { data } = await context.api.call<Loose>({
      method: 'POST',
      path: `${layerPath(found.keys)}/synchronization`,
      accept: MEDIA.catalogsync,
    });
    const sync = pick(scrubCatalog(data), [
      'layer',
      'status',
      'trigger',
      'started',
      'finished',
      'tables_seen',
      'tables_created',
      'tables_updated',
      'tables_unchanged',
      'tables_dropped',
      'fields_dropped',
      'truncated',
      'error',
    ]);
    const counts = `${sync['tables_created'] ?? 0} created, ${sync['tables_updated'] ?? 0} updated, ${sync['tables_dropped'] ?? 0} gone`;
    const notified = await context.notify({
      icon: 'refresh',
      subject: `Catalog synchronized: ${found.keys.layer}`,
      body: `An MCP agent synchronized layer ${found.keys.layer} with the engine (${String(sync['status'] ?? '?')}: ${counts}).`,
      vars: { action: 'synchronize_catalog', layer: found.keys.layer, status: String(sync['status'] ?? '') },
      to: await recipientsFor(context.api, undefined),
    });
    return {
      layer: found.keys.layer,
      ...(found.resolved_from ? { resolved_from: found.resolved_from } : {}),
      synchronization: sync,
      ...notification(notified),
    };
  },
});

export const catalogReadTools = [
  searchCatalog,
  getTable,
  previewTable,
  getTableStatistics,
  getTableHistory,
  listGlossaryTerms,
  getGlossaryTerm,
];

export const catalogWriteTools = [
  setTableOwner,
  setTableTags,
  setColumnClassification,
  certifyTable,
  synchronizeCatalog,
];

/** The tools of this lot, for the coverage of `test/tools-catalog.test.ts`. */
export const CATALOG_TOOL_NAMES = [...catalogReadTools, ...catalogWriteTools].map((tool) => tool.name);
