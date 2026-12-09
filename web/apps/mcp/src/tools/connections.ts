// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool, type ToolContext } from './types.ts';
import { id, items, notification, NOTIFY_OPERATIONS, pick, withNotFoundHint } from './shared.ts';
import { withHints } from './kerberos.ts';

/**
 * Connexions de données d'un projet (lot L07, 2026-10-10) : une base relationnelle, un bucket S3,
 * un serveur SFTP, une API HTTP ou un HDFS que les jobs low-code lisent et écrivent.
 *
 * Deux lectures et deux écritures :
 * - `list_connections` (`findConnections`, `findConnectionById`) ;
 * - `inspect_connection` appelle un `POST`, mais c'est une LECTURE : graal-api ouvre la connexion,
 *   liste ou lit un échantillon, et n'écrit rien — ni dans la source, ni chez lui
 *   (`DataConnectionManager.inspectConnection` ; une connexion kerbérisée n'y a pas de chemin : refusée, nommée) ;
 * - `test_connection` est une ÉCRITURE (2026-11-26) : le test d'une connexion kerbérisée (ADR 0114 K4, identité
 *   K2) ou d'une connexion `http` quand l'exploitant l'envoie en run (ADR 0071, `test-in-run`) LANCE UN RUN
 *   éphémère du projet — quota consommé, pod sur une infrastructure, 10 à 60 s. Le reste (bases, S3, SFTP) se
 *   teste depuis graal-api sans rien écrire, mais la classe d'un outil est celle de son pire appel : notifié,
 *   gouverné (`approval_id`), hors du profil `read`, jamais destructif (le run de test s'arrête de lui-même) ;
 * - `create_connection` (`createConnection`), qui notifie comme toute écriture.
 *
 * **Aucune valeur de secret n'entre ni ne sort.** Une connexion référence un secret de la
 * plateforme par son identifiant (`secret_id`, lié au projet et à `host:port` côté backend) :
 * l'outil n'a AUCUN champ qui porte un mot de passe, un jeton ou une clé, et les noms qu'un agent
 * serait tenté d'employer (`password`, `token`…) sont déclarés pour être REFUSÉS par le schéma —
 * sans quoi zod les retirerait en silence et l'agent croirait les avoir transmis. En sortie, chaque
 * connexion est réduite aux champs du schéma `DataConnection` du contrat (projection), puis passe
 * par le filet `redactSecrets` comme toute sortie.
 *
 * Le routeur backend n'a de prédicat ni d'`Accept` ni de `Content-Type` sur ces routes
 * (`DataConnectionRestApiConfig`) : les corps partent en `application/json`, comme la console.
 */

/** Les champs du schéma `DataConnection` du contrat, et rien d'autre. */
export const CONNECTION_FIELDS = [
  'id',
  'name',
  'description',
  'type',
  'project_id',
  'host',
  'port',
  'database',
  'schema',
  'username',
  'secret_id',
  'bucket_id',
  'base_url',
  'path',
  'host_key',
  'ssl_mode',
  'auth_type',
  'auth_header',
  'rpc_port',
  'kerberos_principal',
  'kerberos_kdcs',
  'kerberos_service_principal',
  'kerberos_identity_id',
  'datanodes',
  'catalog_sync',
  'hive_version',
  'owner',
  'created',
  'updated',
] as const;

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
] as const;

type ConnectionType = (typeof CONNECTION_TYPES)[number];

const RELATIONAL = new Set<ConnectionType>(['postgresql', 'mysql', 'mariadb', 'sqlserver', 'oracle']);

/**
 * Champs exigés par type, contrôlés avant le réseau (règle 6 du dossier). Mêmes exigences que
 * `DataConnections.validate` côté backend, réduites à la présence : la forme fine (hôte résolu,
 * plages interdites) reste au backend.
 */
function requiredFields(type: ConnectionType, authType: string | undefined): string[] {
  if (RELATIONAL.has(type)) return ['host', 'database', 'username', 'secret_id'];
  switch (type) {
    case 'sftp':
      return ['host', 'username', 'secret_id'];
    case 'hdfs':
    case 'hive-metastore':
      return ['host'];
    case 's3':
      return ['bucket_id'];
    case 'http': {
      const auth = authType ?? 'none';
      return [
        'base_url',
        ...(auth === 'none' ? [] : ['secret_id']),
        ...(auth === 'basic' ? ['username'] : []),
        ...(auth === 'header' ? ['auth_header'] : []),
      ];
    }
    default:
      return [];
  }
}

