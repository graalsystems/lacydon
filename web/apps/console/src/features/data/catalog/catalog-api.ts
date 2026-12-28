// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';
import { searchText } from '@/lib/valid-search';

/**
 * Catalog — tags `layer`, `database`, `table`, `field` and `glossary` of `merged.yaml`: layers
 * (`/layers`), databases, tables, fields, each with CRUD (`find*`, `create*`, `update*`, `delete*ById`),
 * plus the governance layer of 2026-10-19 (contract 929e8437): synchronization of a layer,
 * snapshots, statistics, preview and usages of a table, search facets (the glossary lives in
 * `glossary-api.ts`). The contract's "layer" is presented as a **catalog** by the console
 * (Unity Catalog, Trino: catalog > schema > table); the database keeps its name.
 *
 * Client: `@graal/api` (`apiFetch`, a mutator that sets `X-Tenant`, `Accept` and the write media
 * type). The types below carry the NAMES of the contract's schemas (`Table1`, `Field`,
 * `CatalogSynchronization`…) and only take a subset of them: `catalog-contract.test.ts` validates
 * a complete instance of each against `merged.yaml` (an invented property fails there). The generated
 * orval hooks (`packages/api/src/generated/`) are not imported: they are gitignored, and the CI
 * `graal-pnpm-web` runs `typecheck` without prior generation — day-1 decision, `src/api/contract.ts`.
 *
 * Each URL segment is resolved by the backend as `technical_name = :name OR id = :id`
 * (`R2Dbc*RepositoryAdapterImpl`): the console writes the technical name, readable in the URL.
 */

export type CatalogLevel = 'layer' | 'database' | 'table' | 'field';

/** Common base of the contract's `Layer`, `Database`, `Table1` and `Field`. */
export type ContractCatalogEntry = {
  id?: string;
  technical_name?: string;
  name?: string;
  description?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
};

/** `CatalogPrincipal`: a user or a group of the tenant. */
export type CatalogPrincipal = { type: 'user' | 'group'; id: string };
export const CERTIFICATIONS = ['certified', 'deprecated', 'none'] as const;
export type Certification = (typeof CERTIFICATIONS)[number];
/** `TableCertification`: `by` and `at` are set by the server. */
export type TableCertification = { status?: Certification; note?: string; by?: string; at?: string };
export type GlossaryTermRef = { id?: string; name?: string };
/** `TableEngine`: Trino catalog, Iceberg namespace (= Trino schema), table. */
export type TableEngine = { catalog?: string; namespace?: string; name?: string };
export const CLASSIFICATIONS = ['public', 'internal', 'confidential', 'sensitive', 'pii'] as const;
export type Classification = (typeof CLASSIFICATIONS)[number];
export type EntryStatus = 'active' | 'dropped';

/** The contract's `Table1` (the bare `Table`, `{name}`, is that of the SQL warehouse). */
export type ContractCatalogTable = ContractCatalogEntry & {
  uri?: string;
  type?: string;
  format?: string;
  public_uri?: string;
  /** Full name on the engine side, as typed in SQL (`iceberg.t_<tenant>.<table>`). */
  qualified_name?: string;
  engine?: TableEngine;
  status?: EntryStatus;
  dropped_at?: string;
  properties?: Record<string, string>;
  owner?: CatalogPrincipal;
  stewards?: CatalogPrincipal[];
  tags?: string[];
  glossary_terms?: GlossaryTermRef[];
  certification?: TableCertification;
};
/** The contract's `Field`. */
export type ContractCatalogField = ContractCatalogEntry & {
  type?: string;
  nullable?: boolean;
  classification?: Classification;
  tags?: string[];
  glossary_terms?: GlossaryTermRef[];
  status?: EntryStatus;
  dropped_at?: string;
  trino_type?: string;
  position?: number;
};

export type SyncStatus = 'never' | 'running' | 'queued' | 'completed' | 'failed' | 'disabled';
/** `CatalogSynchronization`: the last reconciliation of a layer with the engine's catalog. */
export type CatalogSynchronization = {
  layer?: string;
  status?: SyncStatus;
  trigger?: 'manual' | 'schedule' | 'run' | 'event';
  started?: string;
  finished?: string;
  tables_seen?: number;
  tables_created?: number;
  tables_updated?: number;
  tables_unchanged?: number;
  tables_dropped?: number;
  fields_dropped?: number;
  truncated?: boolean;
  error?: string;
};

