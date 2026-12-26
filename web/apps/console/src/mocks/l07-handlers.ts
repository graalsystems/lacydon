// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse, type JsonBodyType } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { accessDb } from './access-db';
import { dataDb } from './data-db';
import { CURRENT_USER, db } from './db';
import { searchCatalog, searchParamsOf } from './catalog-db';
import { connectionDb, inspect, lineageDb, previewDb, testResult } from './l07-db';
import { k2IdentitiesOff, k2Identity } from './kerberos-k2-handlers';

/**
 * MSW handlers of lot **L07** — `connection`, `lineage` and `table` tags of the contract. Like the
 * backend (`DataConnectionHandler`, `LineageHandler`, `LowCodePreviewHandler`, `MetaHandler#searchTables`):
 *   - routes without a `Content-Type` predicate (the console sends `application/json`);
 *   - responses in their `vnd` media type (`connection`, `connection-test`, `connection-inspection`,
 *     `lineage`, `quality`, `preview`, `table`);
 *   - a connection validates its references: the secret exists, is not a bucket secret, carries the
 *     project label and the destination one (`CONNECTION_SECRET`), the bucket of an S3 connection
 *     exists (`BUCKET_NOT_FOUND`); a missing required field → `CONNECTION_INVALID`;
 *   - a run without a quality report → 404 `RUN_NOT_FOUND` (that is what `LineageHandler` returns).
 */
const vnd = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const json = (body: JsonBodyType, resource: string, status = 200) =>
  HttpResponse.json(body, { status, headers: vnd(resource) });
const error = (status: number, code: string, message: string) =>
  HttpResponse.json({ code, message }, { status, headers: vnd('error') });

const TYPES = [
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
  // ADR 0114: an external Kafka broker, declared with Kerberos only (`DataConnections#kafka`).
  'kafka',
];
const DATABASES = TYPES.slice(0, 5);
const DEFAULT_PORTS: Record<string, number> = {
  postgresql: 5432,
  mysql: 3306,
  mariadb: 3306,
  sqlserver: 1433,
  oracle: 1521,
  sftp: 22,
  hdfs: 9870,
  'hive-metastore': 9083,
  kafka: 9092,
};
/** `DataConnection.HIVE_VERSIONS`: major version of a Hive metastore. */
const HIVE_VERSIONS = ['1', '2', '3', '4'];
/** Contract fields a write can set; any other field is ignored, like Jackson. */
const WRITABLE = [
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
  'token_url',
  'client_id',
  'scope',
  'token_subject',
  'rpc_port',
  'hive_version',
  // ADR 0105/0114: the old Kerberos mode (deprecated, accepted throughout v1) and the pointed-to identity (K2).
  'kerberos_principal',
  'kerberos_kdcs',
  'kerberos_service_principal',
  'kerberos_managed',
  'kerberos_identity_id',
];
const KERBEROS_TYPES = ['hdfs', 'hive-metastore', 'kafka'];

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/** `DataConnection#destination`: `host:port` in lowercase, `undefined` for S3. */
function destination(input: Record<string, unknown>): string | undefined {
  const type = text(input['type']);
  if (type === 'http') {
    try {
      const url = new URL(text(input['base_url']));
      return `${url.hostname.toLowerCase()}:${url.port || (url.protocol === 'http:' ? 80 : 443)}`;
    } catch {
      return undefined;
    }
  }
  const host = text(input['host']);
  if (type === 's3' || !host) return undefined;
  const port = typeof input['port'] === 'number' ? input['port'] : (DEFAULT_PORTS[type] ?? 0);
  return `${host.toLowerCase()}:${port}`;
}

/** Destination of the token endpoint (OAuth): `host:port` of `token_url`. */
function tokenDestination(input: Record<string, unknown>): string | undefined {
  try {
    const url = new URL(text(input['token_url']));
    return `${url.hostname.toLowerCase()}:${url.port || 443}`;
  } catch {
    return undefined;
  }
}

