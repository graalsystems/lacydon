// SPDX-License-Identifier: Apache-2.0
import {
  apiFetch,
  apiRequest,
  toPage,
  type JsonPatchOperation,
  type NormalizedPage,
  type SpringPage,
} from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';
import type { ManagedEngine } from './managed-warehouse';

/**
 * Entrepôts SQL — tag `datawarehouse` de `merged.yaml` : `findDataWarehouses`,
 * `findDataWarehouseById`, `findTables`, `findChanges`, `getLogsForDatawarehouse`, et depuis le
 * 2026-10-23 `createDataWarehouse`, `updateDataWarehouse`, `deleteDataWarehouseById`.
 *
 * TODO client généré : aucune de ces opérations n'est dans le client de la console
 * (`src/api/contract.ts`), et `web/packages/api` est régénéré depuis `backend/protocol` par C7.
 * Ces appels typés locaux disparaissent au profit du client orval quand il sera là.
 *
 * La REQUÊTE SQL (`POST /datawarehouses/{id}/queries`, ADR 0020 §5) vit dans `sql-query.ts`.
 */

/**
 * `DataWarehouseOptions` discriminé par `type` : `TrinoOptions` (+ `ManagedOptions`) pour un schéma du
 * Trino de la plateforme, `ExternalOptions` (`PostgreSQLOptions`, `MySQLOptions`…) pour une base
 * existante.
 */
export type ContractWarehouseOptions = {
  type?: string;
  instance_type?: string;
  number_workers?: number;
  env?: Record<string, string>;
  conf?: Record<string, unknown>;
  host?: string;
  port?: number;
  database?: string;
  schema?: string;
  ssl_mode?: 'disable' | 'require' | 'verify';
  /** `SnowflakeOptions` (ADR 0094) : compte, entrepôt de calcul, rôle, mode d'authentification. */
  account?: string;
  warehouse?: string;
  role?: string;
  authentication?: SnowflakeAuthentication;
  /** Base GÉRÉE (ADR 0100) : volume (`10Gi` par défaut) et classe de stockage (Ceph RBD, obligatoire). */
  storage_size?: string;
  storage_class?: string;
};

export const SNOWFLAKE_AUTHENTICATIONS = ['password', 'key_pair'] as const;
export type SnowflakeAuthentication = (typeof SNOWFLAKE_AUTHENTICATIONS)[number];

export type ContractDataWarehouse = {
  id?: string;
  name?: string;
  /** `managed` ou `external` (`DataWarehouseManager`) ; le moteur est `options.type`. */
  type?: string;
  description?: string;
  version?: string;
  options?: ContractWarehouseOptions;
  owner?: string;
  // `username` / `password` existent au contrat : la console ne les lit pas et ne les affiche jamais.
  identity_id?: string;
  infrastructure_id?: string;
  public_url?: string;
  status?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  /** ADR 0108 : la connexion que graal a créée pour cet entrepôt GÉRÉ dans son projet (lecture seule). */
  connection_id?: string;
};

/** `Table` du contrat côté entrepôt : le nom seul. */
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

