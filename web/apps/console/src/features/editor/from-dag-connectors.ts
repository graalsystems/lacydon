// SPDX-License-Identifier: Apache-2.0
import { CDC_COLUMNS } from './connectors';
import { conditionOf, DagImportError } from './from-dag';
import type { NodeParams, NodeTypeId } from './node-types';
import { formatChecks } from './quality';

/**
 * L'inverse de `connectors.ts` (lot L07) : une tâche de connecteur ou de contrôles qualité du
 * moteur → la boîte du canevas et ses paramètres TEXTE, dans la syntaxe que relit `toDag`.
 * `toDag(fromDag(dag))` rend le même DAG (`from-dag.test.ts`, fixture `connecteurs.dag.json`).
 *
 * `undefined` = cette tâche n'est pas un connecteur L07 : `from-dag.ts` garde la main (S3, local,
 * filtre, jointure…). Un champ secret qui n'est pas une référence `${secret:<id>}` arrête l'import
 * en nommant le CHAMP (`literalCredentials`), jamais la valeur.
 */
type Json = Record<string, unknown>;
type Imported = { node: NodeTypeId; params: NodeParams };

const asRecord = (value: unknown): Json =>
  typeof value === 'object' && value !== null && !Array.isArray(value) ? (value as Json) : {};
const text = (value: unknown): string =>
  typeof value === 'string' ? value : typeof value === 'number' ? String(value) : '';
const flag = (value: unknown, fallback: boolean): string =>
  String(typeof value === 'boolean' ? value : fallback);

const SECRET_REF = /^\$\{secret:[a-z0-9][a-z0-9-]{0,63}\}$/u;

function reference(taskId: string, value: unknown, field: string): string {
  if (value === undefined || value === null) return '';
  if (typeof value !== 'string' || !SECRET_REF.test(value))
    throw new DagImportError(taskId, 'literalCredentials', field);
  return value;
}

function structureOf(params: Json, drop: string[] = []): string {
  if (!Array.isArray(params['structure'])) return '';
  return params['structure']
    .map((column) => asRecord(column))
    .filter((column) => !drop.includes(String(column['name'])))
    .map((column) => `${String(column['name'])}:${String(column['type'])}`)
    .join(', ');
}

function sqlParams(taskId: string, object: Json): NodeParams {
  const url = /^(postgresql|mysql|mariadb|sqlserver|oracle):\/\/(.+)$/u.exec(text(object['url']));
  if (!url) throw new DagImportError(taskId, 'badConnector', text(object['url']));
  return {
    dbms: url[1]!,
    host: url[2]!,
    port: text(object['port']),
    database: text(object['db']),
    schema: text(object['schema_db']),
    table: text(object['table']),
    user: text(object['user']),
    password: reference(taskId, object['password'], 'password'),
    sslMode: text(object['ssl_mode']) || 'default',
  };
}

function sftpParams(taskId: string, connector: Json): NodeParams {
  const options = asRecord(connector['options']);
  return {
    host: text(options['host']),
    port: text(options['port']),
    user: text(options['username']),
    password: reference(taskId, options['password'], 'password'),
    privateKey: reference(taskId, options['private_key'], 'private_key'),
    hostKey: text(options['host_key']),
  };
}

function hdfsParams(connector: Json): NodeParams {
  const options = asRecord(connector['options']);
  return {
    namenode: text(options['namenode']),
    httpPort: text(options['http_port']),
    rpcPort: text(options['rpc_port']),
    kerberos: options['kerberos'] === true ? 'true' : 'false',
    user: text(options['user']),
    servicePrincipal: text(options['service_principal']),
  };
}

/** Objet d'un fichier distant → `path`, `format`, `encoding`, `lines`. */
function remoteFile(taskId: string, object: Json, read: boolean): NodeParams {
  const format = text(object['type']);
  const formats = read ? ['csv', 'parquet', 'json', 'sas7bdat'] : ['csv', 'parquet', 'json'];
  if (!formats.includes(format))
    throw new DagImportError(taskId, 'unsupportedTask', `${read ? 'read' : 'write'} ${format}`);
  // Un CSV relu doit être celui que `toDag` écrit (en-tête) ; sinon il serait réécrit autrement.
  if (format === 'csv' && object['header'] !== true) throw new DagImportError(taskId, 'badParams', 'header');
  return {
    path: text(object['path']),
    format,
    encoding: text(object['encoding']) || 'infer',
    lines: flag(object['lines'], true),
  };
}