/** `DataConnections#validate` + `DataConnectionManager#checkReferences`, reduced to the mock. */
function problem(input: Record<string, unknown>, projectId: string, tenant: string): Response | undefined {
  const type = text(input['type']);
  // ADR 0114, K2: `kerberos_identity_id`; as long as identities are not served, 501 BEFORE any validation.
  const identityId = text(input['kerberos_identity_id']);
  if (identityId) {
    if (k2IdentitiesOff())
      return HttpResponse.json(
        {
          code: 'feature_disabled',
          message: 'Kerberos identities are not served',
          reason: 'kerberos.identities',
        },
        { status: 501, headers: vnd('error') },
      );
    if (!KERBEROS_TYPES.includes(type))
      return error(
        400,
        'CONNECTION_INVALID',
        'Connection invalid: kerberos_identity_id is for hdfs, hive-metastore and kafka',
      );
    if (
      ['kerberos_principal', 'kerberos_kdcs', 'kerberos_managed', 'secret_id'].some(
        (key) => input[key] !== undefined,
      )
    )
      return error(
        400,
        'CONNECTION_INVALID',
        'Connection invalid: kerberos_identity_id excludes kerberos_principal, kerberos_kdcs, kerberos_managed and secret_id',
      );
    const designated = k2Identity(tenant, projectId, identityId);
    if (!designated)
      return error(
        400,
        'CONNECTION_INVALID',
        `Connection invalid: ${identityId} is not a Kerberos identity of the project`,
      );
    // ADR 0114, lot K3b (`DataConnectionManager#checkReferences`): delegation tokens serve only `hdfs`.
    if (
      designated.source === 'cluster-secret' &&
      designated.content === 'delegation-token' &&
      type !== 'hdfs'
    )
      return error(
        400,
        'CONNECTION_INVALID',
        'Connection invalid: kerberos_identity_id designates Hadoop delegation tokens (content delegation-token): they serve hdfs connections only',
      );
  }
  if (
    type === 'kafka' &&
    !identityId &&
    !text(input['kerberos_principal']) &&
    input['kerberos_managed'] !== true
  )
    return error(400, 'CONNECTION_INVALID', 'Connection invalid: a kafka connection needs Kerberos');
  if (!text(input['name'])) return error(400, 'CONNECTION_INVALID', 'Connection invalid: name is required');
  if (!TYPES.includes(type))
    return error(400, 'CONNECTION_INVALID', `Connection invalid: unknown type ${type}`);
  if (
    (DATABASES.includes(type) || ['sftp', 'hdfs', 'hive-metastore', 'kafka'].includes(type)) &&
    !text(input['host'])
  )
    return error(400, 'CONNECTION_INVALID', 'Connection invalid: host is required');
  const hiveVersion = text(input['hive_version']);
  if (hiveVersion && type !== 'hive-metastore')
    return error(
      400,
      'CONNECTION_INVALID',
      'Connection invalid: hive_version is the major version of a hive-metastore connection only',
    );
  if (hiveVersion && !HIVE_VERSIONS.includes(hiveVersion))
    return error(400, 'CONNECTION_INVALID', 'Connection invalid: hive_version must be one of 1, 2, 3, 4');
  if (type === 'http' && !/^https?:\/\/[^/]+$/u.test(text(input['base_url'])))
    return error(400, 'CONNECTION_INVALID', 'Connection invalid: base_url must be http(s)://host[:port]');
  const authType = text(input['auth_type']);
  const oauth = authType === 'oauth2-client-credentials' || authType === 'oauth2-jwt-bearer';
  if (type === 'http' && oauth) {
    if (!text(input['base_url']).startsWith('https://'))
      return error(400, 'CONNECTION_INVALID', 'Connection invalid: base_url must be https with OAuth');
    if (!text(input['token_url']))
      return error(400, 'CONNECTION_INVALID', 'Connection invalid: token_url is required with OAuth');
    if (!/^https:\/\/[^/\s]+(\/\S*)?$/u.test(text(input['token_url'])))
      return error(
        400,
        'CONNECTION_INVALID',
        'Connection invalid: token_url must be https://host[:port][/path]',
      );
    if (authType === 'oauth2-client-credentials' && !text(input['client_id']))
      return error(
        400,
        'CONNECTION_INVALID',
        'Connection invalid: client_id is required with oauth2-client-credentials',
      );
    if (authType === 'oauth2-jwt-bearer' && !text(input['scope']))
      return error(400, 'CONNECTION_INVALID', 'Connection invalid: scope is required with oauth2-jwt-bearer');
    if (authType !== 'oauth2-jwt-bearer' && text(input['token_subject']))
      return error(
        400,
        'CONNECTION_INVALID',
        'Connection invalid: token_subject is only for oauth2-jwt-bearer',
      );
  }
  if (type === 's3' && !dataDb.bucket(text(input['bucket_id'])))
    return error(404, 'BUCKET_NOT_FOUND', `Bucket ${text(input['bucket_id'])} doesn't exist`);
  const secretId = text(input['secret_id']);
  if (secretId) {
    const secret = accessDb.secret(secretId) as { labels?: Record<string, string> } | undefined;
    if (!secret) return error(400, 'CONNECTION_SECRET', `secret ${secretId} does not exist`);
    const labels = secret.labels ?? {};
    if (labels['bucket']) return error(400, 'CONNECTION_SECRET', `secret ${secretId} belongs to a bucket`);
    if (labels['graal.systems/project'] !== projectId)
      return error(
        400,
        'CONNECTION_SECRET',
        `secret ${secretId} is not bound to the project (label graal.systems/project)`,
      );
    const target = oauth ? tokenDestination(input) : destination(input);
    if (oauth && labels['lowcode-api-host'] !== destination(input))
      return error(
        400,
        'CONNECTION_SECRET',
        `secret ${secretId} is not bound to the API ${destination(input) ?? '?'} (label lowcode-api-host)`,
      );
    if (!target || labels['lowcode-host'] !== target)
      return error(
        400,
        'CONNECTION_SECRET',
        `secret ${secretId} is not bound to ${target ?? '?'} (label lowcode-host)`,
      );
  }
  return undefined;
}

