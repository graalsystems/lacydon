// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Connexions de données d'un projet (lot L07) — tag `connection` de `merged.yaml` :
 * `findConnections`, `createConnection`, `findConnectionById`, `updateConnection` (JSON Patch),
 * `deleteConnection`, `testConnection`, `inspectConnection`.
 *
 * Appels typés locaux, comme le reste de l'aire Données (le client orval n'est ni versionné ni
 * exporté par `@graal/api`). Le routeur du backend (`DataConnectionRestApiConfig`) n'a **aucun
 * prédicat** d'`Accept` ni de `Content-Type`, comme le volet social : les écritures partent en
 * `application/json`, sans `resource`.
 *
 * **Aucune valeur secrète** : `secret_id` NOMME un secret de la plateforme, qui doit porter les
 * labels `graal.systems/project=<projet>` et `lowcode-host=<hôte:port>` (`DataConnectionManager#bound`).
 * Lire = `/project/read` sur le projet ; écrire, tester, inspecter = `/project/edit`.
 */
export const CONNECTION_TYPES = [
  'postgresql',
  'mysql',
  'mariadb',
  'sqlserver',
  'oracle',
  's3',
  'sftp',
  'http',
  'hdfs',
  'hive-metastore',
  // ADR 0114 : un broker Kafka EXTERNE ne se déclare qu'en SASL GSSAPI (Kerberos), `DataConnections#kafka`.
  'kafka',
] as const;
export type ConnectionType = (typeof CONNECTION_TYPES)[number];

/**
 * Types que graal crée SEUL pour ses ressources gérées (ADR 0108) : un Trino dédié ou un Starburst, un flux Kafka ou
 * Pulsar. Jamais proposés à la création (le backend les refuse en 400), seulement affichés.
 */
export const MANAGED_CONNECTION_TYPES = ['trino', 'kafka', 'pulsar'] as const;
export type ManagedConnectionType = (typeof MANAGED_CONNECTION_TYPES)[number];
/**
 * ADR 0120 : la connexion GÉRÉE d'un magasin (graphe, vecteurs, recherche) porte le nom de son moteur. Créée par
 * graal seul, jamais proposée à la création ; l'énumération `DataConnection.type` du contrat ne les liste pas encore.
 */
export const DATASTORE_CONNECTION_TYPES = ['neo4j', 'milvus', 'qdrant', 'opensearch', 'ecphoria'] as const;
export type DatastoreConnectionType = (typeof DATASTORE_CONNECTION_TYPES)[number];
export type AnyConnectionType = ConnectionType | ManagedConnectionType;

/** Un type que la console sait nommer : déclarable, ou créé par graal. */
export const isKnownConnectionType = (value: unknown): value is AnyConnectionType =>
  typeof value === 'string' &&
  ((CONNECTION_TYPES as readonly string[]).includes(value) ||
    (MANAGED_CONNECTION_TYPES as readonly string[]).includes(value));

/** Les SGBD : hôte, port, base, schéma, utilisateur, chiffrement. */
export const DATABASE_TYPES = ['postgresql', 'mysql', 'mariadb', 'sqlserver', 'oracle'] as const;
/** Les systèmes de fichiers : l'explorateur y descend dans des dossiers. */
export const FILE_TYPES = ['s3', 'sftp', 'hdfs'] as const;

export const SSL_MODES = ['disable', 'require', 'verify'] as const;
export type SslMode = (typeof SSL_MODES)[number];
export const AUTH_TYPES = [
  'none',
  'bearer',
  'basic',
  'header',
  'oauth2-client-credentials',
  'oauth2-jwt-bearer',
] as const;
export const OAUTH_AUTH_TYPES = ['oauth2-client-credentials', 'oauth2-jwt-bearer'] as const;
/** Version majeure d'un métastore Hive ; `4` : les runs Spark chargent le client Hive 3.1 de l'image. */
export const HIVE_VERSIONS = ['1', '2', '3', '4'] as const;
export type HiveVersion = (typeof HIVE_VERSIONS)[number];
export type AuthType = (typeof AUTH_TYPES)[number];

export const isConnectionType = (value: unknown): value is ConnectionType =>
  typeof value === 'string' && (CONNECTION_TYPES as readonly string[]).includes(value);
export const isDatabaseType = (value: unknown): boolean =>
  typeof value === 'string' && (DATABASE_TYPES as readonly string[]).includes(value);
export const isFileType = (value: unknown): boolean =>
  typeof value === 'string' && (FILE_TYPES as readonly string[]).includes(value);

