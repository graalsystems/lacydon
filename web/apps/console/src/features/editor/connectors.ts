// SPDX-License-Identifier: Apache-2.0
import {
  column,
  DagConversionError,
  fileParams,
  list,
  parseCondition,
  parseStructure,
  requireColumns,
  type LowCodeColumn,
  type Schema,
} from './dag';
import {
  DBMS,
  HTTP_AUTHS,
  ICEBERG_WRITE_MODES,
  MILVUS_INDEXES,
  MILVUS_MAX_QUERY,
  MILVUS_METRICS,
  MILVUS_WRITE_MODES,
  NEO4J_MODES,
  OPENSEARCH_WRITE_MODES,
  QDRANT_DISTANCES,
  QDRANT_WRITE_MODES,
  PAGINATIONS,
  READ_FORMATS,
  SAS_ENCODINGS,
  SQL_WRITE_MODES,
  WRITE_FORMATS,
  type NodeParamKey,
  type NodeParams,
  type NodeTypeId,
} from './node-types';
import type { PreparedTask } from './prepare';
import { citedColumns, parseChecks } from './quality';

/**
 * Boîtes de connecteurs et de contrôles qualité (lot L07, 2026-10-11) : les champs texte d'un nœud
 * → les paramètres d'une tâche du moteur, dans la forme EXACTE de `lowcode/src/etl/dag/schemas/`
 * (`params.py` pour SQL et fichiers, `connectors.py` pour SFTP, HDFS, HTTP, Iceberg et CDC,
 * `sources.py` pour l'API REST, Iceberg et CDC, `quality.py` pour `expect`).
 *
 * Exemples des formes émises (les mêmes que `fixtures/connecteurs.dag.json`) :
 *
 *   - lecture SQL : `{type: 'sql', connector: {type: 'sql'}, structure?, object: {type: 'jdbc',
 *     url: 'oracle://h', port?: '1521', db, schema_db?, table, user, password: '${secret:id}',
 *     ssl_mode?}}` — `port` est une CHAÎNE au moteur ; écriture : même objet + `mode`.
 *   - SFTP : `{type: 'file', connector: {type: 'sftp', options: {host, port, username,
 *     password | private_key, host_key: 'SHA256:…'}}, object: {type: 'csv'|'parquet'|'json'|'sas7bdat', path}}`.
 *   - HDFS : `{type: 'file', connector: {type: 'hdfs', options: {namenode, http_port, rpc_port, user?}}, object}`.
 *   - API REST : `{type: 'http', connector: {type: 'http', options: {base_url, auth}}, object: {path,
 *     params?, records_path?, pagination, max_pages}, structure?}`.
 *   - Iceberg : `{type: 'iceberg', connector: {type: 'iceberg', options: {table, namespace?}},
 *     object?: {type: 'iceberg', mode, keys?}}` (l'objet n'existe qu'à l'écriture).
 *   - CDC : `{type: 'cdc', connector: {type: 'postgresql_cdc', options: {url: 'postgresql://h', port?,
 *     db, user, password, slot, publication, table, create}}, structure?}`.
 *   - `expect` : `{checks: [...]}` (voir `quality.ts`).
 *   - magasins gérés (ADR 0120, `schemas/datastores.py`) : `{type: 'neo4j'|'qdrant'|'milvus'|'opensearch',
 *     connector: {type, options: {connection: '<UUID d'une connexion du projet>'}}, structure? (lecture),
 *     object: {type, …}}` — AUCUN hôte ni secret : graal-api lie la connexion au job (`LOWCODE_CONN_<ID>_*`).
 *
 * **Secrets** : `password`, `private_key`, `token` ne portent qu'une référence `${secret:<id>}`
 * (`codegen.py#SECRET_ID_PATTERN`) ; une valeur littérale est refusée en nommant le CHAMP, jamais la
 * valeur (elle peut être un vrai mot de passe). Le secret se lie à son projet et à sa destination
 * côté graal-api (`LowCodeCredentials`) : rien de cela n'est dans le DAG.
 *
 * Même règle que le reste de `toDag` : ce que le moteur refuserait (formes fermées de `codegen.py`)
 * est refusé ici, en nommant le nœud — avant tout aller-retour.
 */
export const CONNECTOR_NODES: readonly NodeTypeId[] = [
  'readSql',
  'writeTable',
  'readSftp',
  'writeSftp',
  'readHdfs',
  'writeHdfs',
  'readHttp',
  'readSas',
  'readJson',
  'writeJson',
  'readIceberg',
  'writeIceberg',
  'readCdc',
  'expect',
  // ADR 0120 : magasins gérés non SQL.
  'readNeo4j',
  'writeNeo4j',
  'readQdrant',
  'writeQdrant',
  'readMilvus',
  'writeMilvus',
  'readOpenSearch',
  'writeOpenSearch',
];

export const isConnectorNode = (type: NodeTypeId): boolean => CONNECTOR_NODES.includes(type);

// ── Formes fermées du moteur (`lowcode/src/etl/dag/codegen.py`) ───────────────

