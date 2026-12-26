// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool, type ToolContext } from './types.ts';
import { id, items, notification, NOTIFY_OPERATIONS, pick, withNotFoundHint } from './shared.ts';
import { withHints } from './kerberos.ts';

/**
 * Data connections of a project (lot L07, 2026-10-10): a relational database, an S3 bucket,
 * an SFTP server, an HTTP API or an HDFS that low-code jobs read and write.
 *
 * Two reads and two writes:
 * - `list_connections` (`findConnections`, `findConnectionById`);
 * - `inspect_connection` calls a `POST`, but it is a READ: graal-api opens the connection,
 *   lists or reads a sample, and writes nothing — neither in the source nor on its side
 *   (`DataConnectionManager.inspectConnection`; a kerberized connection has no path there: explicit refusal);
 * - `test_connection` is a WRITE (2026-11-26): testing a kerberized connection (ADR 0114 K4, identity
 *   K2) or an `http` connection when the operator sends it as a run (ADR 0071, `test-in-run`) LAUNCHES AN
 *   EPHEMERAL RUN of the project — quota consumed, pod on an infrastructure, 10 to 60 s. The rest (databases,
 *   S3, SFTP) is tested from graal-api without writing anything, but a tool's class is that of its worst call:
 *   notified,
 *   governed (`approval_id`), outside the `read` profile, never destructive (the test run stops on its own);
 * - `create_connection` (`createConnection`), which notifies like any write.
 *
 * **No secret value goes in or out.** A connection references a platform secret by its
 * identifier (`secret_id`, bound to the project and to `host:port` on the backend side):
 * the tool has NO field that carries a password, a token or a key, and the names an agent
 * would be tempted to use (`password`, `token`…) are declared so as to be REFUSED by the schema —
 * otherwise zod would silently remove them and the agent would believe it had passed them on. On output, each
 * connection is reduced to the fields of the contract's `DataConnection` schema (projection), then goes
 * through the `redactSecrets` net like any output.
 *
 * The backend router has neither an `Accept` nor a `Content-Type` predicate on these routes
 * (`DataConnectionRestApiConfig`): the bodies go out as `application/json`, like the console.
 */

/** The fields of the contract's `DataConnection` schema, and nothing else. */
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
 * Fields required per type, checked before the network (rule 6 of the folder). Same requirements as
 * `DataConnections.validate` on the backend side, reduced to presence: the fine shape (resolved host,
 * forbidden ranges) stays with the backend.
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

/** Target project: the one requested, otherwise that of the configuration; project guard before the network. */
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

/** No control character, no `..` segment: the name goes as is to the backend. */
const objectName = z
  .string()
  .min(1)
  .max(1024)
  // eslint-disable-next-line no-control-regex -- this is precisely what we reject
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
      when: 'connection_id omitted',
    },
    {
      method: 'GET',
      path: '/projects/{projectId}/connections/{connectionId}',
      operationId: 'findConnectionById',
      when: 'connection_id given',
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
      subject: `Data connection tested: ${args.connection_id}`,
      body:
        `An MCP agent tested connection ${args.connection_id} of project ${projectId}` +
        ` (${result['ok'] === true ? 'succeeded' : 'failed'}). A kerberized or in-run http connection is tested by a run.`,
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
 * A name an agent would use to pass a credential in plain text: declared so as to be REFUSED
 * (without it, zod silently removes the key, and the agent believes it has passed it on).
 */
const refused = (what: string) =>
  z
    .never({
      error: `${what} is never accepted: pass the secret_id of a platform secret. A person types the credential in the console ("New connection").`,
    })
    .optional()
    .describe(
      'Never accepted. Pass `secret_id`; a person types the credential in the console ("New connection").',
    );

/** The refused names: no field of the tool carries the VALUE of a secret. */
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
/** `http(s)://host[:port]`, without path, without query and WITHOUT credentials (`user:pass@` refused). */
const BASE_URL = /^https?:\/\/[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::[1-9][0-9]{0,4})?\/?$/;
const PATH = /^[A-Za-z0-9_./ =@,+-]{0,1024}$/;
/** Kerberos principal: name[/instance]@REALM (DataConnections.PRINCIPAL on the backend side). */
const PRINCIPAL = /^[A-Za-z0-9._-]{1,64}(\/[A-Za-z0-9._-]{1,253})?@[A-Za-z0-9.-]{1,253}$/;
/** KDC: host[:port]. */
const HOST_PORT = /^[A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?(?::[1-9][0-9]{0,4})?$/;
const port = (what: string) => z.number().int().min(1).max(65535).optional().describe(what);

/** The body fields: those of the contract that a caller writes (`id`, `owner`, dates: read-only). */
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

/** The fields that a Kerberos identity replaces (ADR 0114, lot K2: 400 CONNECTION_INVALID on the backend side). */
const EXCLUDED_BY_IDENTITY = ['kerberos_principal', 'kerberos_kdcs', 'secret_id'] as const;

/** A 501 for `kerberos_identity_id` (lot K2 not yet served): explicit, without retry. */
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
    'here: pass the `secret_id` of a platform secret bound to the project and to host:port (labels ' +
    '`graal.systems/project` and `lowcode-host` in `list_secrets`). When there is none, a person creates the ' +
    'connection and its secret together in the console ("New connection"). ' +
    'Required by type: databases host, database, username, secret_id; sftp host, username, ' +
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
      // eslint-disable-next-line no-control-regex -- this is precisely what we reject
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
      subject: `Data connection created: ${name}`,
      body: `An MCP agent declared connection "${name}" (${args.type}) in project ${projectId}.`,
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