/** `DataConnection` du contrat. */
export type ContractConnection = {
  id?: string;
  name?: string;
  description?: string;
  type?: string;
  project_id?: string;
  host?: string;
  port?: number;
  database?: string;
  schema?: string;
  username?: string;
  secret_id?: string;
  bucket_id?: string;
  base_url?: string;
  path?: string;
  host_key?: string;
  ssl_mode?: SslMode;
  auth_type?: AuthType;
  auth_header?: string;
  token_url?: string;
  client_id?: string;
  scope?: string;
  token_subject?: string;
  rpc_port?: number;
  kerberos_principal?: string;
  kerberos_kdcs?: string[];
  kerberos_service_principal?: string;
  /** Déprécié (ADR 0114, K2) : l'identité du KDC géré, ancien mode. */
  kerberos_managed?: boolean;
  /** ADR 0114, K2 : l'identité Kerberos du projet sous laquelle la connexion s'authentifie. */
  kerberos_identity_id?: string;
  datanodes?: string[];
  catalog_sync?: boolean;
  hive_version?: HiveVersion;
  /**
   * ADR 0108 : l'entrepôt GÉRÉ que la connexion désigne. graal-api le joint alors par la politique de l'entrepôt, en
   * TLS épinglé sur son certificat, quel que soit `ssl_mode`.
   */
  data_warehouse_id?: string;
  /** ADR 0120 : le magasin GÉRÉ (neo4j, milvus, qdrant, opensearch, ecphoria) que la connexion désigne. */
  data_store_id?: string;
  /** ADR 0108 : le flux GÉRÉ (kafka, pulsar) que la connexion désigne. */
  stream_id?: string;
  /** ADR 0108 : vrai pour la connexion que graal a créée pour sa ressource ; elle part avec elle. */
  managed?: boolean;
  owner?: string;
  created?: string;
  updated?: string;
};

/** Corps d'une création : les champs du contrat, jamais une valeur secrète. */
export type ConnectionInput = Omit<
  ContractConnection,
  'id' | 'project_id' | 'owner' | 'created' | 'updated' | 'managed' | 'stream_id'
> & {
  name: string;
  type: ConnectionType;
};

/** `ConnectionTestResult` : un échec est un RÉSULTAT (`ok: false`), pas une erreur HTTP. */
export type ConnectionTestResult = {
  ok?: boolean;
  latency_ms?: number;
  message?: string;
  server?: string;
  /** SFTP : l'empreinte observée, rendue SANS authentification quand aucune n'est épinglée. */
  host_key?: string;
};

export type InspectedObject = {
  name?: string;
  kind?: 'table' | 'view' | 'file' | 'directory' | 'database';
  size?: number;
};
export type InspectedColumn = { name?: string; type?: string; nullable?: boolean };

/** `ConnectionInspection` : sans objet, la liste ; avec, ses colonnes et ses premières lignes. */
export type ConnectionInspection = {
  object?: string;
  format?: string;
  objects?: InspectedObject[];
  columns?: InspectedColumn[];
  rows?: unknown[][];
  truncated?: boolean;
  elapsed_ms?: number;
};

/** Port par défaut du type (`DataConnection#effectivePort`) ; 0 pour S3 et HTTP. */
export function defaultPort(type: string | undefined): number {
  switch (type) {
    case 'postgresql':
      return 5432;
    case 'mysql':
    case 'mariadb':
      return 3306;
    case 'sqlserver':
      return 1433;
    case 'oracle':
      return 1521;
    case 'sftp':
      return 22;
    case 'hdfs':
      return 9870;
    case 'hive-metastore':
      return 9083;
    case 'kafka':
      return 9092;
    default:
      return 0;
  }
}

/**
 * Destination canonique `hôte:port` en minuscules (`DataConnection#destination`) : le label
 * `lowcode-host` que le secret doit porter. `undefined` pour S3 (le bucket porte la sienne) et
 * pour une connexion encore incomplète.
 */
export function connectionDestination(connection: {
  type?: string | undefined;
  host?: string | undefined;
  port?: number | undefined;
  base_url?: string | undefined;
}): string | undefined {
  if (connection.type === 'http') {
    if (!connection.base_url) return undefined;
    try {
      const url = new URL(connection.base_url);
      if (!url.hostname) return undefined;
      const port = url.port ? Number(url.port) : url.protocol === 'http:' ? 80 : 443;
      return `${url.hostname.toLowerCase()}:${port}`;
    } catch {
      return undefined;
    }
  }
  if (connection.type === 's3' || !connection.host?.trim()) return undefined;
  const port = connection.port ?? defaultPort(connection.type);
  return `${connection.host.trim().toLowerCase()}:${port}`;
}

