// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Data connections of a project (lot L07) — `connection` tag of `merged.yaml`:
 * `findConnections`, `createConnection`, `findConnectionById`, `updateConnection` (JSON Patch),
 * `deleteConnection`, `testConnection`, `inspectConnection`.
 *
 * Local typed calls, like the rest of the Data area (the orval client is neither versioned nor
 * exported by `@graal/api`). The backend router (`DataConnectionRestApiConfig`) has **no
 * predicate** on `Accept` or `Content-Type`, like the social part: writes are sent as
 * `application/json`, without `resource`.
 *
 * **No secret value**: `secret_id` NAMES a platform secret, which must carry the
 * labels `graal.systems/project=<project>` and `lowcode-host=<host:port>` (`DataConnectionManager#bound`).
 * Read = `/project/read` on the project; write, test, inspect = `/project/edit`.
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
  // ADR 0114: an EXTERNAL Kafka broker is only declared with SASL GSSAPI (Kerberos), `DataConnections#kafka`.
  'kafka',
] as const;
/** ADR 0140: a database whose kind an add-on module declares. The kind is in `ContractConnection.kind`. */
export const MODULE_TYPE = 'module';
export type ConnectionType = (typeof CONNECTION_TYPES)[number] | typeof MODULE_TYPE;

/** The value the creation form carries for a declared kind: `module:<kind id>`. */
export const moduleChoice = (kind: string) => `${MODULE_TYPE}:${kind}`;
export const isModuleType = (value: unknown): boolean =>
  typeof value === 'string' && (value === MODULE_TYPE || value.startsWith(`${MODULE_TYPE}:`));

/**
 * Types that graal creates ON ITS OWN for its managed resources (ADR 0108): a dedicated Trino or a Starburst, a
 * Kafka or Pulsar stream. Never offered at creation (the backend rejects them with 400), only displayed.
 */
export const MANAGED_CONNECTION_TYPES = ['trino', 'kafka', 'pulsar'] as const;
export type ManagedConnectionType = (typeof MANAGED_CONNECTION_TYPES)[number];
/**
 * ADR 0120: the MANAGED connection of a store (graph, vectors, search) carries its engine's name. Created by
 * graal only, never offered at creation; the contract's `DataConnection.type` enumeration does not list them yet.
 */
export const DATASTORE_CONNECTION_TYPES = ['neo4j', 'milvus', 'qdrant', 'opensearch', 'ecphoria'] as const;
export type DatastoreConnectionType = (typeof DATASTORE_CONNECTION_TYPES)[number];
export type AnyConnectionType = ConnectionType | ManagedConnectionType;

/** A type the console knows how to name: declarable, or created by graal. */
export const isKnownConnectionType = (value: unknown): value is AnyConnectionType =>
  typeof value === 'string' &&
  ((CONNECTION_TYPES as readonly string[]).includes(value) ||
    value === MODULE_TYPE ||
    (MANAGED_CONNECTION_TYPES as readonly string[]).includes(value));

/** The DBMSs: host, port, database, schema, user, encryption. */
export const DATABASE_TYPES = ['postgresql', 'mysql', 'mariadb', 'sqlserver', 'oracle'] as const;
/** The file systems: the explorer goes down into folders there. */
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
/** Major version of a Hive metastore; `4`: Spark runs load the image's Hive 3.1 client. */
export const HIVE_VERSIONS = ['1', '2', '3', '4'] as const;
export type HiveVersion = (typeof HIVE_VERSIONS)[number];
export type AuthType = (typeof AUTH_TYPES)[number];

export const isConnectionType = (value: unknown): value is ConnectionType =>
  typeof value === 'string' && (CONNECTION_TYPES as readonly string[]).includes(value);
export const isDatabaseType = (value: unknown): boolean =>
  typeof value === 'string' && ((DATABASE_TYPES as readonly string[]).includes(value) || isModuleType(value));
export const isFileType = (value: unknown): boolean =>
  typeof value === 'string' && (FILE_TYPES as readonly string[]).includes(value);

/** The contract's `DataConnection`. */
export type ContractConnection = {
  id?: string;
  name?: string;
  description?: string;
  type?: string;
  /** ADR 0140: with `type: module`, the identifier of the declared kind. */
  kind?: string;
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
  /** Deprecated (ADR 0114, K2): the identity of the managed KDC, old mode. */
  kerberos_managed?: boolean;
  /** ADR 0114, K2: the project's Kerberos identity under which the connection authenticates. */
  kerberos_identity_id?: string;
  datanodes?: string[];
  catalog_sync?: boolean;
  hive_version?: HiveVersion;
  /**
   * ADR 0108: the MANAGED warehouse the connection points to. graal-api then reaches it through the warehouse's
   * policy, in TLS pinned on its certificate, whatever `ssl_mode` is.
   */
  data_warehouse_id?: string;
  /** ADR 0120: the MANAGED store (neo4j, milvus, qdrant, opensearch, ecphoria) the connection points to. */
  data_store_id?: string;
  /** ADR 0108: the MANAGED stream (kafka, pulsar) the connection points to. */
  stream_id?: string;
  /** ADR 0108: true for the connection graal created for its resource; it goes away with it. */
  managed?: boolean;
  owner?: string;
  created?: string;
  updated?: string;
};