function httpParams(taskId: string, params: Json): NodeParams {
  const options = asRecord(asRecord(params['connector'])['options']);
  const auth = asRecord(options['auth']);
  const object = asRecord(params['object']);
  const pagination = asRecord(object['pagination']);
  const kind = text(pagination['type']) || 'none';
  const query = Object.entries(asRecord(object['params']))
    .map(([key, value]) => `${key}=${text(value)}`)
    .join('&');
  const authType = text(auth['type']) || 'none';
  return {
    baseUrl: text(options['base_url']),
    path: text(object['path']),
    query,
    recordsPath: text(object['records_path']),
    maxPages: text(object['max_pages']),
    pagination: kind,
    pageParam: text(pagination['param']),
    pageStart: text(pagination['start']),
    sizeParam: text(pagination['size_param'] ?? pagination['limit_param']),
    pageSize: text(pagination['size'] ?? pagination['limit']),
    cursorPath: text(pagination['cursor_path']),
    auth: authType,
    header: text(auth['header']),
    user: text(auth['username']),
    password: reference(taskId, auth['password'], 'password'),
    token: reference(taskId, auth['token'], 'token'),
    structure: structureOf(params),
  };
}

function icebergParams(params: Json): NodeParams {
  const options = asRecord(asRecord(params['connector'])['options']);
  return { table: text(options['table']), namespace: text(options['namespace']) };
}

export function connectorNodeOf(taskId: string, type: string, params: Json): Imported | undefined {
  // ADR 0120 : un magasin géré (neo4j, qdrant, milvus, opensearch) — connexion du projet, forme fermée.
  const datastore = datastoreNodeOf(taskId, type, params);
  if (datastore) return datastore;
  const connector = asRecord(params['connector']);
  const object = asRecord(params['object']);
  const connectorType = text(connector['type']);
  if (type === 'expect') {
    const checks = formatChecks(params['checks']);
    if (checks === undefined) throw new DagImportError(taskId, 'badParams', 'checks');
    return { node: 'expect', params: { checks } };
  }
  if (type === 'read') {
    switch (params['type']) {
      case 'sql':
        return { node: 'readSql', params: { ...sqlParams(taskId, object), structure: structureOf(params) } };
      case 'http':
        return { node: 'readHttp', params: httpParams(taskId, params) };
      case 'iceberg':
        return { node: 'readIceberg', params: { ...icebergParams(params), structure: structureOf(params) } };
      case 'cdc': {
        const options = asRecord(connector['options']);
        const url = /^postgresql:\/\/(.+)$/u.exec(text(options['url']));
        if (!url) throw new DagImportError(taskId, 'badConnector', text(options['url']));
        return {
          node: 'readCdc',
          params: {
            host: url[1]!,
            port: text(options['port']),
            database: text(options['db']),
            user: text(options['user']),
            password: reference(taskId, options['password'], 'password'),
            table: text(options['table']),
            slot: text(options['slot']),
            publication: text(options['publication']),
            create: flag(options['create'], true),
            // Les colonnes du changement sont ajoutées par le moteur, pas déclarées.
            structure: structureOf(
              params,
              CDC_COLUMNS.map((item) => item.name),
            ),
          },
        };
      }
      case 'file': {
        if (connectorType === 'sftp')
          return {
            node: 'readSftp',
            params: {
              ...sftpParams(taskId, connector),
              ...remoteFile(taskId, object, true),
              structure: structureOf(params),
            },
          };
        if (connectorType === 'hdfs')
          return {
            node: 'readHdfs',
            params: {
              ...hdfsParams(connector),
              ...remoteFile(taskId, object, true),
              structure: structureOf(params),
            },
          };
        return undefined;
      }
      default:
        return undefined;
    }
  }
  if (type === 'write') {
    switch (params['type']) {
      case 'sql':
        return {
          node: 'writeTable',
          params: { ...sqlParams(taskId, object), mode: text(object['mode']) || 'overwrite' },
        };
      case 'iceberg': {
        const keys = Array.isArray(object['keys']) ? object['keys'].map(text) : [];
        return {
          node: 'writeIceberg',
          params: { ...icebergParams(params), mode: text(object['mode']) || 'append', keys: keys.join(', ') },
        };
      }
      case 'file': {
        if (connectorType === 'sftp')
          return {
            node: 'writeSftp',
            params: { ...sftpParams(taskId, connector), ...remoteFile(taskId, object, false) },
          };
        if (connectorType === 'hdfs')
          return {
            node: 'writeHdfs',
            params: { ...hdfsParams(connector), ...remoteFile(taskId, object, false) },
          };
        return undefined;
      }
      default:
        return undefined;
    }
  }
  return undefined;
}

/** Fichier S3 ou local en JSON ou SAS : la boîte et ses paramètres propres (le chemin vient de `from-dag.ts`). */
export function fileFormatNodeOf(
  type: string,
  object: Json,
): { node: NodeTypeId; params: NodeParams } | undefined {
  const format = text(object['type']);
  if (type === 'read' && format === 'json')
    return { node: 'readJson', params: { lines: flag(object['lines'], true) } };
  if (type === 'read' && format === 'sas7bdat')
    return { node: 'readSas', params: { encoding: text(object['encoding']) || 'infer' } };
  if (type === 'write' && format === 'json')
    return { node: 'writeJson', params: { lines: flag(object['lines'], true) } };
  return undefined;
}