/** Projet visé : celui demandé, sinon celui de la configuration ; garde de projet avant le réseau. */
function projectOf(context: ToolContext, requested: string | undefined): string {
  const projectId = requested ?? context.tenant.projectId;
  if (!projectId) {
    throw new TypeError('`project_id` is required: a connection belongs to a project (see `list_projects`).');
  }
  assertProjectAllowed(context.tenant, projectId);
  return projectId;
}

const connectionsPath = (projectId: string) => `/projects/${encodeURIComponent(projectId)}/connections`;

const projectShape = {
  project_id: id(
    'Project id. Omitted: the project the server is restricted to (GRAAL_MCP_PROJECT_ID).',
  ).optional(),
};

const NOT_FOUND_HINT = 'list_connections gives the connections of the project, with their ids.';

/** Pas de caractère de contrôle, pas de segment `..` : le nom part tel quel au backend. */
const objectName = z
  .string()
  .min(1)
  .max(1024)
  // eslint-disable-next-line no-control-regex -- c'est précisément ce qu'on refuse
  .refine((value) => !/[\u0000-\u001f]/.test(value), 'object must not contain control characters')
  .refine((value) => !value.split('/').includes('..'), "object must not contain '..'");

export const listConnections = defineTool({
  name: 'list_connections',
  title: 'List data connections',
  description:
    'Data connections of a project (PostgreSQL, MySQL, MariaDB, SQL Server, Oracle, S3, SFTP, HTTP, HDFS) that ' +
    'low-code jobs read and write: type, host or bucket or base URL, database, user name, and the id of the ' +
    'platform secret holding the credential — never the credential itself. With `connection_id`, that one only.',
  readOnly: true,
  inputShape: {
    ...projectShape,
    connection_id: id('Connection id. Omitted: every connection of the project.').optional(),
  },
  operations: [
    {
      method: 'GET',
      path: '/projects/{projectId}/connections',
      operationId: 'findConnections',
      when: 'connection_id omis',
    },
    {
      method: 'GET',
      path: '/projects/{projectId}/connections/{connectionId}',
      operationId: 'findConnectionById',
      when: 'connection_id fourni',
    },
  ],
  async run(context, args) {
    const projectId = projectOf(context, args.project_id);
    if (args.connection_id) {
      const { data } = await withNotFoundHint(
        context.api.call<unknown>({
          method: 'GET',
          path: `${connectionsPath(projectId)}/${encodeURIComponent(args.connection_id)}`,
          accept: MEDIA.connection,
        }),
        NOT_FOUND_HINT,
      );
      return { project_id: projectId, connection: pick(data, CONNECTION_FIELDS) };
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: connectionsPath(projectId),
      accept: MEDIA.connection,
    });
    const list = items<unknown>(data).items;
    return {
      project_id: projectId,
      total: list.length,
      connections: list.map((connection) => pick(connection, CONNECTION_FIELDS)),
    };
  },
});

