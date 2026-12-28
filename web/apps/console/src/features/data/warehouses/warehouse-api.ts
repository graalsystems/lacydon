// SPDX-License-Identifier: Apache-2.0
import {
  apiFetch,
  apiRequest,
  fetchAllPages,
  toPage,
  type JsonPatchOperation,
  type NormalizedPage,
  type SpringPage,
} from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';
import type { ManagedEngine } from './managed-warehouse';

/**
 * SQL warehouses — `datawarehouse` tag of `merged.yaml`: `findDataWarehouses`,
 * `findDataWarehouseById`, `findTables`, `findChanges`, `getLogsForDatawarehouse`, and since
 * 2026-10-23 `createDataWarehouse`, `updateDataWarehouse`, `deleteDataWarehouseById`.
 *
 * TODO generated client: none of these operations is in the console client
 * (`src/api/contract.ts`), and `web/packages/api` is regenerated from `backend/protocol` by C7.
 * These local typed calls disappear in favor of the orval client once it is there.
 *
 * The SQL QUERY (`POST /datawarehouses/{id}/queries`, ADR 0020 §5) lives in `sql-query.ts`.
 */

/**
 * `DataWarehouseOptions` discriminated by `type`: `TrinoOptions` (+ `ManagedOptions`) for a schema of the
 * platform's Trino, `ExternalOptions` (`PostgreSQLOptions`, `MySQLOptions`…) for an existing
 * database.
 */
export type ContractWarehouseOptions = {
  type?: string;
  /** ADR 0140: with `type: module`, the identifier of the declared kind. */
  kind?: string;
  instance_type?: string;
  number_workers?: number;
  env?: Record<string, string>;
  conf?: Record<string, unknown>;
  host?: string;
  port?: number;
  database?: string;
  schema?: string;
  ssl_mode?: 'disable' | 'require' | 'verify';
  /** `SnowflakeOptions` (ADR 0094): account, compute warehouse, role, authentication mode. */
  account?: string;
  warehouse?: string;
  role?: string;
  authentication?: SnowflakeAuthentication;
  /** MANAGED database (ADR 0100): volume (`10Gi` by default) and storage class (Ceph RBD, mandatory). */
  storage_size?: string;
  storage_class?: string;
};

export const SNOWFLAKE_AUTHENTICATIONS = ['password', 'key_pair'] as const;
export type SnowflakeAuthentication = (typeof SNOWFLAKE_AUTHENTICATIONS)[number];

export type ContractDataWarehouse = {
  id?: string;
  name?: string;
  /** `managed` or `external` (`DataWarehouseManager`); the engine is `options.type`. */
  type?: string;
  description?: string;
  version?: string;
  options?: ContractWarehouseOptions;
  owner?: string;
  // `username` / `password` exist in the contract: the console does not read them and never displays them.
  identity_id?: string;
  infrastructure_id?: string;
  public_url?: string;
  status?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  /** ADR 0108: the connection graal created for this MANAGED warehouse in its project (read-only). */
  connection_id?: string;
};

/** The contract's `Table` on the warehouse side: the name alone. */
export type ContractWarehouseTable = { name?: string };

export type ContractChange = {
  id?: string;
  author?: string;
  filename?: string;
  executed?: string;
  type?: string;
  order?: number;
  hash?: string;
  description?: string;
  comments?: string;
  tag?: string;
};

export type ContractWarehouseLogEntry = { at?: string; message?: string; source?: string; level?: string };

const warehouseUrl = (warehouseId: string) => `/datawarehouses/${encodeURIComponent(warehouseId)}`;