export type TableSnapshotSummary = {
  added_records?: number;
  deleted_records?: number;
  total_records?: number;
  added_files?: number;
  deleted_files?: number;
  total_files?: number;
  added_size_bytes?: number;
  removed_size_bytes?: number;
  total_size_bytes?: number;
};
/** `TableSnapshot`: an Iceberg commit. `snapshot_id` is a 64-bit integer, as a string. */
export type TableSnapshot = {
  snapshot_id?: string;
  parent_id?: string;
  committed_at?: string;
  operation?: string;
  current?: boolean;
  schema_id?: number;
  summary?: TableSnapshotSummary;
};

export type TablePartitionField = { name?: string; source_column?: string; transform?: string };
export type TableSortField = {
  source_column?: string;
  transform?: string;
  direction?: 'asc' | 'desc';
  null_order?: 'nulls-first' | 'nulls-last';
};
export type ColumnStatistics = {
  name?: string;
  field_id?: number;
  value_count?: number;
  null_count?: number;
  nan_count?: number;
  distinct_count?: number;
  min?: string;
  max?: string;
  size_bytes?: number;
};
export type TableStatistics = {
  snapshot_id?: string;
  record_count?: number;
  file_count?: number;
  delete_file_count?: number;
  total_size_bytes?: number;
  partition_spec?: TablePartitionField[];
  sort_order?: TableSortField[];
  columns?: ColumnStatistics[];
  files_scanned?: number;
  complete?: boolean;
  computed_at?: string;
};

/** `TablePreview`: `DataWarehouseQueryColumn` columns and rows, under the caller's identity. */
export type TablePreview = {
  qualified_name?: string;
  limit?: number;
  columns?: { name?: string; type?: string }[];
  rows?: unknown[][];
  truncated?: boolean;
};

export type TableUsage = { queries_7d?: number; users_7d?: number; last_queried?: string };

/** Position in the tree: each level requires its parents. */
export type CatalogPath =
  | { level: 'layer'; layer: string }
  | { level: 'database'; layer: string; database: string }
  | { level: 'table'; layer: string; database: string; table: string }
  | { level: 'field'; layer: string; database: string; table: string; field: string };

/** The parent of a collection: `undefined` for layers (root). */
export type CatalogParent =
  | undefined
  | { level: 'layer'; layer: string }
  | { level: 'database'; layer: string; database: string }
  | { level: 'table'; layer: string; database: string; table: string };

/** Child level of a parent (`undefined` → layers). */
export const childLevel = (parent: CatalogParent): CatalogLevel =>
  parent === undefined
    ? 'layer'
    : parent.level === 'layer'
      ? 'database'
      : parent.level === 'database'
        ? 'table'
        : 'field';

const enc = encodeURIComponent;

/** REST path of the collection of a parent's children. */
export function collectionUrl(parent: CatalogParent): string {
  if (parent === undefined) return '/layers';
  if (parent.level === 'layer') return `/layers/${enc(parent.layer)}/databases`;
  if (parent.level === 'database')
    return `/layers/${enc(parent.layer)}/databases/${enc(parent.database)}/tables`;
  return `/layers/${enc(parent.layer)}/databases/${enc(parent.database)}/tables/${enc(parent.table)}/fields`;
}

/** REST path of an entry. */
export function entryUrl(path: CatalogPath): string {
  switch (path.level) {
    case 'layer':
      return `/layers/${enc(path.layer)}`;
    case 'database':
      return `${collectionUrl({ level: 'layer', layer: path.layer })}/${enc(path.database)}`;
    case 'table':
      return `${collectionUrl({ level: 'database', layer: path.layer, database: path.database })}/${enc(path.table)}`;
    case 'field':
      return `${collectionUrl({ level: 'table', layer: path.layer, database: path.database, table: path.table })}/${enc(path.field)}`;
  }
}