export const testConnection = defineTool({
  name: 'test_connection',
  title: 'Test a data connection (may start a run)',
  description:
    'Test a data connection: returns `ok`, the latency and the server version, or the reason of the failure in ' +
    '`message`; for SFTP, also the host key fingerprint observed. No data is read. A database, S3 or SFTP ' +
    'connection is tested from graal; a Kerberized connection (hdfs, hive-metastore, kafka, or one that names a ' +
    'Kerberos identity) — and an http connection when the operator moves its test to a run — STARTS A TEST RUN ' +
    'of the project: it counts against the quota, runs on an infrastructure (`infrastructure_id`) and takes 10 ' +
    'to 60 s. One test run at a time per connection (else 429 CONNECTION_TEST_IN_PROGRESS). A test toward a ' +
    'private address can be refused by the platform policy: a job run may still reach it.',
  readOnly: false,
  inputShape: {
    ...projectShape,
    connection_id: id('Connection id (see `list_connections`).'),
    infrastructure_id: id(
      'Infrastructure of the test run, when the test runs in a run. Omitted: the one set by the operator, else ' +
        'the first trusted Kubernetes infrastructure of the tenant.',
    ).optional(),
  },
  operations: [
    {
      method: 'POST',
      path: '/projects/{projectId}/connections/{connectionId}/test',
      operationId: 'testConnection',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const projectId = projectOf(context, args.project_id);
    const { data } = await withNotFoundHint(
      context.api.call<unknown>({
        method: 'POST',
        path: `${connectionsPath(projectId)}/${encodeURIComponent(args.connection_id)}/test`,
        accept: MEDIA.connectionTest,
        ...(args.infrastructure_id ? { query: { infrastructure_id: args.infrastructure_id } } : {}),
      }),
      NOT_FOUND_HINT,
    );
    const result = pick(data, ['ok', 'latency_ms', 'message', 'server', 'host_key']);
    const notified = await context.notify({
      icon: 'plug',
      subject: `Connexion de données testée : ${args.connection_id}`,
      body:
        `Un agent MCP a testé la connexion ${args.connection_id} du projet ${projectId}` +
        ` (${result['ok'] === true ? 'réussi' : 'échec'}). Une connexion kerbérisée ou http en run se teste par un run.`,
      vars: {
        action: 'test_connection',
        project_id: projectId,
        connection_id: args.connection_id,
        ok: String(result['ok'] === true),
      },
      to: await recipientsFor(context.api, projectId),
    });
    return {
      project_id: projectId,
      connection_id: args.connection_id,
      ...result,
      ...notification(notified),
    };
  },
});

type Inspection = {
  objects?: unknown[];
  columns?: unknown[];
  rows?: unknown[];
};

export const inspectConnection = defineTool({
  name: 'inspect_connection',
  title: 'Browse a data connection',
  description:
    'Browse what a data connection exposes, read-only. Without `object`: the tables and views (databases) or the ' +
    'files and folders (S3, SFTP, HDFS) at its base. With `object` (a table, schema.table, or a file or folder ' +
    'relative to the base path): its columns and its first `limit` rows (1-100). Nothing is written to the source.',
  readOnly: true,
  inputShape: {
    ...projectShape,
    connection_id: id('Connection id (see `list_connections`).'),
    object: objectName
      .optional()
      .describe(
        'Table, schema.table, or a file or folder relative to the base path. Omitted: list the base.',
      ),
    limit: z.number().int().min(1).max(100).optional().describe('Sample rows (1-100).'),
  },
  operations: [
    {
      method: 'POST',
      path: '/projects/{projectId}/connections/{connectionId}/inspect',
      operationId: 'inspectConnection',
    },
  ],
  async run(context, args) {
    const projectId = projectOf(context, args.project_id);
    const { data } = await withNotFoundHint(
      context.api.call<Inspection>({
        method: 'POST',
        path: `${connectionsPath(projectId)}/${encodeURIComponent(args.connection_id)}/inspect`,
        contentType: 'application/json',
        accept: MEDIA.connectionInspection,
        body: {
          ...(args.object === undefined ? {} : { object: args.object }),
          ...(args.limit === undefined ? {} : { limit: args.limit }),
        },
      }),
      NOT_FOUND_HINT,
    );
    return {
      project_id: projectId,
      connection_id: args.connection_id,
      ...pick(data, ['object', 'format', 'truncated', 'elapsed_ms']),
      objects: (data?.objects ?? []).map((entry) => pick(entry, ['name', 'kind', 'size'])),
      columns: (data?.columns ?? []).map((column) => pick(column, ['name', 'type', 'nullable'])),
      rows: Array.isArray(data?.rows) ? data.rows : [],
    };
  },
});

/**
 * Un nom qu'un agent emploierait pour passer un identifiant en clair : déclaré pour être REFUSÉ
 * (sans lui, zod retire la clé en silence, et l'agent croit l'avoir transmise).
 */
const refused = (what: string) =>
  z
    .never({
      error: `${what} is never accepted: store the credential as a platform secret and pass its secret_id.`,
    })
    .optional()
    .describe('Never accepted. Store the credential as a platform secret (console) and pass `secret_id`.');

/** Les noms refusés : aucun champ de l'outil ne porte la VALEUR d'un secret. */
export const REFUSED_CONNECTION_FIELDS = [
  'password',
  'secret',
  'secret_value',
  'token',
  'api_key',
  'private_key',
  'credentials',
  'value',
] as const;

const NAME = /^[A-Za-z0-9_.-]{1,128}$/;
const HOST = /^(?:[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?|[0-9A-Fa-f:.]{2,45})$/;
/** `http(s)://hôte[:port]`, sans chemin, sans requête et SANS identifiants (`user:pass@` refusé). */
const BASE_URL = /^https?:\/\/[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::[1-9][0-9]{0,4})?\/?$/;
const PATH = /^[A-Za-z0-9_./ =@,+-]{0,1024}$/;
/** Principal Kerberos : nom[/instance]@REALM (DataConnections.PRINCIPAL côté backend). */
const PRINCIPAL = /^[A-Za-z0-9._-]{1,64}(\/[A-Za-z0-9._-]{1,253})?@[A-Za-z0-9.-]{1,253}$/;
/** KDC : hôte[:port]. */
const HOST_PORT = /^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::[1-9][0-9]{0,4})?$/;
const port = (what: string) => z.number().int().min(1).max(65535).optional().describe(what);

/** Les champs du corps : ceux du contrat qu'un appelant écrit (`id`, `owner`, dates : lecture seule). */
const BODY_FIELDS = [
  'name',
  'description',
  'type',
  'host',
  'port',
  'database',
  'schema',
  'username',
  'secret_id',
  'bucket_id',
  'base_url',
  'path',
  'host_key',
  'ssl_mode',
  'auth_type',
  'auth_header',
  'rpc_port',
  'kerberos_principal',
  'kerberos_kdcs',
  'kerberos_service_principal',
  'kerberos_identity_id',
  'datanodes',
  'catalog_sync',
  'hive_version',
] as const;

/** Les champs qu'une identité Kerberos remplace (ADR 0114, lot K2 : 400 CONNECTION_INVALID côté backend). */
const EXCLUDED_BY_IDENTITY = ['kerberos_principal', 'kerberos_kdcs', 'secret_id'] as const;

/** Un 501 de `kerberos_identity_id` (lot K2 pas encore servi) : nommé, sans réessai. */
const IDENTITY_HINTS: Record<number, string> = {
  501:
    'kerberos_identity_id is not served by this graal-api yet (feature_disabled, reason kerberos.identities: lot K2 ' +
    'of ADR 0114). Nothing was created. Do not retry with it: declare the connection with kerberos_principal, ' +
    'kerberos_kdcs and secret_id (deprecated, still accepted), or wait for the identities.',
};

export const createConnection = defineTool({
  name: 'create_connection',
  title: 'Create a data connection',
  description:
    'Declare a data connection in a project, for low-code jobs to read or write it. The credential is NEVER passed ' +
    'here: create a platform secret first (console), bound to the project and to host:port, and pass its ' +
    '`secret_id`. Required by type: databases host, database, username, secret_id; sftp host, username, ' +
    'secret_id; hdfs and hive-metastore host (Kerberos: plus kerberos_identity_id, a Kerberos identity of the ' +
    'project from list_kerberos_identities; the former kerberos_principal, kerberos_kdcs and secret_id = the keytab ' +
    'are deprecated, still accepted); ' +
    's3 bucket_id; http base_url (plus secret_id when auth_type is not none). Then ' +
    '`test_connection`.',
  readOnly: false,
  inputShape: {
    ...projectShape,
    name: z.string().min(1).max(255).describe('Connection name, unique in the project.'),
    type: z.enum(CONNECTION_TYPES).describe('Connection type.'),
    description: z.string().max(2000).optional().describe('What this connection is for.'),
    host: z
      .string()
      .regex(HOST, 'host: a host name or an IP address')
      .optional()
      .describe('Database, SFTP or HDFS namenode host.'),
    port: port('Port. Omitted: the default of the type (5432, 3306, 1433, 1521, 22, 9870).'),
    database: z.string().regex(NAME).optional().describe('Database name (Oracle: the service name).'),
    schema: z.string().regex(NAME).optional().describe('Default schema.'),
    username: z
      .string()
      .min(1)
      .max(255)
      // eslint-disable-next-line no-control-regex -- c'est précisément ce qu'on refuse
      .refine((value) => !/[\u0000-\u001f\u007f]/.test(value), 'username must not contain control characters')
      .optional()
      .describe('User name (not secret). Its password lives in the secret named by secret_id.'),
    secret_id: z
      .string()
      .regex(/^[a-z0-9][a-z0-9-]{0,63}$/, 'secret_id: the id of a platform secret (lowercase, digits, -)')
      .optional()
      .describe('Id of the platform secret that holds the credential (see `list_secrets`). Never its value.'),
    bucket_id: id('s3: a graal bucket (it carries its own credentials).').optional(),
    base_url: z
      .string()
      .regex(BASE_URL, 'base_url: http(s)://host[:port], without path, query or credentials')
      .optional()
      .describe('http: http(s)://host[:port], without path, query or credentials.'),
    path: z
      .string()
      .regex(PATH, 'path: safe characters only')
      .refine((value) => !value.includes('..') && !value.includes('//'), "path must not contain '..' or '//'")
      .optional()
      .describe('Base folder or prefix; http: default preview path (starting with /).'),
    host_key: z
      .string()
      .regex(/^SHA256:[A-Za-z0-9+/]{43}$/, 'host_key: an OpenSSH SHA256 fingerprint')
      .optional()
      .describe('sftp: pinned host key fingerprint, SHA256:<43 base64 characters> (see test_connection).'),
    ssl_mode: z.enum(['disable', 'require', 'verify']).optional().describe('Databases: TLS mode.'),
    auth_type: z.enum(['none', 'bearer', 'basic', 'header']).optional().describe('http: authentication.'),
    auth_header: z
      .string()
      .regex(/^[A-Za-z0-9-]{1,64}$/, 'auth_header: a header name')
      .optional()
      .describe('http with auth_type header: the NAME of the header (its value is the secret).'),
    rpc_port: port('hdfs: RPC port used by Spark (default 8020).'),
    kerberos_principal: z
      .string()
      .regex(PRINCIPAL, 'kerberos_principal: name[/instance]@REALM')
      .optional()
      .describe(
        'Deprecated (ADR 0114, lot K2): use kerberos_identity_id. hdfs: Kerberos principal of the service account; secret_id then holds its keytab (base64), a secret labelled graal.systems/kerberos-keytab=true.',
      ),
    kerberos_kdcs: z
      .array(z.string().regex(HOST_PORT, 'kerberos_kdcs: host[:port]'))
      .min(1)
      .max(5)
      .optional()
      .describe(
        'Deprecated (ADR 0114, lot K2): use kerberos_identity_id, whose realm gives the KDCs. hdfs with kerberos_principal: KDC of the realm, host[:port] (88 by default), TCP only.',
      ),
    kerberos_service_principal: z
      .string()
      .regex(PRINCIPAL, 'kerberos_service_principal: name[/instance]@REALM')
      .optional()
      .describe(
        'hdfs or hive-metastore with Kerberos: principal of the service (default nn/_HOST@<realm>, hive/_HOST@<realm>). Not deprecated.',
      ),
    kerberos_identity_id: id(
      'hdfs, hive-metastore (ADR 0114, lot K2): the Kerberos identity of the same project the connection ' +
        'authenticates as (list_kerberos_identities); its realm gives the KDCs. Excludes kerberos_principal, ' +
        'kerberos_kdcs and secret_id.',
    ).optional(),
    datanodes: z
      .array(z.string().regex(HOST, 'datanodes: host names'))
      .max(64)
      .optional()
      .describe('hdfs: datanode host names a run reaches after the namenode redirect.'),
    catalog_sync: z
      .literal(true)
      .optional()
      .describe(
        'hive-metastore: publish its tables in the tenant catalog layer `hive` (requires /catalog/create on the tenant).',
      ),
    hive_version: z
      .enum(['1', '2', '3', '4'])
      .optional()
      .describe(
        'hive-metastore: its major version. `4` (Hive 4.x, no longer serves get_table): Spark runs load the Hive 3.1 ' +
          'client and iceberg-migration refuses `migrate`. Absent: Spark built-in client (metastores 1.2 to 3.1).',
      ),
    ...Object.fromEntries(REFUSED_CONNECTION_FIELDS.map((field) => [field, refused(field)])),
  },
  operations: [
    { method: 'POST', path: '/projects/{projectId}/connections', operationId: 'createConnection' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const projectId = projectOf(context, args.project_id);
    const name = args.name.trim();
    if (!name) throw new TypeError('`name` must not be blank.');
    const missing = requiredFields(args.type, args.auth_type).filter(
      (field) => (args as Record<string, unknown>)[field] === undefined,
    );
    if (missing.length > 0) {
      throw new TypeError(
        `A ${args.type} connection requires ${missing.map((field) => `\`${field}\``).join(', ')}.`,
      );
    }
    if (args.type === 's3' && args.secret_id !== undefined) {
      throw new TypeError('An s3 connection takes no `secret_id`: the bucket carries its credentials.');
    }
    if (args.kerberos_identity_id !== undefined) {
      if (args.type !== 'hdfs' && args.type !== 'hive-metastore') {
        throw new TypeError('`kerberos_identity_id` is for an hdfs or hive-metastore connection only.');
      }
      const clashing = EXCLUDED_BY_IDENTITY.filter((field) => args[field] !== undefined);
      if (clashing.length > 0) {
        throw new TypeError(
          `\`kerberos_identity_id\` excludes ${clashing.map((field) => `\`${field}\``).join(', ')}: the identity carries the principal, its realm the KDCs.`,
        );
      }
    } else if (args.type === 'hdfs' || args.type === 'hive-metastore') {
      if (args.kerberos_principal === undefined && args.secret_id !== undefined) {
        throw new TypeError(
          `An ${args.type} connection without Kerberos takes no \`secret_id\`: set \`kerberos_principal\` to use a keytab.`,
        );
      }
      if (
        args.kerberos_principal !== undefined &&
        (args.kerberos_kdcs === undefined || args.secret_id === undefined)
      ) {
        throw new TypeError(
          `A Kerberos ${args.type} connection requires \`kerberos_kdcs\` and \`secret_id\` (the keytab, base64).`,
        );
      }
    }
    if (args.type !== 'hive-metastore' && args.catalog_sync !== undefined) {
      throw new TypeError('`catalog_sync` publishes the tables of a hive-metastore connection only.');
    }
    if (args.type !== 'hive-metastore' && args.hive_version !== undefined) {
      throw new TypeError('`hive_version` is the major version of a hive-metastore connection only.');
    }
    if (args.type === 'hive-metastore' && (args.rpc_port !== undefined || args.datanodes !== undefined)) {
      throw new TypeError('A hive-metastore connection takes neither `rpc_port` nor `datanodes`.');
    }
    if (args.type === 'http' && (args.auth_type ?? 'none') === 'none' && args.secret_id !== undefined) {
      throw new TypeError('`auth_type` none takes no `secret_id`.');
    }
    const body = { ...pick(args, BODY_FIELDS), name };
    const { data } = await withHints(
      context.api.call<Record<string, unknown>>({
        method: 'POST',
        path: connectionsPath(projectId),
        contentType: 'application/json',
        accept: MEDIA.connection,
        body,
      }),
      args.kerberos_identity_id === undefined ? {} : IDENTITY_HINTS,
    );
    const connection = pick(data, CONNECTION_FIELDS);
    const connectionId = typeof data?.['id'] === 'string' ? data['id'] : '';
    const notified = await context.notify({
      icon: 'plug',
      subject: `Connexion de données créée : ${name}`,
      body: `Un agent MCP a déclaré la connexion « ${name} » (${args.type}) dans le projet ${projectId}.`,
      vars: {
        action: 'create_connection',
        project_id: projectId,
        connection_id: connectionId,
        type: args.type,
      },
      to: await recipientsFor(context.api, projectId),
    });
    return {
      connection,
      connection_id: connectionId || null,
      ...notification(notified),
      next: 'test_connection to check it, inspect_connection to browse it.',
    };
  },
});

export const connectionReadTools = [listConnections, inspectConnection];
export const connectionWriteTools = [testConnection, createConnection];