/** `GET /datawarehouses?page&size` — `DataWarehousePage`: server pagination in the contract. */
export const listDataWarehouses = (params: { page: number; size: number }, signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractDataWarehouse>>({ url: '/datawarehouses', method: 'GET', params, signal }).then(
    (payload): NormalizedPage<ContractDataWarehouse> => toPage(payload),
  );

export const getDataWarehouse = (warehouseId: string, signal?: AbortSignal) =>
  apiFetch<ContractDataWarehouse>({ url: warehouseUrl(warehouseId), method: 'GET', signal });

/**
 * `GET /datawarehouses/{id}/tables` — bare array of `{name}`. The contract declares `page`/`size`,
 * the backend ignores them (`DataWarehouseHandler#findTables`, pageable commented out): no server
 * pagination here. The JDBC read is blocking on the backend side (review DM-10).
 */
export const listWarehouseTables = (warehouseId: string, signal?: AbortSignal) =>
  apiFetch<ContractWarehouseTable[]>({ url: `${warehouseUrl(warehouseId)}/tables`, method: 'GET', signal });

/** `GET /datawarehouses/{id}/changes?page&size` — `ChangePage`, migration history. */
export const listWarehouseChanges = (
  warehouseId: string,
  params: { page: number; size: number },
  signal?: AbortSignal,
) =>
  apiFetch<SpringPage<ContractChange>>({
    url: `${warehouseUrl(warehouseId)}/changes`,
    method: 'GET',
    params,
    signal,
  }).then((payload): NormalizedPage<ContractChange> => toPage(payload));

/** `GET /datawarehouses/{id}/logs` — the cursor travels in the `X-Cursor` header, as for a run. */
export async function getWarehouseLogs(
  warehouseId: string,
  cursor: string | undefined,
  signal?: AbortSignal,
): Promise<{ entries: ContractWarehouseLogEntry[]; cursor: string | undefined }> {
  const { data, response } = await apiRequest<ContractWarehouseLogEntry[]>({
    url: `${warehouseUrl(warehouseId)}/logs`,
    method: 'GET',
    ...(cursor ? { params: { cursor } } : {}),
    signal,
  });
  return { entries: data ?? [], cursor: response.headers.get('X-Cursor') ?? undefined };
}

/**
 * EXTERNAL databases offered (ADR 0094: DB2 and Snowflake included). IBM's DB2 driver is not in
 * the image: without the jar provided by the operator, its creation answers 501 `datawarehouse.driver.db2`.
 */
export const EXTERNAL_ENGINES = [
  'postgresql',
  'mysql',
  'mariadb',
  'oracle',
  'sqlserver',
  'db2',
  'snowflake',
] as const;
export type ExternalEngine = (typeof EXTERNAL_ENGINES)[number];

/**
 * Body of `POST /datawarehouses`. `managed` + `trino`: a DEDICATED Trino on a tenant infrastructure
 * (`DataWarehouseManager#createDataWarehouse`; ADR 0104: without infrastructure, 501
 * `datawarehouse.trino-platform`). `external`: the password is sent ONCE, the backend puts it in the tenant's
 * vault and only keeps the secret id.
 */
export type WarehouseInput =
  | {
      /**
       * DEDICATED Trino (ADR 0100 lot 2, ADR 0104): deployed on a tenant infrastructure. Without
       * `infrastructure_id`, the server answers 501 `datawarehouse.trino-platform` (no more platform Trino).
       */
      name: string;
      description?: string;
      labels?: Record<string, string>;
      type: 'managed';
      infrastructure_id: string;
      options: { type: 'trino'; instance_type: string };
    }
  | {
      /**
       * MANAGED database (ADR 0100): graal-api deploys it into the infrastructure's namespace (trusted, private
       * to the tenant), draws the passwords and sets `host` / `port` / `username` itself.
       */
      name: string;
      description?: string;
      labels?: Record<string, string>;
      type: 'managed';
      infrastructure_id: string;
      options: {
        type: ManagedEngine;
        database: string;
        instance_type: string;
        storage_size: string;
        storage_class: string;
      };
    }
  | {
      name: string;
      description?: string;
      labels?: Record<string, string>;
      type: 'external';
      username: string;
      password: string;
      options: {
        type: ExternalEngine;
        /** Absent for Snowflake: the server derives it from `account`. */
        host?: string;
        port: number;
        database: string;
        schema?: string;
        ssl_mode?: 'disable' | 'require' | 'verify';
        account?: string;
        warehouse?: string;
        role?: string;
        authentication?: SnowflakeAuthentication;
      };
    }
  | {
      /** ADR 0140: a database whose kind an add-on module declares. */
      name: string;
      description?: string;
      labels?: Record<string, string>;
      type: 'external';
      username: string;
      password: string;
      options: {
        type: 'module';
        kind: string;
        host: string;
        port?: number;
        database?: string;
        schema?: string;
        ssl_mode?: 'disable' | 'require' | 'verify';
      };
    };

/** `resource: 'datawarehouse'`: `Content-Type: application/vnd.graal.systems.v1.datawarehouse+json` required. */
export const createDataWarehouse = (input: WarehouseInput) =>
  apiFetch<ContractDataWarehouse>({
    url: '/datawarehouses',
    method: 'POST',
    data: input,
    resource: 'datawarehouse',
  });

/** `PATCH /datawarehouses/{id}` — JSON Patch; the engine does not change (400 `DATAWAREHOUSE_INVALID`). */
export const patchDataWarehouse = (warehouseId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractDataWarehouse>({ url: warehouseUrl(warehouseId), method: 'PATCH', data: operations });

/**
 * `DELETE /datawarehouses/{id}[?purge=true]` — 202; the Trino schema and its tables are kept. Managed
 * database: without `purge`, the volume stays (`Retain`); `purge=true` deletes it, with no way back.
 */
export const deleteDataWarehouse = (warehouseId: string, options: { purge?: boolean } = {}) =>
  apiFetch<void>({
    url: warehouseUrl(warehouseId),
    method: 'DELETE',
    ...(options.purge ? { params: { purge: true } } : {}),
  });

/**
 * `POST /datawarehouses/{id}/start` and `/stop` (ADR 0100) — 202, the database or the dedicated engine goes
 * up or down; a database keeps its volume. Permission `/datawarehouse/edit`. 400 `DATAWAREHOUSE_INVALID`
 * outside those two, 501 `feature_disabled` if the installation does not deploy them.
 */
export const startDataWarehouse = (warehouseId: string) =>
  apiFetch<void>({ url: `${warehouseUrl(warehouseId)}/start`, method: 'POST' });

export const stopDataWarehouse = (warehouseId: string) =>
  apiFetch<void>({ url: `${warehouseUrl(warehouseId)}/stop`, method: 'POST' });

/**
 * `POST /datawarehouses/{id}/rotate` (ADR 0113), "Restart" on screen — 202, a running dedicated Trino gets
 * new internal passwords and restarts. Permission `/datawarehouse/edit`. 400 if it does not run, 409
 * `DATAWAREHOUSE_ROTATION_IN_PROGRESS`, 501 `feature_disabled`.
 */
export const restartDataWarehouse = (warehouseId: string) =>
  apiFetch<void>({ url: `${warehouseUrl(warehouseId)}/rotate`, method: 'POST' });

// --- queries -----------------------------------------------------------------

export const warehouseKeys = {
  all: (tenant: string) => [tenant, 'datawarehouses'] as const,
  list: (tenant: string, page: number) => [tenant, 'datawarehouses', page] as const,
  every: (tenant: string) => [tenant, 'datawarehouses', 'every'] as const,
  warehouse: (tenant: string, warehouseId: string) => [tenant, 'datawarehouse', warehouseId] as const,
  tables: (tenant: string, warehouseId: string) => [tenant, 'datawarehouse', warehouseId, 'tables'] as const,
  changes: (tenant: string, warehouseId: string, page: number) =>
    [tenant, 'datawarehouse', warehouseId, 'changes', page] as const,
  logs: (tenant: string, warehouseId: string) => [tenant, 'datawarehouse', warehouseId, 'logs'] as const,
};

export const WAREHOUSES_PAGE_SIZE = 20;

export const warehousesQuery = (tenant: string, page: number) =>
  queryOptions({
    queryKey: warehouseKeys.list(tenant, page),
    queryFn: ({ signal }) => listDataWarehouses({ page, size: WAREHOUSES_PAGE_SIZE }, signal),
    placeholderData: keepPreviousData,
  });

/** All the pages, to look for one warehouse: the list is newest first, and the organization's engine is among the oldest. */
export const everyWarehouseQuery = (tenant: string) =>
  queryOptions({
    queryKey: warehouseKeys.every(tenant),
    queryFn: ({ signal }) =>
      fetchAllPages((page) =>
        apiFetch<SpringPage<ContractDataWarehouse>>({
          url: '/datawarehouses',
          method: 'GET',
          params: { page, size: 100 },
          signal,
        }),
      ),
  });

export const warehouseQuery = (tenant: string, warehouseId: string) =>
  queryOptions({
    queryKey: warehouseKeys.warehouse(tenant, warehouseId),
    queryFn: ({ signal }) => getDataWarehouse(warehouseId, signal),
  });

export const warehouseTablesQuery = (tenant: string, warehouseId: string) =>
  queryOptions({
    queryKey: warehouseKeys.tables(tenant, warehouseId),
    queryFn: ({ signal }) => listWarehouseTables(warehouseId, signal),
  });

export const warehouseChangesQuery = (tenant: string, warehouseId: string, page: number) =>
  queryOptions({
    queryKey: warehouseKeys.changes(tenant, warehouseId, page),
    queryFn: ({ signal }) => listWarehouseChanges(warehouseId, { page, size: WAREHOUSES_PAGE_SIZE }, signal),
    placeholderData: keepPreviousData,
  });

export const warehouseLogsQuery = (tenant: string, warehouseId: string) =>
  queryOptions({
    queryKey: warehouseKeys.logs(tenant, warehouseId),
    queryFn: ({ signal }) => getWarehouseLogs(warehouseId, undefined, signal),
  });