/** `GET /datawarehouses?page&size` — `DataWarehousePage` : pagination serveur au contrat. */
export const listDataWarehouses = (params: { page: number; size: number }, signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractDataWarehouse>>({ url: '/datawarehouses', method: 'GET', params, signal }).then(
    (payload): NormalizedPage<ContractDataWarehouse> => toPage(payload),
  );

export const getDataWarehouse = (warehouseId: string, signal?: AbortSignal) =>
  apiFetch<ContractDataWarehouse>({ url: warehouseUrl(warehouseId), method: 'GET', signal });

/**
 * `GET /datawarehouses/{id}/tables` — tableau nu de `{name}`. Le contrat déclare `page`/`size`,
 * le backend les ignore (`DataWarehouseHandler#findTables`, pageable commenté) : pas de pagination
 * serveur ici. La lecture JDBC est bloquante côté backend (revue DM-10).
 */
export const listWarehouseTables = (warehouseId: string, signal?: AbortSignal) =>
  apiFetch<ContractWarehouseTable[]>({ url: `${warehouseUrl(warehouseId)}/tables`, method: 'GET', signal });

/** `GET /datawarehouses/{id}/changes?page&size` — `ChangePage`, historique des migrations. */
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

/** `GET /datawarehouses/{id}/logs` — le curseur voyage en en-tête `X-Cursor`, comme pour un run. */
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
 * Bases EXTERNES proposées (ADR 0094 : DB2 et Snowflake compris). Le pilote DB2 d'IBM n'est pas dans
 * l'image : sans le jar fourni par l'exploitant, sa création répond 501 `datawarehouse.driver.db2`.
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
 * Corps de `POST /datawarehouses`. `managed` + `trino` : un Trino DÉDIÉ sur une infrastructure du locataire
 * (`DataWarehouseManager#createDataWarehouse` ; ADR 0104 : sans infrastructure, 501
 * `datawarehouse.trino-platform`). `external` : le mot de passe part UNE fois, le backend le range dans le coffre du locataire et
 * ne garde que l'identifiant du secret.
 */
export type WarehouseInput =
  | {
      /**
       * Trino DÉDIÉ (ADR 0100 lot 2, ADR 0104) : déployé sur une infrastructure du locataire. Sans
       * `infrastructure_id`, le serveur répond 501 `datawarehouse.trino-platform` (plus de Trino de la plateforme).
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
       * Base GÉRÉE (ADR 0100) : graal-api la déploie dans le namespace de l'infrastructure (fiable, privée
       * au locataire), tire les mots de passe et pose `host` / `port` / `username` lui-même.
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
        /** Absent pour Snowflake : le serveur le déduit de `account`. */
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
    };

/** `resource: 'datawarehouse'` : `Content-Type: application/vnd.graal.systems.v1.datawarehouse+json` exigé. */
export const createDataWarehouse = (input: WarehouseInput) =>
  apiFetch<ContractDataWarehouse>({
    url: '/datawarehouses',
    method: 'POST',
    data: input,
    resource: 'datawarehouse',
  });

/** `PATCH /datawarehouses/{id}` — JSON Patch ; le moteur ne change pas (400 `DATAWAREHOUSE_INVALID`). */
export const patchDataWarehouse = (warehouseId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractDataWarehouse>({ url: warehouseUrl(warehouseId), method: 'PATCH', data: operations });

/**
 * `DELETE /datawarehouses/{id}[?purge=true]` — 202 ; le schéma Trino et ses tables sont conservés. Base
 * gérée : sans `purge`, le volume reste (`Retain`) ; `purge=true` le supprime, sans retour possible.
 */
export const deleteDataWarehouse = (warehouseId: string, options: { purge?: boolean } = {}) =>
  apiFetch<void>({
    url: warehouseUrl(warehouseId),
    method: 'DELETE',
    ...(options.purge ? { params: { purge: true } } : {}),
  });

/**
 * `POST /datawarehouses/{id}/start` et `/stop` (ADR 0100) — 202, la base passe à une réplique ou à zéro ;
 * le volume reste. Droit `/datawarehouse/edit`. 400 `DATAWAREHOUSE_INVALID` hors base gérée, 501
 * `feature_disabled` si l'installation ne déploie pas de bases gérées.
 */
export const startDataWarehouse = (warehouseId: string) =>
  apiFetch<void>({ url: `${warehouseUrl(warehouseId)}/start`, method: 'POST' });

export const stopDataWarehouse = (warehouseId: string) =>
  apiFetch<void>({ url: `${warehouseUrl(warehouseId)}/stop`, method: 'POST' });

// --- requêtes ----------------------------------------------------------------

export const warehouseKeys = {
  all: (tenant: string) => [tenant, 'datawarehouses'] as const,
  list: (tenant: string, page: number) => [tenant, 'datawarehouses', page] as const,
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