/** Parent of an entry (`undefined` for a layer). */
export function parentOf(path: CatalogPath): CatalogParent {
  switch (path.level) {
    case 'layer':
      return undefined;
    case 'database':
      return { level: 'layer', layer: path.layer };
    case 'table':
      return { level: 'database', layer: path.layer, database: path.database };
    case 'field':
      return { level: 'table', layer: path.layer, database: path.database, table: path.table };
  }
}

/** Media type resource (`application/vnd.graal.systems.v1.<resource>+json`). */
export const RESOURCE: Record<CatalogLevel, string> = {
  layer: 'layer',
  database: 'database',
  table: 'table',
  field: 'field',
};

/** Bare array at each level (`find*` → `collectList`). */
export const listCatalog = (parent: CatalogParent, signal?: AbortSignal) =>
  apiFetch<ContractCatalogEntry[]>({ url: collectionUrl(parent), method: 'GET', signal });

export const getCatalogEntry = (path: CatalogPath, signal?: AbortSignal) =>
  apiFetch<ContractCatalogEntry>({ url: entryUrl(path), method: 'GET', signal });

/** Creation: 201 and the created entry (the backend answers `created`, the contract declares 200). */
export const createCatalogEntry = (parent: CatalogParent, input: Record<string, unknown>) =>
  apiFetch<ContractCatalogEntry>({
    url: collectionUrl(parent),
    method: 'POST',
    data: input,
    resource: RESOURCE[childLevel(parent)],
  });

/** Editing as RFC 6902 JSON Patch — never a full PUT (rule 5 of `web/CLAUDE.md`). */
export const patchCatalogEntry = (path: CatalogPath, operations: JsonPatchOperation[]) =>
  apiFetch<ContractCatalogEntry>({ url: entryUrl(path), method: 'PATCH', data: operations });

/** Deletion: 202 without a body. On the backend side, nothing is checked in RBAC (review DM-05). */
export const deleteCatalogEntry = (path: CatalogPath) =>
  apiFetch<void>({ url: entryUrl(path), method: 'DELETE' });

// --- console URL segments ---------------------------------------------------

/**
 * Console segment for an entry: its technical name, readable — except `new`, which is the
 * segment of the creation forms (`…/new`) and would hide the entry; the id, which the
 * backend also resolves, then takes over.
 */
export function segmentOf(entry: ContractCatalogEntry): string | undefined {
  if (entry.technical_name && entry.technical_name !== 'new') return entry.technical_name;
  return entry.id ?? undefined;
}

/** Console URL of a catalog entry. */
export function consoleHref(tenant: string, path: CatalogPath): string {
  const segments = [path.layer];
  if (path.level !== 'layer') segments.push(path.database);
  if (path.level === 'table' || path.level === 'field') segments.push(path.table);
  if (path.level === 'field') segments.push(path.field);
  return `/${tenant}/catalog/${segments.map(enc).join('/')}`;
}

/** Console URL of the collection that contains a parent's children (or the root). */
export function parentHref(tenant: string, parent: CatalogParent): string {
  return parent === undefined ? `/${tenant}/catalog` : consoleHref(tenant, parent);
}

/** Path of a parent's child, from its segment. */
export function childPath(parent: CatalogParent, segment: string): CatalogPath {
  if (parent === undefined) return { level: 'layer', layer: segment };
  if (parent.level === 'layer') return { level: 'database', layer: parent.layer, database: segment };
  if (parent.level === 'database')
    return { level: 'table', layer: parent.layer, database: parent.database, table: segment };
  return {
    level: 'field',
    layer: parent.layer,
    database: parent.database,
    table: parent.table,
    field: segment,
  };
}

// --- queries -----------------------------------------------------------------

const keyOf = (parent: CatalogParent) =>
  parent === undefined
    ? []
    : [
        parent.layer,
        ...('database' in parent ? [parent.database] : []),
        ...('table' in parent ? [parent.table] : []),
      ];

export const catalogKeys = {
  all: (tenant: string) => [tenant, 'catalog'] as const,
  children: (tenant: string, parent: CatalogParent) =>
    [tenant, 'catalog', 'children', ...keyOf(parent)] as const,
  entry: (tenant: string, path: CatalogPath) =>
    [tenant, 'catalog', 'entry', path.level, ...keyOf(parentOf(path)), entrySegment(path)] as const,
};

