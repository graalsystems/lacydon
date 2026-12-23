// SPDX-License-Identifier: Apache-2.0
import {
  DATABASE_TYPES,
  type ConnectionType,
  type ContractConnection,
  type DatastoreConnectionType,
} from '@/features/data/connections/connection-api';
import type { NodeParams, NodeTypeId } from './node-types';

/**
 * "Connection" of the properties panel (lot L07): a project connection PREFILLS the fields
 * of a connector box — host, port, database, user, `${secret:<id>}` reference… The DAG does not
 * reference the connection: it copies its fields, and stays executable as is by the engine
 * (which does not know connections). Changing the connection later therefore does not change the graph.
 *
 * Exception (ADR 0120): a managed store box REFERENCES the connection (its id, `options.connection`) — the
 * low-code engine never receives its host or secret, graal-api hands them over at run time.
 *
 * No secret value passes: `DataConnection` only carries `secret_id`, the NAME of a platform
 * secret, which graal-api hands to the run after checking its labels (project, `host:port`).
 */
export const CONNECTION_TARGETS: Partial<
  Record<NodeTypeId, readonly (ConnectionType | DatastoreConnectionType)[]>
> = {
  readSql: DATABASE_TYPES,
  writeTable: DATABASE_TYPES,
  readCdc: ['postgresql'],
  readSftp: ['sftp'],
  writeSftp: ['sftp'],
  readHdfs: ['hdfs'],
  writeHdfs: ['hdfs'],
  readHttp: ['http'],
  // ADR 0120: the MANAGED connection of a store carries its engine's name; the DAG only keeps its id.
  readNeo4j: ['neo4j'],
  writeNeo4j: ['neo4j'],
  readQdrant: ['qdrant'],
  writeQdrant: ['qdrant'],
  readMilvus: ['milvus'],
  writeMilvus: ['milvus'],
  readOpenSearch: ['opensearch'],
  writeOpenSearch: ['opensearch'],
};

/**
 * The type of a connection as the panel selector labels it (`editor.connection.types.*`). Each type that
 * `CONNECTION_TARGETS` accepts has its label — a managed store (ADR 0120) reads "Qdrant", not "REST API"; an
 * unknown type falls back to `http`.
 */
const CONNECTION_TYPE_LABELS = [
  'postgresql',
  'mysql',
  'mariadb',
  'sqlserver',
  'oracle',
  'sftp',
  'hdfs',
  'http',
  'neo4j',
  'qdrant',
  'milvus',
  'opensearch',
  'ecphoria',
] as const;
export type ConnectionTypeLabel = (typeof CONNECTION_TYPE_LABELS)[number];

export const connectionTypeLabel = (type: string | undefined): ConnectionTypeLabel =>
  (CONNECTION_TYPE_LABELS as readonly string[]).includes(type ?? '') ? (type as ConnectionTypeLabel) : 'http';

export const acceptsConnection = (nodeType: NodeTypeId, connection: ContractConnection): boolean =>
  (CONNECTION_TARGETS[nodeType] ?? []).some((type) => type === connection.type);

/**
 * Managed store boxes (ADR 0120): the DAG REFERENCES the connection by its id (`options.connection`), it does not
 * copy its values — the selector help says so differently from the other boxes.
 */
export const REFERENCED_CONNECTION_NODES: readonly NodeTypeId[] = [
  'readNeo4j',
  'writeNeo4j',
  'readQdrant',
  'writeQdrant',
  'readMilvus',
  'writeMilvus',
  'readOpenSearch',
  'writeOpenSearch',
];

export const referencesConnection = (nodeType: NodeTypeId): boolean =>
  REFERENCED_CONNECTION_NODES.includes(nodeType);

/** `${secret:<id>}`, or empty when the connection has no secret. */
export const secretReference = (secretId: string | undefined): string =>
  secretId ? `\${secret:${secretId}}` : '';

const text = (value: string | number | undefined): string => (value === undefined ? '' : String(value));

/** `/api/v1/measurements?limit=20` → path and query (`a=b&c=d`), as `toDag` reads them back. */
function splitPath(path: string | undefined): { path: string; query: string } {
  const value = path ?? '';
  const at = value.indexOf('?');
  return at < 0 ? { path: value, query: '' } : { path: value.slice(0, at), query: value.slice(at + 1) };
}

/**
 * The node's parameters, completed by those of the connection. Only the fields the connection
 * knows are written; the others (table, format, structure…) stay those of the node. A file's path
 * is only taken from the connection if the node does not have one yet.
 */
export function prefillFromConnection(
  nodeType: NodeTypeId,
  connection: ContractConnection,
  params: NodeParams,
): NodeParams {
  const secret = secretReference(connection.secret_id);
  switch (nodeType) {
    case 'readSql':
    case 'writeTable':
      return {
        ...params,
        dbms: connection.type ?? params.dbms ?? 'postgresql',
        host: text(connection.host),
        port: text(connection.port),
        database: text(connection.database),
        schema: text(connection.schema),
        user: text(connection.username),
        password: secret,
        sslMode: connection.ssl_mode ?? 'default',
      };
    case 'readCdc':
      return {
        ...params,
        host: text(connection.host),
        port: text(connection.port),
        database: text(connection.database),
        user: text(connection.username),
        password: secret,
      };
    case 'readSftp':
    case 'writeSftp':
      return {
        ...params,
        host: text(connection.host),
        port: text(connection.port ?? 22),
        user: text(connection.username),
        // The contract does not say whether the secret is a password or a key: password by default,
        // to be moved to "Private key" if needed (exactly one of the two).
        password: secret,
        privateKey: '',
        hostKey: text(connection.host_key),
        path: params.path?.trim() ? params.path : text(connection.path),
      };
    case 'readHdfs':
    case 'writeHdfs':
      return {
        ...params,
        namenode: text(connection.host),
        httpPort: text(connection.port ?? 9870),
        rpcPort: text(connection.rpc_port ?? 8020),
        // Kerberos (ADR 0105, lot H1): the run receives the connection's ticket, not a user.
        kerberos: connection.kerberos_principal ? 'true' : 'false',
        user: connection.kerberos_principal ? '' : text(connection.username),
        servicePrincipal: text(connection.kerberos_service_principal),
        path: params.path?.trim() ? params.path : text(connection.path),
      };
    case 'readHttp': {
      const auth = connection.auth_type ?? 'none';
      const { path, query } = splitPath(connection.path);
      return {
        ...params,
        baseUrl: text(connection.base_url),
        ...(path ? { path } : {}),
        ...(query ? { query } : {}),
        auth,
        header: text(connection.auth_header),
        user: auth === 'basic' ? text(connection.username) : '',
        password: auth === 'basic' ? secret : '',
        token: auth === 'bearer' || auth === 'header' ? secret : '',
      };
    }
    // ADR 0120: a managed store is designated by its connection's id, never by its host or secret
    // (graal-api sets `LOWCODE_CONN_<ID>_*` in the run's pod, implicit binding of ADR 0109).
    case 'readNeo4j':
    case 'writeNeo4j':
    case 'readQdrant':
    case 'writeQdrant':
    case 'readMilvus':
    case 'writeMilvus':
    case 'readOpenSearch':
    case 'writeOpenSearch':
      return { ...params, connection: connection.id ?? '' };
    default:
      return params;
  }
}
