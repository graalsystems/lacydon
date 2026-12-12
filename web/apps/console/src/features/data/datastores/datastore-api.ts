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

/**
 * Magasins GÉRÉS non SQL (ADR 0120) — tag `datastore` de `merged.yaml` : `findDataStores`, `createDataStore`,
 * `findDataStoreById`, `updateDataStore` (JSON Patch), `deleteDataStore` (`?purge=true`), `startDataStore`,
 * `stopDataStore`, `getDataStoreLogs`, `inspectDataStore` ; et la politique des moteurs (décision D4) :
 * `findDataStoreEngines`, `setDataStoreEngineDefaultPolicy`, `setDataStoreEngineTenantPolicy`,
 * `deleteDataStoreEngineTenantPolicy`.
 *
 * Appels typés locaux, comme le reste de la console (`src/api/contract.ts`, en-tête) : le client orval de
 * `@graal/api` est gitignoré et régénéré à la demande, la console ne l'importe pas. Les formes ci-dessous
 * recopient les schémas `DataStore`, `DataStoreEngine`, `DataStoreInspection` du contrat.
 *
 * Médias : ces opérations déclarent `application/json` (pas de `vnd`) — aucun `resource:` sur les écritures,
 * le mutator pose `application/json` (et `application/json-patch+json` pour le PATCH).
 */

export const DATASTORE_ENGINES = ['neo4j', 'milvus', 'qdrant', 'opensearch', 'ecphoria'] as const;
export type DataStoreEngineId = (typeof DATASTORE_ENGINES)[number];
export const isDataStoreEngine = (value: unknown): value is DataStoreEngineId =>
  typeof value === 'string' && (DATASTORE_ENGINES as readonly string[]).includes(value);

export const DATASTORE_FAMILIES = ['graph', 'vector', 'search'] as const;
export type DataStoreFamily = (typeof DATASTORE_FAMILIES)[number];

export const DATASTORE_STATUSES = [
  'running',
  'starting',
  'degraded',
  'stopped',
  'failed',
  'unknown',
] as const;
export type DataStoreStatus = (typeof DATASTORE_STATUSES)[number];

export const NEO4J_EDITIONS = ['community', 'enterprise'] as const;
export type Neo4jEdition = (typeof NEO4J_EDITIONS)[number];

export type ContractDataStoreEndpoint = {
  name?: string;
  protocol?: string;
  host?: string;
  port?: number;
  url?: string;
};

export const ECPHORIA_EMBEDDING_PROVIDERS = ['none', 'ollama', 'openai_compatible', 'local'] as const;
export type EcphoriaEmbeddingProvider = (typeof ECPHORIA_EMBEDDING_PROVIDERS)[number];
export const ECPHORIA_LEXICAL_PROFILES = ['default', 'multilingual'] as const;
export type EcphoriaLexicalProfile = (typeof ECPHORIA_LEXICAL_PROFILES)[number];
export const ECPHORIA_KEY_ROLES = ['reader', 'writer', 'service', 'admin'] as const;
export type EcphoriaKeyRole = (typeof ECPHORIA_KEY_ROLES)[number];

/** `EcphoriaEmbedding` : le fournisseur de vecteurs (jamais de secret). */
export type EcphoriaEmbedding = {
  provider?: EcphoriaEmbeddingProvider;
  model?: string;
  dimension?: number;
  url?: string;
};
/** `EcphoriaClientKey` : une clé acceptée par le magasin, déclarée par son empreinte SHA-256 seulement. */
export type EcphoriaClientKey = { name: string; role: EcphoriaKeyRole; sha256: string };
/** `EcphoriaExternalClient` : des pods d'un autre espace de noms admis sur le port client. */
export type EcphoriaExternalClient = { namespace: string; pod_labels: Record<string, string> };

/**
 * `DataStoreOptions`, discriminé par `engine` : Qdrant `replication_factor` (serveur), Neo4j `edition`, Ecphoria
 * `embedding`, `lexical_profile`, `client_keys`, `external_clients` (les deux derniers seuls sont modifiables).
 */
export type ContractDataStoreOptions = {
  engine: string;
  replication_factor?: number;
  edition?: Neo4jEdition;
  embedding?: EcphoriaEmbedding;
  lexical_profile?: EcphoriaLexicalProfile;
  client_keys?: EcphoriaClientKey[];
  external_clients?: EcphoriaExternalClient[];
};