/** Last segment of a path (the technical name or the id of the entry). */
export function entrySegment(path: CatalogPath): string {
  switch (path.level) {
    case 'layer':
      return path.layer;
    case 'database':
      return path.database;
    case 'table':
      return path.table;
    case 'field':
      return path.field;
  }
}

export const catalogChildrenQuery = (tenant: string, parent: CatalogParent) =>
  queryOptions({
    queryKey: catalogKeys.children(tenant, parent),
    queryFn: ({ signal }) => listCatalog(parent, signal),
  });

export const catalogEntryQuery = (tenant: string, path: CatalogPath) =>
  queryOptions({
    queryKey: catalogKeys.entry(tenant, path),
    queryFn: ({ signal }) => getCatalogEntry(path, signal),
  });

// --- governance of a table (2026-10-19) --------------------------------------

export type TablePath = Extract<CatalogPath, { level: 'table' }>;

/** `GET …/tables/{t}/snapshots?limit` — the Iceberg history, newest to oldest. */
export const SNAPSHOT_LIMIT = 50;
export const listTableSnapshots = (path: TablePath, signal?: AbortSignal) =>
  apiFetch<TableSnapshot[]>({
    url: `${entryUrl(path)}/snapshots`,
    method: 'GET',
    params: { limit: SNAPSHOT_LIMIT },
    signal,
  });

/** `GET …/tables/{t}/statistics` — Iceberg metadata of the current snapshot. */
export const getTableStatistics = (path: TablePath, signal?: AbortSignal) =>
  apiFetch<TableStatistics>({ url: `${entryUrl(path)}/statistics`, method: 'GET', signal });

/** Contract cap (`limit` 1 to 100): the preview requests the maximum. */
export const PREVIEW_LIMIT = 100;
/** `GET …/tables/{t}/preview?limit` — `SELECT * … LIMIT n` through the platform's Trino. */
export const previewTable = (path: TablePath, signal?: AbortSignal) =>
  apiFetch<TablePreview>({
    url: `${entryUrl(path)}/preview`,
    method: 'GET',
    params: { limit: PREVIEW_LIMIT },
    signal,
  });

/**
 * `GET …/tables/{t}/usage` — DECLARED in the contract, served as 501 `feature_disabled` (`catalog.usage`)
 * as long as no Trino event listener feeds it. Deliberate call to a switched-off feature (console rule
 * 3): the tab shows the real state, "coming soon", rather than an empty screen.
 */
export const getTableUsage = (path: TablePath, signal?: AbortSignal) =>
  apiFetch<TableUsage>({ url: `${entryUrl(path)}/usage`, method: 'GET', signal });

// --- maintenance of a lake table (ADR 0135) ------------------------------------

export const MAINTENANCE_OPERATIONS = ['optimize', 'expire_snapshots', 'remove_orphan_files'] as const;
export type MaintenanceOperation = (typeof MAINTENANCE_OPERATIONS)[number];
/** The engine and the API never keep less. */
export const MIN_RETENTION_DAYS = 7;

export type TableMaintenanceRequest = {
  operations: MaintenanceOperation[];
  retention_days?: number;
  merge_below_mb?: number;
};
export type TableMaintenanceMeasure = {
  data_files?: number;
  average_file_size_bytes?: number;
  total_size_bytes?: number;
  snapshots?: number;
};
export type TableMaintenance = {
  id?: string;
  operations?: string[];
  retention_days?: number;
  merge_below_mb?: number;
  state?: 'queued' | 'running' | 'succeeded' | 'failed' | 'cancelled';
  requested_by?: string;
  requested_at?: string;
  started_at?: string;
  finished_at?: string;
  duration_ms?: number;
  waiting_for_engine?: boolean;
  before?: TableMaintenanceMeasure;
  after?: TableMaintenanceMeasure;
  error?: string;
};

export const listTableMaintenances = (path: TablePath, signal?: AbortSignal) =>
  apiFetch<TableMaintenance[]>({ url: `${entryUrl(path)}/maintenance`, method: 'GET', signal });

export const requestTableMaintenance = (path: TablePath, data: TableMaintenanceRequest) =>
  apiFetch<TableMaintenance>({ url: `${entryUrl(path)}/maintenance`, method: 'POST', data });