// ── Magasins gérés non SQL (ADR 0120) ─────────────────────────────────────────

const DATASTORE_BOXES: Record<string, { read: NodeTypeId; write: NodeTypeId }> = {
  neo4j: { read: 'readNeo4j', write: 'writeNeo4j' },
  qdrant: { read: 'readQdrant', write: 'writeQdrant' },
  milvus: { read: 'readMilvus', write: 'writeMilvus' },
  opensearch: { read: 'readOpenSearch', write: 'writeOpenSearch' },
};

const joined = (value: unknown) =>
  Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string').join(', ') : '';

/**
 * Une tâche de magasin géré → sa boîte, dans la syntaxe que relit `toDag` (`connectors.ts#datastoreTask`). Les
 * défauts du moteur que `toDag` n'émet pas (`database: 'neo4j'`, `id_column: 'id'`…) reviennent en clair.
 */
function datastoreNodeOf(taskId: string, type: string, params: Json): Imported | undefined {
  const engine = text(params['type']);
  const boxes = DATASTORE_BOXES[engine];
  if (!boxes || (type !== 'read' && type !== 'write')) return undefined;
  const connector = asRecord(params['connector']);
  const options = asRecord(connector['options']);
  if (text(connector['type']) !== engine)
    throw new DagImportError(taskId, 'badConnector', text(connector['type']));
  const object = asRecord(params['object']);
  const filter = object['filter'] === undefined ? '' : conditionOf(taskId, asRecord(object['filter']));
  const common: NodeParams = { connection: text(options['connection']) };
  const read = type === 'read';
  const node = read ? boxes.read : boxes.write;
  const structure: NodeParams = read ? { structure: structureOf(params) } : {};
  switch (engine) {
    case 'neo4j': {
      const mode = text(object['mode']) || 'nodes';
      return {
        node,
        params: {
          ...common,
          database: text(object['database']) || 'neo4j',
          neo4jMode: mode,
          label: text(object['label']),
          relationship: text(object['relationship']),
          fromLabel: text(object['from_label']),
          fromKey: text(object['from_key']),
          toLabel: text(object['to_label']),
          toKey: text(object['to_key']),
          properties: joined(object['properties']),
          ...(read
            ? { limit: text(object['limit']) }
            : {
                key: text(object['key']),
                sourceColumn: text(object['source_column']),
                targetColumn: text(object['target_column']),
                batchSize: text(object['batch_size']),
                createConstraint: flag(object['create_constraint'], false),
              }),
          ...structure,
        },
      };
    }
    case 'qdrant':
      return {
        node,
        params: read
          ? {
              ...common,
              collection: text(object['collection']),
              withVectors: flag(object['with_vectors'], false),
              fields: joined(object['fields']),
              condition: filter,
              limit: text(object['limit']),
              idColumn: text(object['id_column']) || 'id',
              vectorColumn: text(object['vector_column']) || 'vector',
              ...structure,
            }
          : {
              ...common,
              collection: text(object['collection']),
              idColumn: text(object['id_column']),
              vectorColumn: text(object['vector_column']),
              dimension: text(object['dimension']),
              distance: text(object['distance']) || 'Cosine',
              replicationFactor: text(object['replication_factor']),
              writeMode: text(object['mode']) || 'upsert',
              payload: joined(object['payload']),
              batchSize: text(object['batch_size']),
            },
      };
    case 'milvus':
      return {
        node,
        params: read
          ? {
              ...common,
              collection: text(object['collection']),
              fields: joined(object['output_fields']),
              condition: filter,
              limit: text(object['limit']) || '10000',
              ...structure,
            }
          : {
              ...common,
              collection: text(object['collection']),
              idColumn: text(object['id_column']),
              vectorColumn: text(object['vector_column']),
              dimension: text(object['dimension']),
              metric: text(object['metric']) || 'COSINE',
              vectorIndex: text(object['index']) || 'AUTOINDEX',
              writeMode: text(object['mode']) || 'upsert',
              batchSize: text(object['batch_size']),
            },
      };
    default:
      return {
        node,
        params: read
          ? {
              ...common,
              indexName: text(object['index']),
              fields: joined(object['fields']),
              condition: filter,
              limit: text(object['limit']),
              idColumn: text(object['id_column']),
              ...structure,
            }
          : {
              ...common,
              indexName: text(object['index']),
              idColumn: text(object['id_column']),
              writeMode: text(object['mode']) || 'index',
              vectorColumn: text(object['vector_column']),
              dimension: text(object['dimension']),
              batchSize: text(object['batch_size']),
            },
      };
  }
}