/** Body of a creation: the contract's fields, never a secret value. */
export type ConnectionInput = Omit<
  ContractConnection,
  'id' | 'project_id' | 'owner' | 'created' | 'updated' | 'managed' | 'stream_id'
> & {
  name: string;
  type: ConnectionType;
};

/** `ConnectionTestResult`: a failure is a RESULT (`ok: false`), not an HTTP error. */
export type ConnectionTestResult = {
  ok?: boolean;
  latency_ms?: number;
  message?: string;
  server?: string;
  /** SFTP: the observed fingerprint, returned WITHOUT authentication when none is pinned. */
  host_key?: string;
};

export type InspectedObject = {
  name?: string;
  kind?: 'table' | 'view' | 'file' | 'directory' | 'database';
  size?: number;
};
export type InspectedColumn = { name?: string; type?: string; nullable?: boolean };

/** `ConnectionInspection`: without an object, the list; with one, its columns and first rows. */
export type ConnectionInspection = {
  object?: string;
  format?: string;
  objects?: InspectedObject[];
  columns?: InspectedColumn[];
  rows?: unknown[][];
  truncated?: boolean;
  elapsed_ms?: number;
};

/** Default port of the type (`DataConnection#effectivePort`); 0 for S3 and HTTP. */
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
 * Canonical destination `host:port` in lowercase (`DataConnection#destination`): the
 * `lowcode-host` label the secret must carry. `undefined` for S3 (the bucket carries its own) and
 * for a still incomplete connection.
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

/** Labels a connection secret must carry (`LowCodeCredentials`). */
export const PROJECT_LABEL = 'graal.systems/project';
export const HOST_LABEL = 'lowcode-host';
/** ADR 0112: the host of `base_url`, in addition to `lowcode-host` (host of `token_url`). */
export const API_HOST_LABEL = 'lowcode-api-host';
/** A bucket secret is never used for a connection (`DataConnectionManager#bound`). */
export const BUCKET_SECRET_LABEL = 'bucket';
/** A Kerberos keytab is only used for a kerberized connection, and such a connection accepts only it (ADR 0105). */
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

/** Editing as RFC 6902 JSON Patch (rule 5 of `web/CLAUDE.md`). */
export const patchConnection = (projectId: string, id: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractConnection>({ url: connectionUrl(projectId, id), method: 'PATCH', data: operations });

/** 202 without a body. */
export const deleteConnection = (projectId: string, id: string) =>
  apiFetch<void>({ url: connectionUrl(projectId, id), method: 'DELETE' });

/** `POST …/test` — without a body. `data: {}` sets a JSON `Content-Type`, which the backend ignores. */
export const testConnection = (projectId: string, id: string) =>
  apiFetch<ConnectionTestResult>({ url: `${connectionUrl(projectId, id)}/test`, method: 'POST', data: {} });

/** Rows per preview page: the server's `limit` (≤ 100); the next page passes `offset` (additive, ≤ 1,000). */
export const INSPECT_LIMIT = 50;

/** `POST …/inspect` — read-only; `limit` from 1 to 100 (backend default: 20). */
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

/** Pin the observed SFTP fingerprint: `add /host_key` (an `add` replaces an existing value). */
export const pinHostKey = (projectId: string, id: string, hostKey: string) =>
  patchConnection(projectId, id, [{ op: 'add', path: '/host_key', value: hostKey }]);

/** `GET /connections/kinds` (ADR 0140): the database kinds of the installed add-on modules. */
export type ConnectionKind = {
  id: string;
  label: string;
  database?: 'none' | 'optional' | 'required';
  default_port?: number;
  default_ssl_mode?: SslMode;
  ssl_modes?: { mode: SslMode; default_port: number }[];
  uses?: ('test' | 'browse' | 'warehouse' | 'jobs')[];
  driver_present?: boolean;
  /** Only when the driver is missing. */
  driver_instructions?: string;
  verified?: boolean;
};

/** The default port of a declared kind for the chosen `ssl_mode` (`''` or `default`: the kind's own). */
export function kindPort(kind: ConnectionKind | undefined, sslMode: unknown): number | undefined {
  return kind?.ssl_modes?.find((entry) => entry.mode === sslMode)?.default_port ?? kind?.default_port;
}

export const listConnectionKinds = (signal?: AbortSignal) =>
  apiFetch<ConnectionKind[]>({ url: '/connections/kinds', method: 'GET', signal });

// --- queries -----------------------------------------------------------------

export const connectionKindsQuery = (tenant: string) =>
  queryOptions({
    queryKey: [tenant, 'connection-kinds'] as const,
    queryFn: async ({ signal }) => {
      const kinds = await listConnectionKinds(signal);
      return Array.isArray(kinds) ? kinds : [];
    },
    staleTime: 5 * 60_000,
  });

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

/** An inspection is a READ-ONLY POST: cached like a query, per object. */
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