export const cancelTableMaintenance = (path: TablePath, id: string) =>
  apiFetch<TableMaintenance>({ url: `${entryUrl(path)}/maintenance/${enc(id)}`, method: 'DELETE' });

// --- synchronization of a layer ------------------------------------------------

/** Only the `iceberg` layer is synchronized (mirror of the tenant's Iceberg namespace). */
export const SYNCHRONIZED_LAYER = 'iceberg';
export const isSynchronizedLayer = (layer: string) => layer === SYNCHRONIZED_LAYER;

const synchronizationUrl = (layer: string) => `/layers/${enc(layer)}/synchronization`;

export const getLayerSynchronization = (layer: string, signal?: AbortSignal) =>
  apiFetch<CatalogSynchronization>({ url: synchronizationUrl(layer), method: 'GET', signal });

/** `POST …/synchronization`, without a body: `completed`, `failed` or `queued` (another one is running). */
export const synchronizeLayer = (layer: string) =>
  apiFetch<CatalogSynchronization>({ url: synchronizationUrl(layer), method: 'POST' });

// --- search ---------------------------------------------------------------

/** The facets of `GET /tables` and `GET /tables/facets`, in screen order. */
export const CATALOG_FACETS = [
  'layer',
  'format',
  'tag',
  'owner',
  'certification',
  'quality',
  'classification',
] as const;
export type CatalogFacet = (typeof CATALOG_FACETS)[number];

/** Parameters of a search, as they live in the console URL. */
export type CatalogSearchParams = Partial<Record<CatalogFacet, string>> & {
  search?: string;
  column?: string;
  include_dropped?: boolean;
};

/** The contract's `TableSearchResult`. */
export type TableSearchResult = {
  layer_id?: string;
  layer?: string;
  database?: string;
  table?: string;
  description?: string;
  matched_fields?: string[];
  quality_status?: string;
  table_id?: string;
  database_id?: string;
  qualified_name?: string;
  format?: string;
  status?: EntryStatus;
  owner?: CatalogPrincipal;
  certification?: Certification;
  tags?: string[];
  classifications?: string[];
};
export type FacetCount = { value?: string; count?: number };
/** `TableSearchFacets`: the total and the counts per facet, without the search's limit. */
export type TableSearchFacets = {
  total?: number;
  facets?: Partial<Record<CatalogFacet, FacetCount[]>>;
};

export const SEARCH_LIMIT = 50;

/** Does a search have a criterion? Without one, the screen shows the catalogs, not results. */
export const hasSearchCriteria = (params: CatalogSearchParams) =>
  Boolean(params.search || params.column || CATALOG_FACETS.some((facet) => params[facet]));

/** The query parameters of a search: only those that are set. */
export function searchQueryParams(params: CatalogSearchParams): Record<string, string | boolean> {
  const query: Record<string, string | boolean> = {};
  if (params.search) query['search'] = params.search;
  if (params.column) query['column'] = params.column;
  for (const facet of CATALOG_FACETS) {
    const value = params[facet];
    if (value) query[facet] = value;
  }
  if (params.include_dropped) query['include_dropped'] = true;
  return query;
}

export const searchCatalogTables = (params: CatalogSearchParams, signal?: AbortSignal) =>
  apiFetch<TableSearchResult[]>({
    url: '/tables',
    method: 'GET',
    params: { ...searchQueryParams(params), limit: SEARCH_LIMIT },
    signal,
  });

export const findCatalogFacets = (params: CatalogSearchParams, signal?: AbortSignal) =>
  apiFetch<TableSearchFacets>({
    url: '/tables/facets',
    method: 'GET',
    params: searchQueryParams(params),
    signal,
  });

/** A contract principal ↔ its facet and form shape (`user:<id>`, `group:<id>`). */
export const principalKey = (principal: CatalogPrincipal | undefined) =>
  principal ? `${principal.type}:${principal.id}` : '';
export function parsePrincipal(value: unknown): CatalogPrincipal | undefined {
  if (typeof value !== 'string') return undefined;
  const match = /^(user|group):(.+)$/u.exec(value.trim());
  return match ? { type: match[1] as CatalogPrincipal['type'], id: match[2]! } : undefined;
}