/**
 * `ConnectionSecrets`: the platform opens the secret of a connection, its data is the base64 of the
 * value. Without this check the mock accepted a value sent as typed, and no test saw the defect.
 */
function unreadableSecret(secretId: string | undefined) {
  const data = secretId ? (accessDb.secret(secretId) as { data?: string } | undefined)?.data : undefined;
  if (data === undefined || /^[A-Za-z0-9+/]*={0,2}$/u.test(data.replace(/\s/gu, ''))) return undefined;
  return error(
    400,
    'CONNECTION_SECRET',
    `The value of secret ${secretId} is not base64, so the platform cannot open it: replace its value in the console, which encodes it, or write it in base64 through the API (the data of the secret)`,
  );
}

const project = (projectId: string) => db.project(projectId);
const owner = `${CURRENT_USER.firstname} ${CURRENT_USER.lastname}`;

const KIND_WITHOUT_DRIVER = {
  id: 'sample-db',
  label: 'Sample DB',
  database: 'required',
  default_port: 7000,
  default_ssl_mode: 'verify',
  ssl_modes: [{ mode: 'verify', default_port: 7000 }],
  uses: ['warehouse', 'test'],
  driver_present: false,
  driver_instructions: 'Put sample.jar in the drivers directory of the platform and restart.',
  verified: true,
};