const HOST = /^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?$/u;
const SQL_DB = /^[A-Za-z0-9_][A-Za-z0-9_-]{0,62}$/u;
const IDENTIFIER = /^[A-Za-z_][A-Za-z0-9_]{0,62}$/u;
const FINGERPRINT = /^SHA256:[A-Za-z0-9+/]{43}$/u;
const SECRET_REF = /^\$\{secret:[a-z0-9][a-z0-9-]{0,63}\}$/u;
const BASE_URL = /^https?:\/\/([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)(?::(\d{1,5}))?$/u;
const HTTP_PATH = /^\/[A-Za-z0-9._~%/+,;=@:!$*'()-]{0,1023}$/u;
const HEADER = /^[A-Za-z0-9-]{1,64}$/u;
const DOTTED = /^[A-Za-z0-9_-]{1,128}(?:\.[A-Za-z0-9_-]{1,128}){0,15}$/u;
/** En-têtes qu'une authentification « header » ne peut pas porter (`FORBIDDEN_HEADERS`). */
const FORBIDDEN_HEADERS = new Set([
  'host',
  'content-length',
  'transfer-encoding',
  'connection',
  'cookie',
  'te',
]);
const MAX_PAGES = 10_000;

/** Un caractère de contrôle (`< 0x20` ou `0x7f`) : ni nom d'utilisateur, ni paramètre, ni chemin. */
const hasControl = (value: string) =>
  [...value].some((char) => char.charCodeAt(0) < 0x20 || char === '\u007f');

const trimmed = (params: NodeParams, name: NodeParamKey) => (params[name] ?? '').trim();

function required(nodeId: string, params: NodeParams, name: NodeParamKey): string {
  const value = trimmed(params, name);
  if (!value) throw new DagConversionError(nodeId, 'missingParam', name);
  return value;
}

function host(nodeId: string, params: NodeParams, name: NodeParamKey = 'host'): string {
  const value = required(nodeId, params, name);
  if (!HOST.test(value)) throw new DagConversionError(nodeId, 'badHost', value);
  return value;
}

/** Port 1..65535 ; `undefined` si le champ est vide (le moteur prend alors son défaut). */
function port(nodeId: string, params: NodeParams, name: NodeParamKey): number | undefined {
  const value = trimmed(params, name);
  if (!value) return undefined;
  const parsed = Number(value);
  if (!/^\d{1,5}$/u.test(value) || parsed < 1 || parsed > 65_535)
    throw new DagConversionError(nodeId, 'badPort', value);
  return parsed;
}

function identifier(nodeId: string, value: string): string {
  if (!IDENTIFIER.test(value)) throw new DagConversionError(nodeId, 'badIdentifier', value);
  return value;
}

/** Utilisateur : 1 à 128 caractères, sans contrôle (`_user_name` du moteur). */
function user(nodeId: string, params: NodeParams): string {
  const value = required(nodeId, params, 'user');
  if (value.length > 128 || hasControl(value)) throw new DagConversionError(nodeId, 'badSetting', 'user');
  return value;
}

/** Référence `${secret:<id>}`. Le détail nomme le CHAMP : une valeur saisie est peut-être un vrai secret. */
function secret(nodeId: string, params: NodeParams, name: NodeParamKey): string {
  const value = trimmed(params, name);
  if (!value) throw new DagConversionError(nodeId, 'missingParam', name);
  if (!SECRET_REF.test(value)) throw new DagConversionError(nodeId, 'badSecret', name);
  return value;
}

function optionalSecret(nodeId: string, params: NodeParams, name: NodeParamKey): string | undefined {
  return trimmed(params, name) ? secret(nodeId, params, name) : undefined;
}

function oneOf<T extends string>(nodeId: string, value: string, values: readonly T[], name: string): T {
  if (!(values as readonly string[]).includes(value))
    throw new DagConversionError(nodeId, 'badSetting', name);
  return value as T;
}

/** Chemin SFTP ou HDFS (`check_remote_path`) : ni `..`, ni schéma, ni `? # \`, ni contrôle. */
function remotePath(nodeId: string, params: NodeParams): string {
  const value = required(nodeId, params, 'path');
  if (
    value.length > 1024 ||
    hasControl(value) ||
    /[?#\\]/u.test(value) ||
    value.includes('://') ||
    value.split('/').includes('..')
  )
    throw new DagConversionError(nodeId, 'badPath', value);
  return value;
}

const yes = (params: NodeParams, name: NodeParamKey, fallback: boolean) =>
  params[name] === undefined || params[name] === '' ? fallback : params[name] === 'true';

/** Objet d'un fichier lu (`CsvReader`, `ParquetReader`, `JsonReader`, `Sas7bdatReader`). */
function readObject(nodeId: string, params: NodeParams, path: string): Record<string, unknown> {
  const format = oneOf(nodeId, params.format ?? 'csv', READ_FORMATS, 'format');
  if (format === 'csv') return { type: 'csv', header: true, path };
  if (format === 'parquet') return { type: 'parquet', path };
  if (format === 'json') return { type: 'json', path, lines: yes(params, 'lines', true) };
  return {
    type: 'sas7bdat',
    path,
    encoding: oneOf(nodeId, params.encoding || 'infer', SAS_ENCODINGS, 'encoding'),
  };
}

/** Objet d'un fichier écrit (`CsvWriter`, `ParquetWriter`, `JsonWriter`). */
function writeObject(nodeId: string, params: NodeParams, path: string): Record<string, unknown> {
  const format = oneOf(nodeId, params.format ?? 'csv', WRITE_FORMATS, 'format');
  if (format === 'csv') return { type: 'csv', header: true, path };
  if (format === 'parquet') return { type: 'parquet', path };
  return { type: 'json', path, lines: yes(params, 'lines', true) };
}

function sftpConnector(nodeId: string, params: NodeParams) {
  const password = optionalSecret(nodeId, params, 'password');
  const privateKey = optionalSecret(nodeId, params, 'privateKey');
  // Exactement un des deux (`SftpConnectorOptions._one_credential`).
  if (!password && !privateKey) throw new DagConversionError(nodeId, 'missingParam', 'password');
  if (password && privateKey) throw new DagConversionError(nodeId, 'badSecret', 'privateKey');
  const hostKey = required(nodeId, params, 'hostKey');
  if (!FINGERPRINT.test(hostKey)) throw new DagConversionError(nodeId, 'badHostKey');
  const sshPort = port(nodeId, params, 'port');
  return {
    type: 'sftp',
    options: {
      host: host(nodeId, params),
      ...(sshPort !== undefined ? { port: sshPort } : {}),
      username: user(nodeId, params),
      ...(password ? { password } : { private_key: privateKey }),
      host_key: hostKey,
    },
  };
}

/** Un principal Kerberos (`nom[/instance]@REALM`), la règle du moteur (`HdfsConnectorOptions`). */
const KERBEROS_PRINCIPAL = /^[A-Za-z0-9._-]{1,64}(\/[A-Za-z0-9._-]{1,253})?@[A-Za-z0-9.-]{1,253}$/u;

/**
 * HDFS : authentification simple (`user`), ou Kerberos (`kerberos: true`, ADR 0105, lot H1) — le
 * run reçoit alors son ticket de la plateforme ; le nom d'utilisateur, masqué, n'est pas envoyé.
 */
function hdfsConnector(nodeId: string, params: NodeParams) {
  const httpPort = port(nodeId, params, 'httpPort');
  const rpcPort = port(nodeId, params, 'rpcPort');
  const kerberos = yes(params, 'kerberos', false);
  const name = kerberos ? undefined : trimmed(params, 'user');
  if (name && (name.length > 128 || hasControl(name)))
    throw new DagConversionError(nodeId, 'badSetting', 'user');
  const service = kerberos ? trimmed(params, 'servicePrincipal') : undefined;
  if (service && !KERBEROS_PRINCIPAL.test(service))
    throw new DagConversionError(nodeId, 'badSetting', 'servicePrincipal');
  return {
    type: 'hdfs',
    options: {
      namenode: host(nodeId, params, 'namenode'),
      ...(httpPort !== undefined ? { http_port: httpPort } : {}),
      ...(rpcPort !== undefined ? { rpc_port: rpcPort } : {}),
      ...(name ? { user: name } : {}),
      ...(kerberos ? { kerberos: true } : {}),
      ...(service ? { service_principal: service } : {}),
    },
  };
}

/** Objet `jdbc` d'une lecture ou d'une écriture SQL (`SQLDataObject`). */
function sqlObject(nodeId: string, params: NodeParams): Record<string, unknown> {
  const dbms = oneOf(nodeId, params.dbms ?? 'postgresql', DBMS, 'dbms');
  const database = required(nodeId, params, 'database');
  if (!SQL_DB.test(database)) throw new DagConversionError(nodeId, 'badIdentifier', database);
  const schema = trimmed(params, 'schema');
  const sqlPort = port(nodeId, params, 'port');
  const ssl = params.sslMode ?? 'default';
  if (!['default', 'disable', 'require', 'verify'].includes(ssl))
    throw new DagConversionError(nodeId, 'badSetting', 'sslMode');
  return {
    type: 'jdbc',
    url: `${dbms}://${host(nodeId, params)}`,
    // `port` est une chaîne au moteur (`SQLDataObject.port: Optional[str]`).
    ...(sqlPort !== undefined ? { port: String(sqlPort) } : {}),
    db: database,
    ...(schema ? { schema_db: identifier(nodeId, schema) } : {}),
    table: identifier(nodeId, required(nodeId, params, 'table')),
    user: user(nodeId, params),
    password: secret(nodeId, params, 'password'),
    ...(ssl !== 'default' ? { ssl_mode: ssl } : {}),
  };
}

/** `lang=fr&region=bretagne` → `{lang: 'fr', region: 'bretagne'}` (littéraux, sans décodage). */
function queryParams(nodeId: string, value: string): Record<string, string> {
  const result: Record<string, string> = {};
  const pairs = value
    .split('&')
    .map((pair) => pair.trim())
    .filter(Boolean);
  if (pairs.length > 64) throw new DagConversionError(nodeId, 'badQuery', value);
  for (const pair of pairs) {
    const at = pair.indexOf('=');
    const key = at < 0 ? pair : pair.slice(0, at).trim();
    const item = at < 0 ? '' : pair.slice(at + 1).trim();
    if (
      !key ||
      key.length > 256 ||
      hasControl(key) ||
      item.length > 4096 ||
      hasControl(item) ||
      key in result
    )
      throw new DagConversionError(nodeId, 'badQuery', pair);
    result[key] = item;
  }
  return result;
}

function queryName(nodeId: string, params: NodeParams, name: NodeParamKey): string {
  const value = required(nodeId, params, name);
  if (value.length > 256 || hasControl(value)) throw new DagConversionError(nodeId, 'badQuery', value);
  return value;
}

function dotted(nodeId: string, value: string): string {
  if (!DOTTED.test(value)) throw new DagConversionError(nodeId, 'badSetting', value);
  return value;
}

function boundedInteger(nodeId: string, params: NodeParams, name: NodeParamKey, min: number, max: number) {
  const value = trimmed(params, name);
  if (!value) return undefined;
  const parsed = Number(value);
  if (!/^\d+$/u.test(value) || parsed < min || parsed > max)
    throw new DagConversionError(nodeId, 'badNumber', value);
  return parsed;
}

function pagination(nodeId: string, params: NodeParams): Record<string, unknown> {
  const kind = oneOf(nodeId, params.pagination ?? 'none', PAGINATIONS, 'pagination');
  switch (kind) {
    case 'none':
    case 'link':
      return { type: kind };
    case 'page': {
      const start = boundedInteger(nodeId, params, 'pageStart', 0, 1_000_000_000);
      const sizeParam = trimmed(params, 'sizeParam');
      const size = boundedInteger(nodeId, params, 'pageSize', 1, 100_000);
      return {
        type: 'page',
        param: queryName(nodeId, params, 'pageParam'),
        ...(start !== undefined ? { start } : {}),
        ...(sizeParam ? { size_param: queryName(nodeId, params, 'sizeParam') } : {}),
        ...(size !== undefined ? { size } : {}),
      };
    }
    case 'offset': {
      const limit = boundedInteger(nodeId, params, 'pageSize', 1, 100_000);
      if (limit === undefined) throw new DagConversionError(nodeId, 'missingParam', 'pageSize');
      return {
        type: 'offset',
        param: queryName(nodeId, params, 'pageParam'),
        limit_param: queryName(nodeId, params, 'sizeParam'),
        limit,
      };
    }
    case 'cursor':
      return {
        type: 'cursor',
        param: queryName(nodeId, params, 'pageParam'),
        cursor_path: dotted(nodeId, required(nodeId, params, 'cursorPath')),
      };
  }
}

function httpAuth(nodeId: string, params: NodeParams): Record<string, unknown> {
  const kind = oneOf(nodeId, params.auth ?? 'none', HTTP_AUTHS, 'auth');
  switch (kind) {
    case 'none':
      return { type: 'none' };
    case 'bearer':
      return { type: 'bearer', token: secret(nodeId, params, 'token') };
    case 'basic':
      return { type: 'basic', username: user(nodeId, params), password: secret(nodeId, params, 'password') };
    case 'header': {
      const header = required(nodeId, params, 'header');
      if (!HEADER.test(header) || FORBIDDEN_HEADERS.has(header.toLowerCase()))
        throw new DagConversionError(nodeId, 'badSetting', header);
      return { type: 'header', header, token: secret(nodeId, params, 'token') };
    }
  }
}

function httpParams(nodeId: string, params: NodeParams, structure: LowCodeColumn[] | undefined) {
  const baseUrl = required(nodeId, params, 'baseUrl');
  const url = BASE_URL.exec(baseUrl);
  if (!url || (url[2] !== undefined && (Number(url[2]) < 1 || Number(url[2]) > 65_535)))
    throw new DagConversionError(nodeId, 'badUrl', baseUrl);
  const path = required(nodeId, params, 'path');
  if (!HTTP_PATH.test(path) || path.split('/').includes('..') || path.includes('//'))
    throw new DagConversionError(nodeId, 'badPath', path);
  const query = queryParams(nodeId, params.query ?? '');
  const recordsPath = trimmed(params, 'recordsPath');
  const maxPages = boundedInteger(nodeId, params, 'maxPages', 1, MAX_PAGES);
  return {
    type: 'http',
    connector: { type: 'http', options: { base_url: baseUrl, auth: httpAuth(nodeId, params) } },
    object: {
      path,
      ...(Object.keys(query).length > 0 ? { params: query } : {}),
      ...(recordsPath ? { records_path: dotted(nodeId, recordsPath) } : {}),
      pagination: pagination(nodeId, params),
      ...(maxPages !== undefined ? { max_pages: maxPages } : {}),
    },
    ...(structure ? { structure } : {}),
  };
}

function icebergConnector(nodeId: string, params: NodeParams) {
  const namespace = trimmed(params, 'namespace');
  return {
    type: 'iceberg',
    options: {
      table: identifier(nodeId, required(nodeId, params, 'table')),
      ...(namespace ? { namespace: identifier(nodeId, namespace) } : {}),
    },
  };
}

/** Colonnes ajoutées par une source CDC (`CDC_COLUMNS` du moteur). */
export const CDC_COLUMNS: LowCodeColumn[] = [
  { name: '_op', type: 'str' },
  { name: '_lsn', type: 'str' },
  { name: '_commit_ts', type: 'str' },
  { name: '_table', type: 'str' },
];

function cdcTable(nodeId: string, params: NodeParams): string {
  const value = required(nodeId, params, 'table');
  const parts = value.split('.');
  if (parts.length > 2) throw new DagConversionError(nodeId, 'badIdentifier', value);
  parts.forEach((part) => identifier(nodeId, part));
  return value;
}

const withStructure = (structure: LowCodeColumn[] | undefined) => (structure ? { structure } : {});

export function connectorTask(
  nodeId: string,
  nodeType: NodeTypeId,
  params: NodeParams,
  input: Schema,
): PreparedTask {
  const structure = () => parseStructure(nodeId, params.structure);
  switch (nodeType) {
    case 'readSql': {
      const columns = structure();
      return {
        type: 'read',
        params: {
          type: 'sql',
          connector: { type: 'sql' },
          ...withStructure(columns),
          object: sqlObject(nodeId, params),
        },
        schema: columns,
      };
    }
    case 'writeTable':
      return {
        type: 'write',
        params: {
          type: 'sql',
          connector: { type: 'sql' },
          object: {
            ...sqlObject(nodeId, params),
            mode: oneOf(nodeId, params.mode || 'overwrite', SQL_WRITE_MODES, 'mode'),
          },
        },
        schema: input,
      };
    case 'readSftp':
    case 'readHdfs': {
      const columns = structure();
      const connector =
        nodeType === 'readSftp' ? sftpConnector(nodeId, params) : hdfsConnector(nodeId, params);
      return {
        type: 'read',
        params: {
          type: 'file',
          connector,
          ...withStructure(columns),
          object: readObject(nodeId, params, remotePath(nodeId, params)),
        },
        schema: columns,
      };
    }
    case 'writeSftp':
    case 'writeHdfs': {
      const connector =
        nodeType === 'writeSftp' ? sftpConnector(nodeId, params) : hdfsConnector(nodeId, params);
      return {
        type: 'write',
        params: { type: 'file', connector, object: writeObject(nodeId, params, remotePath(nodeId, params)) },
        schema: input,
      };
    }
    case 'readHttp': {
      const columns = structure();
      return { type: 'read', params: httpParams(nodeId, params, columns), schema: columns };
    }
    case 'readSas': {
      const columns = structure();
      const encoding = oneOf(nodeId, params.encoding || 'infer', SAS_ENCODINGS, 'encoding');
      return {
        type: 'read',
        params: fileParams(nodeId, params.path, { type: 'sas7bdat', encoding }, columns),
        schema: columns,
      };
    }
    case 'readJson': {
      const columns = structure();
      return {
        type: 'read',
        params: fileParams(nodeId, params.path, { type: 'json', lines: yes(params, 'lines', true) }, columns),
        schema: columns,
      };
    }
    case 'writeJson':
      return {
        type: 'write',
        params: fileParams(nodeId, params.path, { type: 'json', lines: yes(params, 'lines', true) }),
        schema: input,
      };
    case 'readIceberg': {
      const columns = structure();
      return {
        type: 'read',
        params: { type: 'iceberg', connector: icebergConnector(nodeId, params), ...withStructure(columns) },
        schema: columns,
      };
    }
    case 'writeIceberg': {
      const mode = oneOf(nodeId, params.mode || 'append', ICEBERG_WRITE_MODES, 'mode');
      const object: Record<string, unknown> = { type: 'iceberg', mode };
      if (mode === 'merge') {
        // `merge` = upsert sur `keys` : obligatoires, connues du schéma quand il l'est ; ailleurs, interdites.
        const keys = list(params.keys).map((name) => column(nodeId, name));
        if (keys.length === 0) throw new DagConversionError(nodeId, 'missingParam', 'keys');
        if (keys.length > 16 || new Set(keys).size !== keys.length)
          throw new DagConversionError(nodeId, 'badColumn', keys.join(', '));
        if (input) requireColumns(nodeId, input, keys);
        object['keys'] = keys;
      }
      return {
        type: 'write',
        params: { type: 'iceberg', connector: icebergConnector(nodeId, params), object },
        schema: input,
      };
    }
    case 'readCdc': {
      const columns = structure();
      const pgPort = port(nodeId, params, 'port');
      const database = required(nodeId, params, 'database');
      if (!SQL_DB.test(database)) throw new DagConversionError(nodeId, 'badIdentifier', database);
      return {
        type: 'read',
        params: {
          type: 'cdc',
          connector: {
            type: 'postgresql_cdc',
            options: {
              url: `postgresql://${host(nodeId, params)}`,
              ...(pgPort !== undefined ? { port: pgPort } : {}),
              db: database,
              user: user(nodeId, params),
              password: secret(nodeId, params, 'password'),
              slot: identifier(nodeId, required(nodeId, params, 'slot')),
              publication: identifier(nodeId, required(nodeId, params, 'publication')),
              table: cdcTable(nodeId, params),
              create: yes(params, 'create', true),
            },
          },
          ...withStructure(columns),
        },
        // Le moteur ajoute les colonnes du changement à la structure déclarée (`SchemaVisitor`).
        schema: columns ? [...columns, ...CDC_COLUMNS] : undefined,
      };
    }
    case 'readNeo4j':
    case 'writeNeo4j':
    case 'readQdrant':
    case 'writeQdrant':
    case 'readMilvus':
    case 'writeMilvus':
    case 'readOpenSearch':
    case 'writeOpenSearch':
      return datastoreTask(nodeId, nodeType, params, input);
    case 'expect': {
      const checks = parseChecks(nodeId, params.checks);
      if (input) requireColumns(nodeId, input, citedColumns(checks));
      return { type: 'expect', params: { checks }, schema: input };
    }
    default:
      throw new DagConversionError(nodeId, 'unsupportedNode');
  }
}

// ── Magasins gérés non SQL (ADR 0120 §4, `lowcode/src/etl/dag/schemas/datastores.py`) ─────────────────────────

/** Formes fermées de `codegen.py` (section « Magasins gérés non SQL »). */
const CONNECTION_ID = /^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$/u;
const DATASTORE_NAME = /^[A-Za-z_][A-Za-z0-9_]{0,127}$/u;
const DATASTORE_FIELD = /^[A-Za-z_][A-Za-z0-9_]{0,127}(?:\.[A-Za-z_][A-Za-z0-9_]{0,127}){0,7}$/u;
const NEO4J_DATABASE = /^[a-z][a-z0-9.-]{2,62}$/u;
const QDRANT_COLLECTION = /^[A-Za-z0-9_][A-Za-z0-9_-]{0,254}$/u;
const MILVUS_COLLECTION = /^[A-Za-z_][A-Za-z0-9_]{0,254}$/u;
const OPENSEARCH_INDEX = /^[a-z0-9][a-z0-9_-]{0,254}$/u;
const MAX_READ_ROWS = 100_000_000;
const MAX_BATCH = 10_000;
const MAX_NAMES = 256;

/** Les boîtes des magasins : leur moteur et leur sens. */
export const DATASTORE_NODES = {
  readNeo4j: ['neo4j', 'read'],
  writeNeo4j: ['neo4j', 'write'],
  readQdrant: ['qdrant', 'read'],
  writeQdrant: ['qdrant', 'write'],
  readMilvus: ['milvus', 'read'],
  writeMilvus: ['milvus', 'write'],
  readOpenSearch: ['opensearch', 'read'],
  writeOpenSearch: ['opensearch', 'write'],
} as const satisfies Partial<Record<NodeTypeId, readonly [string, 'read' | 'write']>>;
type DatastoreNode = keyof typeof DATASTORE_NODES;

function shaped(nodeId: string, value: string, pattern: RegExp): string {
  if (!pattern.test(value)) throw new DagConversionError(nodeId, 'badIdentifier', value);
  return value;
}

/** Une liste de noms (`a, b`) : chacun à sa forme fermée, sans doublon ; vide → `undefined` (le défaut : tous). */
function names(nodeId: string, value: string | undefined, pattern: RegExp): string[] | undefined {
  const items = list(value);
  if (items.length === 0) return undefined;
  if (items.length > MAX_NAMES || new Set(items).size !== items.length)
    throw new DagConversionError(nodeId, 'badColumn', items.join(', '));
  return items.map((item) => shaped(nodeId, item, pattern));
}

/** L'id d'une connexion du projet (UUID), jamais un hôte ni un secret. */
function connectionOf(nodeId: string, params: NodeParams): string {
  const value = required(nodeId, params, 'connection');
  if (!CONNECTION_ID.test(value)) throw new DagConversionError(nodeId, 'badConnection', value);
  return value.toLowerCase();
}

/** La colonne d'un vecteur écrit : connue du schéma amont, elle doit être de type `vector`. */
function requireVector(nodeId: string, input: Schema, name: string) {
  if (!input) return;
  const found = requireColumns(nodeId, input, [name]).find((item) => item.name === name);
  if (found && found.type !== 'vector') throw new DagConversionError(nodeId, 'badType', name);
}

function optionalName(nodeId: string, params: NodeParams, name: NodeParamKey): string | undefined {
  const value = trimmed(params, name);
  return value ? shaped(nodeId, value, DATASTORE_NAME) : undefined;
}

function datastoreTask(
  nodeId: string,
  nodeType: DatastoreNode,
  params: NodeParams,
  input: Schema,
): PreparedTask {
  const [engine, direction] = DATASTORE_NODES[nodeType];
  const connector = { type: engine, options: { connection: connectionOf(nodeId, params) } };
  const filter = trimmed(params, 'condition') ? parseCondition(nodeId, params.condition) : undefined;
  if (direction === 'read') {
    const structure = parseStructure(nodeId, params.structure, { vector: true });
    // Le moteur n'a ni l'adresse ni le secret : il ne peut pas lire le schéma, la lecture le déclare.
    if (!structure) throw new DagConversionError(nodeId, 'missingStructure');
    return {
      type: 'read',
      params: { type: engine, connector, structure, object: readObjectOf(nodeId, nodeType, params, filter) },
      schema: structure,
    };
  }
  const object = writeObjectOf(nodeId, nodeType, params);
  const columns = writtenColumns(object);
  if (input) requireColumns(nodeId, input, columns.required);
  if (columns.vector) requireVector(nodeId, input, columns.vector);
  return { type: 'write', params: { type: engine, connector, object }, schema: input };
}

function neo4jShape(nodeId: string, params: NodeParams, side: 'reader' | 'writer'): Record<string, unknown> {
  const mode = oneOf(nodeId, params.neo4jMode || 'nodes', NEO4J_MODES, 'neo4jMode');
  const database = trimmed(params, 'database') || 'neo4j';
  const properties = names(nodeId, params.properties, DATASTORE_NAME);
  const shape: Record<string, unknown> = {
    type: 'neo4j',
    ...(database !== 'neo4j' ? { database: shaped(nodeId, database, NEO4J_DATABASE) } : {}),
    mode,
  };
  if (mode === 'nodes') {
    shape['label'] = shaped(nodeId, required(nodeId, params, 'label'), DATASTORE_NAME);
  } else {
    const ends = [
      ['relationship', 'relationship'],
      ['fromLabel', 'from_label'],
      ['fromKey', 'from_key'],
      ['toLabel', 'to_label'],
      ['toKey', 'to_key'],
    ] as const;
    for (const [field, key] of ends)
      shape[key] = shaped(nodeId, required(nodeId, params, field), DATASTORE_NAME);
    if (side === 'reader' && properties?.some((name) => name === 'source' || name === 'target'))
      throw new DagConversionError(nodeId, 'badColumn', 'source, target');
  }
  if (properties) shape['properties'] = properties;
  return shape;
}

function readObjectOf(
  nodeId: string,
  nodeType: DatastoreNode,
  params: NodeParams,
  filter: Record<string, unknown> | undefined,
): Record<string, unknown> {
  const ceiling = nodeType === 'readMilvus' ? MILVUS_MAX_QUERY : MAX_READ_ROWS;
  const limit = boundedInteger(nodeId, params, 'limit', 1, ceiling);
  const withFilter = filter ? { filter } : {};
  const withLimit = limit !== undefined ? { limit } : {};
  switch (nodeType) {
    case 'readNeo4j':
      // Neo4j se lit par label ou par type de relation : aucun filtre (pas de Cypher libre).
      if (filter) throw new DagConversionError(nodeId, 'badSetting', 'condition');
      return { ...neo4jShape(nodeId, params, 'reader'), ...withLimit };
    case 'readQdrant': {
      const vectors = yes(params, 'withVectors', false);
      const idColumn = optionalName(nodeId, params, 'idColumn') ?? 'id';
      const vectorColumn = vectors ? (optionalName(nodeId, params, 'vectorColumn') ?? 'vector') : 'vector';
      if (idColumn === vectorColumn) throw new DagConversionError(nodeId, 'badColumn', idColumn);
      const fields = names(nodeId, params.fields, DATASTORE_FIELD);
      return {
        type: 'qdrant',
        collection: shaped(nodeId, required(nodeId, params, 'collection'), QDRANT_COLLECTION),
        ...(vectors ? { with_vectors: true } : {}),
        ...(fields ? { fields } : {}),
        ...withFilter,
        ...withLimit,
        ...(idColumn !== 'id' ? { id_column: idColumn } : {}),
        ...(vectorColumn !== 'vector' ? { vector_column: vectorColumn } : {}),
      };
    }
    case 'readMilvus': {
      // Milvus : la limite est toujours émise (défaut 10 000, 16 384 au plus : fenêtre de requête du serveur).
      const fields = names(nodeId, params.fields, DATASTORE_NAME);
      return {
        type: 'milvus',
        collection: shaped(nodeId, required(nodeId, params, 'collection'), MILVUS_COLLECTION),
        ...(fields ? { output_fields: fields } : {}),
        ...withFilter,
        limit: limit ?? 10_000,
      };
    }
    default: {
      const fields = names(nodeId, params.fields, DATASTORE_FIELD);
      const idColumn = optionalName(nodeId, params, 'idColumn');
      return {
        type: 'opensearch',
        index: shaped(nodeId, required(nodeId, params, 'indexName'), OPENSEARCH_INDEX),
        ...(fields ? { fields } : {}),
        ...withFilter,
        ...withLimit,
        ...(idColumn ? { id_column: idColumn } : {}),
      };
    }
  }
}

function batch(nodeId: string, params: NodeParams) {
  const value = boundedInteger(nodeId, params, 'batchSize', 1, MAX_BATCH);
  return value !== undefined ? { batch_size: value } : {};
}

function idAndVector(nodeId: string, params: NodeParams, maxDimension: number) {
  const idColumn = shaped(nodeId, required(nodeId, params, 'idColumn'), DATASTORE_NAME);
  const vectorColumn = shaped(nodeId, required(nodeId, params, 'vectorColumn'), DATASTORE_NAME);
  if (idColumn === vectorColumn) throw new DagConversionError(nodeId, 'badColumn', idColumn);
  const dimension = boundedInteger(nodeId, params, 'dimension', 1, maxDimension);
  if (dimension === undefined) throw new DagConversionError(nodeId, 'missingParam', 'dimension');
  return { id_column: idColumn, vector_column: vectorColumn, dimension };
}

function writeObjectOf(nodeId: string, nodeType: DatastoreNode, params: NodeParams): Record<string, unknown> {
  switch (nodeType) {
    case 'writeNeo4j': {
      const shape = neo4jShape(nodeId, params, 'writer');
      const properties = (shape['properties'] as string[] | undefined) ?? [];
      const constraint = yes(params, 'createConstraint', false) ? { create_constraint: true } : {};
      if (shape['mode'] === 'nodes') {
        const key = shaped(nodeId, required(nodeId, params, 'key'), DATASTORE_NAME);
        if (properties.includes(key)) throw new DagConversionError(nodeId, 'badColumn', key);
        return { ...shape, key, ...batch(nodeId, params), ...constraint };
      }
      const source = optionalName(nodeId, params, 'sourceColumn');
      const target = optionalName(nodeId, params, 'targetColumn');
      const ends = [source ?? 'source', target ?? 'target'];
      if (ends[0] === ends[1] || properties.some((name) => ends.includes(name)))
        throw new DagConversionError(nodeId, 'badColumn', ends.join(', '));
      return {
        ...shape,
        ...(source ? { source_column: source } : {}),
        ...(target ? { target_column: target } : {}),
        ...batch(nodeId, params),
        ...constraint,
      };
    }
    case 'writeQdrant': {
      const columns = idAndVector(nodeId, params, 65_536);
      const payload = names(nodeId, params.payload, DATASTORE_NAME);
      if (payload?.some((name) => name === columns.id_column || name === columns.vector_column))
        throw new DagConversionError(nodeId, 'badColumn', payload.join(', '));
      const factor = boundedInteger(nodeId, params, 'replicationFactor', 1, 16);
      return {
        type: 'qdrant',
        collection: shaped(nodeId, required(nodeId, params, 'collection'), QDRANT_COLLECTION),
        ...columns,
        distance: oneOf(nodeId, params.distance || 'Cosine', QDRANT_DISTANCES, 'distance'),
        ...(factor !== undefined ? { replication_factor: factor } : {}),
        mode: oneOf(nodeId, params.writeMode || 'upsert', QDRANT_WRITE_MODES, 'writeMode'),
        ...(payload ? { payload } : {}),
        ...batch(nodeId, params),
      };
    }
    case 'writeMilvus':
      return {
        type: 'milvus',
        collection: shaped(nodeId, required(nodeId, params, 'collection'), MILVUS_COLLECTION),
        ...idAndVector(nodeId, params, 32_768),
        metric: oneOf(nodeId, params.metric || 'COSINE', MILVUS_METRICS, 'metric'),
        index: oneOf(nodeId, params.vectorIndex || 'AUTOINDEX', MILVUS_INDEXES, 'vectorIndex'),
        mode: oneOf(nodeId, params.writeMode || 'upsert', MILVUS_WRITE_MODES, 'writeMode'),
        ...batch(nodeId, params),
      };
    default: {
      const idColumn = optionalName(nodeId, params, 'idColumn');
      const vectorColumn = optionalName(nodeId, params, 'vectorColumn');
      const dimension = boundedInteger(nodeId, params, 'dimension', 1, 16_000);
      // `vector_column` et `dimension` vont ensemble ; `upsert` exige `id_column`.
      if ((vectorColumn === undefined) !== (dimension === undefined))
        throw new DagConversionError(nodeId, 'missingParam', vectorColumn ? 'dimension' : 'vectorColumn');
      const mode = oneOf(nodeId, params.writeMode || 'index', OPENSEARCH_WRITE_MODES, 'writeMode');
      if (mode === 'upsert' && !idColumn) throw new DagConversionError(nodeId, 'missingParam', 'idColumn');
      if (idColumn && idColumn === vectorColumn) throw new DagConversionError(nodeId, 'badColumn', idColumn);
      return {
        type: 'opensearch',
        index: shaped(nodeId, required(nodeId, params, 'indexName'), OPENSEARCH_INDEX),
        ...(idColumn ? { id_column: idColumn } : {}),
        mode,
        ...(vectorColumn ? { vector_column: vectorColumn, dimension } : {}),
        ...batch(nodeId, params),
      };
    }
  }
}

/** Les colonnes qu'une écriture lit dans la trame amont (`required_columns` du moteur) et son vecteur. */
function writtenColumns(object: Record<string, unknown>): { required: string[]; vector?: string } {
  const read = (key: string) => (typeof object[key] === 'string' ? (object[key] as string) : undefined);
  const listed = (key: string) => (Array.isArray(object[key]) ? (object[key] as string[]) : []);
  switch (object['type']) {
    case 'neo4j':
      return {
        required:
          object['mode'] === 'nodes'
            ? [read('key') ?? '', ...listed('properties')]
            : [read('source_column') ?? 'source', read('target_column') ?? 'target', ...listed('properties')],
      };
    case 'qdrant':
      return {
        required: [read('id_column') ?? '', read('vector_column') ?? '', ...listed('payload')],
        vector: read('vector_column') ?? '',
      };
    case 'milvus':
      return {
        required: [read('id_column') ?? '', read('vector_column') ?? ''],
        vector: read('vector_column') ?? '',
      };
    default: {
      const vector = read('vector_column');
      return {
        required: [read('id_column'), vector].filter((item): item is string => Boolean(item)),
        ...(vector ? { vector } : {}),
      };
    }
  }
}