export type ContractDataStore = {
  id?: string;
  name?: string;
  description?: string;
  project_id?: string;
  infrastructure_id?: string;
  engine?: string;
  family?: string;
  instance_type?: string;
  storage_size?: string;
  storage_class?: string;
  replication?: { replicas?: number; copies?: number };
  options?: ContractDataStoreOptions;
  owner?: string;
  labels?: Record<string, string>;
  version?: string;
  status?: string;
  endpoints?: ContractDataStoreEndpoint[];
  tls_certificate?: string;
  connection_id?: string;
  created?: string;
  updated?: string;
};

export type ContractDataStoreCapability = {
  max_replicas?: number;
  forbidden_replicas?: number[];
  copies?: boolean;
  max_copies?: number;
  editions?: string[];
  scale_down?: boolean;
};

/** `DataStoreEngine` : politique effective (locataire, sinon défaut), capacité, disponibilité. */
export type ContractDataStoreEngine = {
  engine?: string;
  enabled?: boolean;
  min_replicas?: number;
  max_replicas?: number;
  default_replicas?: number;
  max_copies?: number;
  editions?: string[];
  licence_reference?: string;
  licence_attested_by?: string;
  licence_attested_at?: string;
  family?: string;
  scope?: 'default' | 'tenant';
  tenant_id?: string;
  capability?: ContractDataStoreCapability;
  available?: boolean;
  unavailable_reason?: string;
  updated?: string;
};

/** Corps d'un `PUT` de politique : ce que l'administrateur écrit (le reste est posé par le serveur). */
export type DataStoreEnginePolicyInput = {
  enabled: boolean;
  min_replicas: number;
  max_replicas: number;
  default_replicas: number;
  max_copies: number;
  editions?: string[];
  licence_reference?: string;
};

export type ContractInspectedObject = { name?: string; kind?: string; properties?: Record<string, unknown> };
export type ContractDataStoreInspection = {
  engine?: string;
  objects?: ContractInspectedObject[];
  truncated?: boolean;
  elapsed_ms?: number;
};

export type ContractDataStoreLogEntry = { at?: string; message?: string; source?: string; level?: string };

/** Corps de `POST /datastores` : ce que le client écrit (`family`, `status`, `endpoints`… sont du serveur). */
export type DataStoreInput = {
  name: string;
  description?: string;
  project_id?: string;
  infrastructure_id: string;
  engine: DataStoreEngineId;
  instance_type: string;
  storage_size?: string;
  storage_class: string;
  replication: { replicas: number; copies: number };
  options: {
    engine: DataStoreEngineId;
    edition?: Neo4jEdition;
    embedding?: EcphoriaEmbedding;
    lexical_profile?: EcphoriaLexicalProfile;
    client_keys?: EcphoriaClientKey[];
    external_clients?: EcphoriaExternalClient[];
  };
  labels?: Record<string, string>;
};

const datastoreUrl = (datastoreId: string) => `/datastores/${encodeURIComponent(datastoreId)}`;