// --- governance queries -------------------------------------------------------
// The default of `lib/query-client.ts` retries neither a 403, nor a 404, nor a 501: the tab displays them.

const tableKey = (tenant: string, path: TablePath, what: string) =>
  [...catalogKeys.entry(tenant, path), what] as const;

export const tableSnapshotsQuery = (tenant: string, path: TablePath) =>
  queryOptions({
    queryKey: tableKey(tenant, path, 'snapshots'),
    queryFn: ({ signal }) => listTableSnapshots(path, signal),
  });

export const tableStatisticsQuery = (tenant: string, path: TablePath) =>
  queryOptions({
    queryKey: tableKey(tenant, path, 'statistics'),
    queryFn: ({ signal }) => getTableStatistics(path, signal),
  });

export const tablePreviewQuery = (tenant: string, path: TablePath) =>
  queryOptions({
    queryKey: tableKey(tenant, path, 'preview'),
    queryFn: ({ signal }) => previewTable(path, signal),
    // A preview costs a Trino query: it is not read again on each return to the tab.
    staleTime: 60_000,
  });

export const tableUsageQuery = (tenant: string, path: TablePath) =>
  queryOptions({
    queryKey: tableKey(tenant, path, 'usage'),
    queryFn: ({ signal }) => getTableUsage(path, signal),
  });

export const tableMaintenancesQuery = (tenant: string, path: TablePath) =>
  queryOptions({
    queryKey: tableKey(tenant, path, 'maintenance'),
    queryFn: ({ signal }) => listTableMaintenances(path, signal),
    // One waiting or running is read again every 5 s.
    refetchInterval: (query) =>
      query.state.data?.some((m) => m.state === 'queued' || m.state === 'running') ? 5_000 : false,
  });

export const layerSynchronizationQuery = (tenant: string, layer: string) =>
  queryOptions({
    queryKey: [tenant, 'catalog', 'synchronization', layer] as const,
    queryFn: ({ signal }) => getLayerSynchronization(layer, signal),
    // A synchronization running or queued is read again every 3 s.
    refetchInterval: (query) =>
      query.state.data?.status === 'running' || query.state.data?.status === 'queued' ? 3_000 : false,
  });

export const catalogSearchKeys = {
  results: (tenant: string, params: CatalogSearchParams) =>
    [tenant, 'catalog', 'search', searchQueryParams(params)] as const,
  facets: (tenant: string, params: CatalogSearchParams) =>
    [tenant, 'catalog', 'facets', searchQueryParams(params)] as const,
};

export const catalogSearchQuery = (tenant: string, params: CatalogSearchParams) =>
  queryOptions({
    queryKey: catalogSearchKeys.results(tenant, params),
    queryFn: ({ signal }) => searchCatalogTables(params, signal),
    enabled: hasSearchCriteria(params),
    placeholderData: keepPreviousData,
  });

export const catalogFacetsQuery = (tenant: string, params: CatalogSearchParams) =>
  queryOptions({
    queryKey: catalogSearchKeys.facets(tenant, params),
    queryFn: ({ signal }) => findCatalogFacets(params, signal),
    enabled: hasSearchCriteria(params),
    placeholderData: keepPreviousData,
  });

/** Console address of a result: catalog > database > table, by their technical names. */
export function searchResultHref(tenant: string, row: TableSearchResult): string | undefined {
  if (!row.layer || !row.database || !row.table) return undefined;
  return consoleHref(tenant, { level: 'table', layer: row.layer, database: row.database, table: row.table });
}

/** `validateSearch` of `/$tenant/catalog/`: each criterion is optional, an empty string is removed. */
export function parseCatalogSearch(search: Record<string, unknown>): CatalogSearchParams {
  const out: CatalogSearchParams = {};
  const read = (key: string) => searchText(search[key]).trim();
  const text = read('search');
  if (text) out.search = text;
  const column = read('column');
  if (column) out.column = column;
  for (const facet of CATALOG_FACETS) {
    const value = read(facet);
    if (value) out[facet] = value;
  }
  if (search['include_dropped'] === true || search['include_dropped'] === 'true') out.include_dropped = true;
  return out;
}