export function l07Handlers() {
  const base = '/projects/:projectId/connections';
  return [
    // --- connections ------------------------------------------------------------------------
    // ADR 0140: the kinds that add-on modules declare; the mocks have no module.
    // `sessionStorage['graal.mock.kind-without-driver']`: a module declares a warehouse kind whose driver is missing.
    http.get(route('/connections/kinds'), () =>
      json(
        globalThis.sessionStorage?.getItem('graal.mock.kind-without-driver') ? [KIND_WITHOUT_DRIVER] : [],
        'connection',
      ),
    ),

    http.get(route(base), ({ params }) => {
      const projectId = String(params['projectId']);
      if (!project(projectId)) return error(404, 'PROJECT_NOT_FOUND', `Project ${projectId} doesn't exist`);
      return json(connectionDb.list(projectId), 'connection');
    }),

    http.post(route(base), async ({ params, request }) => {
      const projectId = String(params['projectId']);
      if (!project(projectId)) return error(404, 'PROJECT_NOT_FOUND', `Project ${projectId} doesn't exist`);
      const body = (await request.json()) as Record<string, unknown>;
      const input = Object.fromEntries(Object.entries(body).filter(([key]) => WRITABLE.includes(key)));
      const refused = problem(input, projectId, request.headers.get('X-Tenant') ?? '');
      if (refused) return refused;
      return json(connectionDb.create(projectId, input, owner), 'connection', 201);
    }),

    http.get(route(`${base}/:connectionId`), ({ params }) => {
      const connection = connectionDb.get(String(params['projectId']), String(params['connectionId']));
      if (!connection)
        return error(
          404,
          'CONNECTION_NOT_FOUND',
          `Connection ${String(params['connectionId'])} doesn't exist`,
        );
      return json(connection, 'connection');
    }),

    http.patch(route(`${base}/:connectionId`), async ({ params, request }) => {
      const projectId = String(params['projectId']);
      const connection = connectionDb.get(projectId, String(params['connectionId']));
      if (!connection)
        return error(
          404,
          'CONNECTION_NOT_FOUND',
          `Connection ${String(params['connectionId'])} doesn't exist`,
        );
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      // The type does not change (`DataConnectionManager#updateConnection`), and nothing outside the contract.
      if (operations.some((operation) => !WRITABLE.includes(operation.path.split('/')[1] ?? '')))
        return error(400, 'CONNECTION_INVALID', 'Connection invalid: unknown field');
      if (operations.some((operation) => operation.path === '/type'))
        return error(400, 'CONNECTION_INVALID', 'Connection invalid: the type cannot change');
      // ADR 0108 (`DataConnections#managedEdit`): the platform connection only changes name,
      // description, schema and path.
      if (
        connection.managed &&
        operations.some(
          (operation) =>
            !['name', 'description', 'schema', 'path'].includes(operation.path.split('/')[1] ?? ''),
        )
      )
        return error(
          400,
          'CONNECTION_INVALID',
          'Connection invalid: this field of a connection managed by graal can not be changed',
        );
      const draft = structuredClone(connection);
      connectionDb.patch(draft, operations);
      const refused = problem(
        draft as unknown as Record<string, unknown>,
        projectId,
        request.headers.get('X-Tenant') ?? '',
      );
      if (refused) return refused;
      return json(connectionDb.patch(connection, operations), 'connection');
    }),

    http.delete(route(`${base}/:connectionId`), ({ params }) => {
      // ADR 0108: the platform connection goes away with its resource, not by hand.
      if (connectionDb.get(String(params['projectId']), String(params['connectionId']))?.managed)
        return error(
          400,
          'CONNECTION_INVALID',
          'Connection invalid: this connection is managed by graal for its resource: it is deleted with the resource',
        );
      if (!connectionDb.remove(String(params['projectId']), String(params['connectionId'])))
        return error(
          404,
          'CONNECTION_NOT_FOUND',
          `Connection ${String(params['connectionId'])} doesn't exist`,
        );
      return new HttpResponse(null, { status: 202 });
    }),

    http.post(route(`${base}/:connectionId/test`), ({ params }) => {
      const connection = connectionDb.get(String(params['projectId']), String(params['connectionId']));
      if (!connection)
        return error(
          404,
          'CONNECTION_NOT_FOUND',
          `Connection ${String(params['connectionId'])} doesn't exist`,
        );
      return unreadableSecret(connection.secret_id) ?? json(testResult(connection), 'connection-test');
    }),

    http.post(route(`${base}/:connectionId/inspect`), async ({ params, request }) => {
      const connection = connectionDb.get(String(params['projectId']), String(params['connectionId']));
      if (!connection)
        return error(
          404,
          'CONNECTION_NOT_FOUND',
          `Connection ${String(params['connectionId'])} doesn't exist`,
        );
      const raw = await request.text();
      const body = (raw ? JSON.parse(raw) : {}) as { object?: unknown; limit?: unknown; offset?: unknown };
      const limit = typeof body.limit === 'number' ? body.limit : 20;
      if (!Number.isInteger(limit) || limit < 1 || limit > 100)
        return error(400, 'CONNECTION_INVALID', 'Connection invalid: limit must be between 1 and 100');
      const offset = typeof body.offset === 'number' ? body.offset : 0;
      if (!Number.isInteger(offset) || offset < 0 || offset > 1000)
        return error(400, 'CONNECTION_INVALID', 'Connection invalid: offset must be between 0 and 1000');
      const refused = unreadableSecret(connection.secret_id);
      if (refused) return refused;
      const object = text(body.object).replace(/^\/+/u, '') || undefined;
      const inspection = inspect(connection, object, limit, offset);
      if (!inspection)
        return error(400, 'CONNECTION_INVALID', `Connection invalid: ${object ?? ''} not found`);
      return json(inspection, 'connection-inspection');
    }),

    // --- lineage and quality ---------------------------------------------------------------
    http.get(route('/lineage/datasets'), ({ request }) => {
      const url = new URL(request.url);
      const limit = Math.min(Math.max(Number(url.searchParams.get('limit') ?? 100) || 100, 1), 500);
      return json(lineageDb.datasets(url.searchParams.get('search'), limit), 'lineage');
    }),

    http.get(route('/lineage/graph'), ({ request }) => {
      const url = new URL(request.url);
      const namespace = url.searchParams.get('namespace') ?? '';
      const name = url.searchParams.get('name') ?? '';
      if (!namespace || !name) return error(400, 'MISSING_PARAMETER', 'Missing parameter: namespace, name');
      const graph = lineageDb.graph(namespace, name);
      if (!graph)
        return error(404, 'LINEAGE_DATASET_NOT_FOUND', `Dataset ${namespace} ${name} has no lineage`);
      return json(graph, 'lineage');
    }),

    http.get(route('/jobs/:jobId/runs/:runId/lineage'), ({ params }) => {
      const runId = String(params['runId']);
      if (!db.run(runId)) return error(404, 'RUN_NOT_FOUND', `Run ${runId} doesn't exist`);
      return json(lineageDb.runEvents(runId), 'lineage');
    }),

    http.get(route('/jobs/:jobId/runs/:runId/quality'), ({ params }) => {
      const runId = String(params['runId']);
      const quality = db.run(runId) ? lineageDb.quality(runId) : undefined;
      if (!quality) return error(404, 'RUN_NOT_FOUND', `Run ${runId} doesn't exist`);
      return json(quality, 'quality');
    }),

    // --- catalog search --------------------------------------------------------------------
    http.get(route('/tables'), ({ request }) => {
      const url = new URL(request.url);
      const limit = Math.min(Math.max(Number(url.searchParams.get('limit') ?? 50) || 50, 1), 200);
      // Governance (2026-10-19): facets, columns, dropped tables: `catalog-db.ts`.
      return json(searchCatalog(searchParamsOf(url), limit), 'table');
    }),

    // --- per-step preview ------------------------------------------------------------------
    http.post(route('/jobs/:jobId/previews'), async ({ params, request }) => {
      const jobId = String(params['jobId']);
      const job = db.job(jobId);
      if (!job) return error(404, 'JOB_NOT_FOUND', `Job ${jobId} doesn't exist`);
      const definition = job.options?.['definition'] as { tasks?: { id?: string }[] } | undefined;
      if (job.options?.type !== 'lowcode' || !definition)
        return error(
          400,
          'PREVIEW_INVALID',
          'Preview invalid: only a low-code job with a definition can be previewed',
        );
      const body = (await request.json()) as { task?: unknown; limit?: unknown };
      const task = text(body.task);
      if (!task) return error(400, 'MISSING_PARAMETER', 'Missing parameter: task');
      if (!(definition.tasks ?? []).some((item) => item.id === task))
        return error(400, 'PREVIEW_INVALID', `Preview invalid: unknown task ${task}`);
      const limit = typeof body.limit === 'number' ? body.limit : 100;
      if (!Number.isInteger(limit) || limit < 1 || limit > 500)
        return error(400, 'PREVIEW_INVALID', 'Preview invalid: limit must be between 1 and 500');
      return json(previewDb.toContract(previewDb.create(jobId, task, limit, owner)), 'preview', 202);
    }),

    http.get(route('/jobs/:jobId/previews/:previewId'), ({ params }) => {
      const preview = previewDb.read(String(params['jobId']), String(params['previewId']));
      if (!preview)
        return error(404, 'PREVIEW_NOT_FOUND', `Preview ${String(params['previewId'])} doesn't exist`);
      return json(previewDb.toContract(preview), 'preview');
    }),
  ];
}