/** `GET /datastores?page&size` — `DataStorePage`. */
export const listDataStores = (params: { page: number; size: number }, signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractDataStore>>({ url: '/datastores', method: 'GET', params, signal }).then(
    (payload): NormalizedPage<ContractDataStore> => toPage(payload),
  );

export const getDataStore = (datastoreId: string, signal?: AbortSignal) =>
  apiFetch<ContractDataStore>({ url: datastoreUrl(datastoreId), method: 'GET', signal });

/** `POST /datastores` — 201 ; 400 `DATASTORE_INVALID` nomme le champ ; 501 pour un moteur coupé. */
export const createDataStore = (input: DataStoreInput) =>
  apiFetch<ContractDataStore>({ url: '/datastores', method: 'POST', data: input });

/** `PATCH /datastores/{id}` — JSON Patch ; `replication.replicas` vaut mise à l'échelle (descente : 501). */
export const patchDataStore = (datastoreId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractDataStore>({ url: datastoreUrl(datastoreId), method: 'PATCH', data: operations });

/** `DELETE /datastores/{id}[?purge=true]` — 202 ; sans `purge`, les volumes restent. */
export const deleteDataStore = (datastoreId: string, options: { purge?: boolean } = {}) =>
  apiFetch<void>({
    url: datastoreUrl(datastoreId),
    method: 'DELETE',
    ...(options.purge ? { params: { purge: true } } : {}),
  });

/** `POST /datastores/{id}/start|stop` — 202 ; droit `/datastore/edit`. */
export const startDataStore = (datastoreId: string) =>
  apiFetch<void>({ url: `${datastoreUrl(datastoreId)}/start`, method: 'POST' });
export const stopDataStore = (datastoreId: string) =>
  apiFetch<void>({ url: `${datastoreUrl(datastoreId)}/stop`, method: 'POST' });

/** `GET /datastores/{id}/logs` — tableau de `LogEntry`, curseur en en-tête `X-Cursor`. */
export async function getDataStoreLogs(
  datastoreId: string,
  signal?: AbortSignal,
): Promise<{ entries: ContractDataStoreLogEntry[]; cursor: string | undefined }> {
  const { data, response } = await apiRequest<ContractDataStoreLogEntry[]>({
    url: `${datastoreUrl(datastoreId)}/logs`,
    method: 'GET',
    signal,
  });
  return { entries: data ?? [], cursor: response.headers.get('X-Cursor') ?? undefined };
}

/** `GET /datastores/{id}/inspect` — collections, index ou labels, lus avec le compte en lecture seule. */
export const inspectDataStore = (datastoreId: string, signal?: AbortSignal) =>
  apiFetch<ContractDataStoreInspection>({
    url: `${datastoreUrl(datastoreId)}/inspect`,
    method: 'GET',
    signal,
  });

/** `GET /datastore-engines` — la politique EFFECTIVE pour le locataire de l'appel, lisible par tout membre. */
export const listDataStoreEngines = (signal?: AbortSignal) =>
  apiFetch<ContractDataStoreEngine[]>({ url: '/datastore-engines', method: 'GET', signal });

/** `PUT /datastore-engines/{engine}` — la politique PAR DÉFAUT ; administrateur de la plateforme seulement. */
export const setDefaultEnginePolicy = (engine: DataStoreEngineId, policy: DataStoreEnginePolicyInput) =>
  apiFetch<ContractDataStoreEngine>({
    url: `/datastore-engines/${encodeURIComponent(engine)}`,
    method: 'PUT',
    data: policy,
  });

/** `PUT /tenants/{tenantId}/datastore-engines/{engine}` — la surcharge d'UN locataire (et l'attestation BYOL). */
export const setTenantEnginePolicy = (
  tenantId: string,
  engine: DataStoreEngineId,
  policy: DataStoreEnginePolicyInput,
) =>
  apiFetch<ContractDataStoreEngine>({
    url: `/tenants/${encodeURIComponent(tenantId)}/datastore-engines/${encodeURIComponent(engine)}`,
    method: 'PUT',
    data: policy,
  });

/** `DELETE /tenants/{tenantId}/datastore-engines/{engine}` — 204 : le locataire revient au défaut. */
export const deleteTenantEnginePolicy = (tenantId: string, engine: DataStoreEngineId) =>
  apiFetch<void>({
    url: `/tenants/${encodeURIComponent(tenantId)}/datastore-engines/${encodeURIComponent(engine)}`,
    method: 'DELETE',
  });

// --- requêtes ----------------------------------------------------------------

export const datastoreKeys = {
  all: (tenant: string) => [tenant, 'datastores'] as const,
  list: (tenant: string, page: number) => [tenant, 'datastores', page] as const,
  datastore: (tenant: string, datastoreId: string) => [tenant, 'datastore', datastoreId] as const,
  logs: (tenant: string, datastoreId: string) => [tenant, 'datastore', datastoreId, 'logs'] as const,
  inspect: (tenant: string, datastoreId: string) => [tenant, 'datastore', datastoreId, 'inspect'] as const,
  engines: (tenant: string) => [tenant, 'datastore-engines'] as const,
};

export const DATASTORES_PAGE_SIZE = 20;

export const datastoresQuery = (tenant: string, page: number) =>
  queryOptions({
    queryKey: datastoreKeys.list(tenant, page),
    queryFn: ({ signal }) => listDataStores({ page, size: DATASTORES_PAGE_SIZE }, signal),
    placeholderData: keepPreviousData,
  });

export const datastoreQuery = (tenant: string, datastoreId: string) =>
  queryOptions({
    queryKey: datastoreKeys.datastore(tenant, datastoreId),
    queryFn: ({ signal }) => getDataStore(datastoreId, signal),
  });

export const datastoreLogsQuery = (tenant: string, datastoreId: string) =>
  queryOptions({
    queryKey: datastoreKeys.logs(tenant, datastoreId),
    queryFn: ({ signal }) => getDataStoreLogs(datastoreId, signal),
  });

export const datastoreInspectQuery = (tenant: string, datastoreId: string) =>
  queryOptions({
    queryKey: datastoreKeys.inspect(tenant, datastoreId),
    queryFn: ({ signal }) => inspectDataStore(datastoreId, signal),
  });

export const datastoreEnginesQuery = (tenant: string) =>
  queryOptions({
    queryKey: datastoreKeys.engines(tenant),
    queryFn: ({ signal }) => listDataStoreEngines(signal),
  });