/** Labels qu'un secret de connexion doit porter (`LowCodeCredentials`). */
export const PROJECT_LABEL = 'graal.systems/project';
export const HOST_LABEL = 'lowcode-host';
/** ADR 0112 : l'hôte de `base_url`, en plus de `lowcode-host` (hôte de `token_url`). */
export const API_HOST_LABEL = 'lowcode-api-host';
/** Un secret de bucket ne sert jamais à une connexion (`DataConnectionManager#bound`). */
export const BUCKET_SECRET_LABEL = 'bucket';
/** Une keytab Kerberos ne sert qu'à une connexion kerbérisée, et une telle connexion n'accepte qu'elle (ADR 0105). */
export const KEYTAB_LABEL = 'graal.systems/kerberos-keytab';

const enc = encodeURIComponent;
const connectionsUrl = (projectId: string) => `/projects/${enc(projectId)}/connections`;
const connectionUrl = (projectId: string, id: string) => `${connectionsUrl(projectId)}/${enc(id)}`;

/** `GET /projects/{id}/connections` — tableau nu. */
export const listConnections = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ContractConnection[]>({ url: connectionsUrl(projectId), method: 'GET', signal });

export const getConnection = (projectId: string, id: string, signal?: AbortSignal) =>
  apiFetch<ContractConnection>({ url: connectionUrl(projectId, id), method: 'GET', signal });

export const createConnection = (projectId: string, input: ConnectionInput) =>
  apiFetch<ContractConnection>({ url: connectionsUrl(projectId), method: 'POST', data: input });

/** Édition en JSON Patch RFC 6902 (règle 5 de `web/CLAUDE.md`). */
export const patchConnection = (projectId: string, id: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractConnection>({ url: connectionUrl(projectId, id), method: 'PATCH', data: operations });

/** 202 sans corps. */
export const deleteConnection = (projectId: string, id: string) =>
  apiFetch<void>({ url: connectionUrl(projectId, id), method: 'DELETE' });

/** `POST …/test` — sans corps. `data: {}` pose un `Content-Type` JSON, que le backend ignore. */
export const testConnection = (projectId: string, id: string) =>
  apiFetch<ConnectionTestResult>({ url: `${connectionUrl(projectId, id)}/test`, method: 'POST', data: {} });

/** Lignes par page de l'aperçu : `limit` du serveur (≤ 100) ; la page suivante passe `offset` (additif, ≤ 1 000). */
export const INSPECT_LIMIT = 50;

/** `POST …/inspect` — lecture seule ; `limit` de 1 à 100 (défaut du backend : 20). */
export const inspectConnection = (
  projectId: string,
  id: string,
  input: { object?: string; limit?: number; offset?: number },
  signal?: AbortSignal,
) =>
  apiFetch<ConnectionInspection>({
    url: `${connectionUrl(projectId, id)}/inspect`,
    method: 'POST',
    data: input,
    signal,
  });

/** Épingler l'empreinte SFTP observée : `add /host_key` (un `add` remplace une valeur existante). */
export const pinHostKey = (projectId: string, id: string, hostKey: string) =>
  patchConnection(projectId, id, [{ op: 'add', path: '/host_key', value: hostKey }]);

// --- requêtes ----------------------------------------------------------------

export const connectionKeys = {
  all: (tenant: string, projectId: string) => [tenant, 'project', projectId, 'connections'] as const,
  connection: (tenant: string, projectId: string, id: string) =>
    [tenant, 'project', projectId, 'connection', id] as const,
  inspection: (tenant: string, projectId: string, id: string, object: string, page = 0) =>
    [tenant, 'project', projectId, 'connection', id, 'inspect', object, page] as const,
};

export const connectionsQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: connectionKeys.all(tenant, projectId),
    queryFn: ({ signal }) => listConnections(projectId, signal),
  });

export const connectionQuery = (tenant: string, projectId: string, id: string) =>
  queryOptions({
    queryKey: connectionKeys.connection(tenant, projectId, id),
    queryFn: ({ signal }) => getConnection(projectId, id, signal),
  });

/** Une inspection est un POST en LECTURE : mise en cache comme une requête, par objet. */
export const inspectionQuery = (tenant: string, projectId: string, id: string, object: string, page = 0) =>
  queryOptions({
    queryKey: connectionKeys.inspection(tenant, projectId, id, object, page),
    queryFn: ({ signal }) =>
      inspectConnection(
        projectId,
        id,
        {
          ...(object ? { object } : {}),
          limit: INSPECT_LIMIT,
          ...(page > 0 ? { offset: page * INSPECT_LIMIT } : {}),
        },
        signal,
      ),
    staleTime: 30_000,
  });
