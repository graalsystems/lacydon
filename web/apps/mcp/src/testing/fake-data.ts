// SPDX-License-Identifier: Apache-2.0
import { bearerUser, error, type FakeRequest, type FakeResponse } from './fake-api.ts';
import type { ExtraContext } from './fake-extra.ts';

/**
 * Routes of the fake `graal-api` for the tools of lot L07 (2026-10-10): data connections of a
 * project (`/projects/{id}/connections…`), catalog search (`GET /tables`), lineage
 * (`/lineage/…`, `/jobs/{id}/runs/{id}/lineage`), quality of a run and preview of a low-code step
 * (`/jobs/{id}/previews…`).
 *
 * Shapes: the schemas `DataConnection`, `ConnectionTestResult`, `ConnectionInspection`,
 * `LineageDataset`, `LineageGraph`, `RunQuality`, `TableSearchResult` and `LowCodePreview` of
 * `merged.yaml`; refusals: those of `DataConnectionHandler`, `LineageHandler` and
 * `LowCodePreviewManager` (404 `CONNECTION_NOT_FOUND`, 404 `LINEAGE_DATASET_NOT_FOUND`, 404
 * `RUN_NOT_FOUND` for a run without a report, 400 `PREVIEW_INVALID`, 400 `MISSING_PARAMETER`).
 *
 * Several responses **deliberately** carry sensitive values outside the contract (a database
 * password, a JDBC URL containing one, an OpenLineage URI with credentials): this is what
 * proves that the tools' projection returns only the contract fields, and that URI masking
 * holds.
 *
 * Loaded by `fake-extra.ts` (intentional import cycle, like `fake-extra.ts` ↔ `fake-api.ts`): nothing from
 * `fake-extra.ts` is read when this module loads, only its types.
 */

/** Values planted in the responses of this fake: none must come out of a tool. */
export const DATA_PLANTED = {
  connectionPassword: 'connection-password-must-not-leak',
  jdbcPassword: 'jdbc-password-must-not-leak',
  lineagePassword: 'lineage-uri-password-must-not-leak',
  inspectionPassword: 'driver-password-must-not-leak',
} as const;

type Route = {
  method: string;
  pattern: RegExp;
  operationId: string;
  handle: (request: FakeRequest, params: string[], context: ExtraContext) => FakeResponse;
};

type Connection = Record<string, unknown> & { id: string; name: string; type: string; project_id: string };
type Preview = Record<string, unknown> & { id: string; job_id: string; status: string; task_id: string };

const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const ok = (resource: string, body: unknown, status = 200): FakeResponse => ({
  status,
  headers: MEDIA(resource),
  body,
});

/** The only low-code job of the fake (the jobs of `fake-api.ts` are spark and python, and their number is fixed by the tests). */
export const LOWCODE_JOB = {
  id: 'job_lc01',
  name: 'filter-conso-grand-est',
  project_id: 'prj_conso',
  owner: 'usr_camille',
  options: {
    type: 'lowcode',
    mode: 'pandas',
    definition: {
      tasks: [
        { id: 'read', type: 'read', params: { connection: 'cnx_pg' } },
        {
          id: 'filter',
          type: 'filter',
          dependency: ['read'],
          params: { expression: "region == 'Grand Est'" },
        },
        {
          id: 'ecrire',
          type: 'write',
          dependency: ['filter'],
          params: { path: 's3://gold/grand-est.parquet' },
        },
      ],
    },
  },
};

/** The infrastructure of the "last run" of the low-code job: what the backend takes when nothing is requested. */
const LAST_RUN_INFRASTRUCTURE = 'inf_k3d';

type DataState = {
  connections: Connection[];
  /** Bodies received by `POST /projects/{id}/connections`, as is. */
  createdBodies: unknown[];
  /** Bodies received by `POST …/inspect`. */
  inspections: unknown[];
  previews: Preview[];
  /** Bodies received by `POST /jobs/{id}/previews`. */
  previewBodies: unknown[];
};

function seedData(): DataState {
  const created = '2026-10-09T08:00:00Z';
  return {
    connections: [
      {
        id: 'cnx_pg',
        name: 'pg-ventes',
        description: 'Sales database (read).',
        type: 'postgresql',
        project_id: 'prj_conso',
        host: 'pg.ventes.internal',
        port: 5432,
        database: 'ventes',
        schema: 'public',
        username: 'reader',
        secret_id: 'pg-ventes',
        ssl_mode: 'require',
        owner: 'usr_camille',
        created,
        updated: created,
        // Outside the contract, planted: the projection must leave them behind.
        password: DATA_PLANTED.connectionPassword,
        jdbc_url: `jdbc:postgresql://reader:${DATA_PLANTED.jdbcPassword}@pg.ventes.internal:5432/ventes`,
      },
      {
        id: 'cnx_sftp',
        name: 'partner-sftp',
        type: 'sftp',
        project_id: 'prj_conso',
        host: 'sftp.partner.example',
        port: 22,
        username: 'depot',
        secret_id: 'partner-sftp',
        host_key: `SHA256:${'A'.repeat(43)}`,
        path: '/exports',
        owner: 'usr_camille',
        created,
        updated: created,
      },
      {
        id: 'cnx_meteo',
        name: 'api-meteo',
        type: 'http',
        project_id: 'prj_meteo',
        base_url: 'https://api.meteo.example',
        auth_type: 'none',
        owner: 'usr_lea',
        created,
        updated: created,
      },
    ],
    createdBodies: [],
    inspections: [],
    previews: [],
    previewBodies: [],
  };
}

let data = seedData();

export function resetData(): void {
  data = seedData();
}

/** Test access to the state of these routes. */
export const fakeData = {
  connections: () => data.connections,
  createdBodies: () => data.createdBodies,
  inspections: () => data.inspections,
  previews: () => data.previews,
  previewBodies: () => data.previewBodies,
};

const RELATIONAL = new Set(['postgresql', 'mysql', 'mariadb', 'sqlserver', 'oracle']);
const TYPES = new Set([...RELATIONAL, 's3', 'sftp', 'http', 'hdfs', 'hive-metastore']);

function projectKnown(context: ExtraContext, projectId: string | undefined): boolean {
  return context.projects.some((project) => project['id'] === projectId);
}

const projectNotFound = (projectId: string | undefined) =>
  error(404, 'PROJECT_NOT_FOUND', `Project ${projectId} doesn't exist`);

function findConnection(projectId: string | undefined, connectionId: string | undefined) {
  return data.connections.find((item) => item.id === connectionId && item.project_id === projectId);
}

const connectionNotFound = (connectionId: string | undefined) =>
  error(404, 'CONNECTION_NOT_FOUND', `Connection ${connectionId} doesn't exist`);

/** `DataConnections.validate`, reduced to what the tests exercise. */
function invalidConnection(body: Record<string, unknown>): FakeResponse | undefined {
  const invalid = (message: string) => error(400, 'CONNECTION_INVALID', message);
  if (typeof body['name'] !== 'string' || !body['name']) return invalid('name is required');
  if (typeof body['type'] !== 'string' || !TYPES.has(body['type'])) return invalid('type is invalid');
  const type = body['type'];
  if (
    (RELATIONAL.has(type) || type === 'sftp' || type === 'hdfs' || type === 'hive-metastore') &&
    !body['host']
  )
    return invalid('host is required');
  if (type === 's3' && !body['bucket_id']) return invalid('bucket_id is required');
  if (type === 'http' && !body['base_url']) return invalid('base_url is required');
  return undefined;
}

/** Lineage of the fake: `prj_conso` reads Postgres, filters, writes to S3. */
const PG_NAMESPACE = 'postgres://pg.ventes.internal:5432';
const S3_NAMESPACE = 's3://gold';

const DATASETS = [
  {
    namespace: PG_NAMESPACE,
    name: 'ventes.public.orders',
    fields: [
      { name: 'region', type: 'text' },
      { name: 'amount', type: 'numeric' },
    ],
    last_seen: '2026-10-09T08:12:00Z',
    last_job_id: LOWCODE_JOB.id,
    last_run_id: 'run_lc01_0001',
    last_project_id: 'prj_conso',
    quality_status: 'passed',
  },
  {
    namespace: S3_NAMESPACE,
    name: 'grand-est.parquet',
    fields: [
      { name: 'region', type: 'string' },
      { name: 'amount', type: 'double' },
    ],
    last_seen: '2026-10-09T08:12:30Z',
    last_job_id: LOWCODE_JOB.id,
    last_run_id: 'run_lc01_0001',
    last_project_id: 'prj_conso',
    quality_status: 'warning',
  },
];

function graphOf(namespace: string, name: string) {
  const known = DATASETS.some((dataset) => dataset.namespace === namespace && dataset.name === name);
  if (!known) return undefined;
  const source = `${PG_NAMESPACE}/ventes.public.orders`;
  const target = `${S3_NAMESPACE}/grand-est.parquet`;
  return {
    nodes: [
      {
        id: source,
        kind: 'dataset',
        // A URI with credentials, planted: `get_lineage` must mask it.
        namespace: `postgres://etl:${DATA_PLANTED.lineagePassword}@pg.ventes.internal:5432`,
        name: 'ventes.public.orders',
        project_id: 'prj_conso',
        quality_status: 'passed',
      },
      { id: LOWCODE_JOB.id, kind: 'job', name: LOWCODE_JOB.name, project_id: 'prj_conso' },
      {
        id: target,
        kind: 'dataset',
        namespace: S3_NAMESPACE,
        name: 'grand-est.parquet',
        project_id: 'prj_conso',
        quality_status: 'warning',
      },
    ],
    edges: [
      { from: source, to: LOWCODE_JOB.id },
      { from: LOWCODE_JOB.id, to: target },
    ],
    columns: [
      {
        from_dataset: source,
        from_field: 'amount',
        to_dataset: target,
        to_field: 'amount',
        transformation: 'IDENTITY',
      },
    ],
  };
}

/** OpenLineage events of a run (free shape in the contract: `additionalProperties`). */
function runEvents(runId: string) {
  return [
    {
      eventType: 'START',
      eventTime: '2026-10-09T08:12:00Z',
      run: { runId },
      job: { namespace: 'graal', name: LOWCODE_JOB.name },
      inputs: [
        {
          namespace: `postgres://etl:${DATA_PLANTED.lineagePassword}@pg.ventes.internal:5432`,
          name: 'ventes.public.orders',
        },
      ],
      outputs: [],
    },
    {
      eventType: 'COMPLETE',
      eventTime: '2026-10-09T08:12:30Z',
      run: { runId },
      job: { namespace: 'graal', name: LOWCODE_JOB.name },
      inputs: [{ namespace: PG_NAMESPACE, name: 'ventes.public.orders' }],
      outputs: [{ namespace: S3_NAMESPACE, name: 'grand-est.parquet' }],
    },
  ];
}

/** Output of a finished preview: the rows of the step, bounded by `limit`. */
function previewResult(preview: Preview) {
  const limit = typeof preview['limit'] === 'number' ? preview['limit'] : 100;
  const rows = [
    ['Grand Est', 8123.5],
    ['Grand Est', 7990.25],
    ['Grand Est', 8301],
  ];
  return {
    task_id: preview.task_id,
    columns: [
      { name: 'region', type: 'object' },
      { name: 'amount', type: 'float64' },
    ],
    rows: rows.slice(0, limit),
    truncated: rows.length > limit,
  };
}

export const DATA_ROUTES: Route[] = [
  // --- data connections ------------------------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/connections$/,
    operationId: 'findConnections',
    handle: (_request, [projectId], context) =>
      projectKnown(context, projectId)
        ? ok(
            'connection',
            data.connections.filter((item) => item.project_id === projectId),
          )
        : projectNotFound(projectId),
  },
  {
    method: 'POST',
    pattern: /^\/projects\/([^/]+)\/connections$/,
    operationId: 'createConnection',
    handle: (request, [projectId], context) => {
      if (!projectKnown(context, projectId)) return projectNotFound(projectId);
      const body = (request.body ?? {}) as Record<string, unknown>;
      data.createdBodies.push(body);
      const refused = invalidConnection(body);
      if (refused) return refused;
      if (data.connections.some((item) => item.project_id === projectId && item.name === body['name'])) {
        return error(409, 'CONNECTION_ALREADY_EXISTS', `Connection ${String(body['name'])} already exists`);
      }
      const now = new Date().toISOString();
      const connection: Connection = {
        ...body,
        id: `cnx_${Math.random().toString(36).slice(2, 8)}`,
        name: String(body['name']),
        type: String(body['type']),
        project_id: projectId!,
        // The backend sets the owner from the token (`currentUser`), never from the body.
        owner: bearerUser(request.headers) ?? 'agent-mcp',
        created: now,
        updated: now,
      };
      data.connections.push(connection);
      return ok('connection', connection, 201);
    },
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/connections\/([^/]+)$/,
    operationId: 'findConnectionById',
    handle: (_request, [projectId, connectionId], context) => {
      if (!projectKnown(context, projectId)) return projectNotFound(projectId);
      const connection = findConnection(projectId, connectionId);
      return connection ? ok('connection', connection) : connectionNotFound(connectionId);
    },
  },
  {
    method: 'POST',
    pattern: /^\/projects\/([^/]+)\/connections\/([^/]+)\/test$/,
    operationId: 'testConnection',
    handle: (_request, [projectId, connectionId], context) => {
      if (!projectKnown(context, projectId)) return projectNotFound(projectId);
      const connection = findConnection(projectId, connectionId);
      if (!connection) return connectionNotFound(connectionId);
      if (connection.type === 'sftp') {
        return ok('connection-test', {
          ok: true,
          latency_ms: 41,
          message: 'Authenticated',
          server: 'OpenSSH_9.6',
          host_key: `SHA256:${'A'.repeat(43)}`,
        });
      }
      return ok('connection-test', {
        ok: true,
        latency_ms: 12,
        message: 'Connected',
        server: 'PostgreSQL 16.4',
        // Outside the contract, planted.
        driver_url: `jdbc:postgresql://reader:${DATA_PLANTED.jdbcPassword}@pg.ventes.internal:5432/ventes`,
      });
    },
  },
  {
    method: 'POST',
    pattern: /^\/projects\/([^/]+)\/connections\/([^/]+)\/inspect$/,
    operationId: 'inspectConnection',
    handle: (request, [projectId, connectionId], context) => {
      if (!projectKnown(context, projectId)) return projectNotFound(projectId);
      const connection = findConnection(projectId, connectionId);
      if (!connection) return connectionNotFound(connectionId);
      const body = (request.body ?? {}) as { object?: string; limit?: number };
      data.inspections.push(body);
      const limit = body.limit ?? 20;
      if (limit < 1 || limit > 100)
        return error(400, 'CONNECTION_INVALID', 'limit must be between 1 and 100');
      // Outside the contract, planted on every response.
      const leak = { driver_properties: { password: DATA_PLANTED.inspectionPassword } };
      if (!body.object) {
        return ok('connection-inspection', {
          objects: [
            { name: 'public.orders', kind: 'table' },
            { name: 'public.v_orders_2026', kind: 'view' },
          ],
          columns: [],
          rows: [],
          truncated: false,
          elapsed_ms: 18,
          ...leak,
        });
      }
      if (body.object !== 'public.orders') {
        return error(404, 'CONNECTION_OBJECT_NOT_FOUND', `Object ${body.object} doesn't exist`);
      }
      const rows = [
        ['Grand Est', 8123.5],
        ['Bretagne', 2210],
        ['Occitanie', 4120.75],
      ];
      return ok('connection-inspection', {
        object: body.object,
        format: 'table',
        objects: [],
        columns: [
          { name: 'region', type: 'text', nullable: false },
          { name: 'amount', type: 'numeric', nullable: true },
        ],
        rows: rows.slice(0, limit),
        truncated: rows.length > limit,
        elapsed_ms: 23,
        ...leak,
      });
    },
  },

  // --- lineage, quality (catalog search lives in `fake-catalog.ts`) ----------------------------------------------------------------------------
  {
    method: 'GET',
    pattern: /^\/lineage\/datasets$/,
    operationId: 'findLineageDatasets',
    handle: (request) => {
      const search = request.query.get('search')?.toLowerCase();
      const limit = Number(request.query.get('limit') ?? 100);
      const all = DATASETS.filter(
        (dataset) =>
          !search ||
          dataset.namespace.toLowerCase().includes(search) ||
          dataset.name.toLowerCase().includes(search) ||
          dataset.fields.some((field) => field.name.toLowerCase().includes(search)),
      );
      return ok('lineage', all.slice(0, limit));
    },
  },
  {
    method: 'GET',
    pattern: /^\/lineage\/graph$/,
    operationId: 'findLineageGraph',
    handle: (request) => {
      const namespace = request.query.get('namespace');
      const name = request.query.get('name');
      if (!namespace || !name)
        return error(400, 'MISSING_PARAMETER', 'Parameter namespace and name are mandatory');
      const graph = graphOf(namespace, name);
      return graph
        ? ok('lineage', graph)
        : error(
            404,
            'LINEAGE_DATASET_NOT_FOUND',
            `Dataset ${namespace} ${name} doesn't exist in the lineage`,
          );
    },
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/runs\/([^/]+)\/lineage$/,
    operationId: 'findRunLineage',
    handle: (_request, [jobId, runId], context) =>
      context.runs.some((run) => run.id === runId && run.job_id === jobId)
        ? ok('lineage', runEvents(runId!))
        : error(404, 'RUN_NOT_FOUND', `Run ${runId} of job ${jobId} doesn't exist`),
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/runs\/([^/]+)\/report$/,
    operationId: 'getRunReport',
    // Lot L4: served as `application/json` (`JobHandler#getRunReport`). The successful run of the python job
    // declares a report (produced by a script, not by dbt: the format is the platform's); the other
    // runs answer 200 with empty lists; an unknown run, 404 RUN_NOT_FOUND.
    handle: (_request, [jobId, runId], context) => {
      const run = context.runs.find((item) => item.id === runId && item.job_id === jobId);
      if (!run) return error(404, 'RUN_NOT_FOUND', `Run ${runId} of job ${jobId} doesn't exist`);
      const body =
        run.id === 'run_1a7e_3310'
          ? {
              run_id: runId,
              available: true,
              producer: 'extract',
              invocations: [{ command: 'extract', exit_code: 1, elapsed: 30.5, truncated: false }],
              steps: [
                {
                  id: 'source:a',
                  name: 'a',
                  kind: 'table',
                  status: 'loaded',
                  outcome: 'success',
                  duration_seconds: 9,
                  rows_affected: 120,
                },
                {
                  id: 'source:b',
                  name: 'b',
                  kind: 'table',
                  status: 'http_503',
                  outcome: 'failure',
                  duration_seconds: 2,
                  message: 'HTTP 503 from s3://key:secret@host/x',
                },
                {
                  id: 'check:a',
                  name: 'a_unique',
                  kind: 'test',
                  status: 'warn',
                  outcome: 'warning',
                  failures: 4,
                },
              ],
            }
          : { run_id: runId, available: false, invocations: [], steps: [] };
      return { status: 200, headers: { 'Content-Type': 'application/json' }, body };
    },
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/runs\/([^/]+)\/quality$/,
    operationId: 'findRunQuality',
    // Only the successful run of the python job has a report; the others answer 404 RUN_NOT_FOUND,
    // like `LineageHandler.findRunQuality` (the same code for "no report").
    handle: (_request, [jobId, runId], context) => {
      const run = context.runs.find((item) => item.id === runId && item.job_id === jobId);
      if (!run || run.id !== 'run_1a7e_3310') {
        return error(404, 'RUN_NOT_FOUND', `Run ${runId} of job ${jobId} doesn't exist`);
      }
      return ok('quality', {
        job_id: jobId,
        run_id: runId,
        project_id: run.project_id,
        status: 'warning',
        created: run.updated,
        report: {
          success: false,
          statistics: { evaluated_expectations: 3, successful_expectations: 2 },
          results: [
            {
              expectation: 'expect_column_values_to_not_be_null',
              column: 'eolien',
              success: false,
              unexpected_count: 3,
            },
          ],
        },
      });
    },
  },

  // --- preview of a low-code step -------------------------------------------------------------
  {
    method: 'GET',
    pattern: new RegExp(`^/jobs/(${LOWCODE_JOB.id})$`),
    operationId: 'findJobByJobId',
    handle: () => ok('job', LOWCODE_JOB),
  },
  {
    method: 'POST',
    pattern: /^\/jobs\/([^/]+)\/previews$/,
    operationId: 'createLowCodePreview',
    handle: (request, [jobId], context) => {
      const body = (request.body ?? {}) as { task?: string; limit?: number; infrastructure_id?: string };
      data.previewBodies.push(body);
      const job = jobId === LOWCODE_JOB.id ? LOWCODE_JOB : context.jobs.find((item) => item.id === jobId);
      if (!job) return error(404, 'JOB_NOT_FOUND', `Job ${jobId} doesn't exist`);
      if (job !== LOWCODE_JOB) {
        return error(400, 'PREVIEW_INVALID', 'only a low-code job with a definition can be previewed');
      }
      if (!body.task) return error(400, 'MISSING_PARAMETER', 'Parameter task is mandatory');
      if (!LOWCODE_JOB.options.definition.tasks.some((task) => task.id === body.task)) {
        return error(400, 'PREVIEW_INVALID', `no task ${body.task} in the definition`);
      }
      const limit = body.limit ?? 100;
      if (limit < 1 || limit > 500) return error(400, 'PREVIEW_INVALID', 'limit must be between 1 and 500');
      const now = new Date().toISOString();
      const preview: Preview = {
        id: `prv_${Math.random().toString(36).slice(2, 8)}`,
        job_id: jobId!,
        project_id: LOWCODE_JOB.project_id,
        task_id: body.task,
        run_id: `run_prv_${Math.random().toString(36).slice(2, 8)}`,
        status: 'running',
        owner: bearerUser(request.headers) ?? 'agent-mcp',
        infrastructure_id: body.infrastructure_id ?? LAST_RUN_INFRASTRUCTURE,
        limit,
        created: now,
        updated: now,
      };
      data.previews.push(preview);
      const { infrastructure_id: _infrastructure, limit: _limit, ...shown } = preview;
      return ok('preview', shown, 202);
    },
  },
  {
    method: 'GET',
    pattern: /^\/jobs\/([^/]+)\/previews\/([^/]+)$/,
    operationId: 'findLowCodePreview',
    handle: (_request, [jobId, previewId]) => {
      const preview = data.previews.find((item) => item.id === previewId && item.job_id === jobId);
      if (!preview) return error(404, 'PREVIEW_NOT_FOUND', `Preview ${previewId} doesn't exist`);
      // The fake has no clock: the preview is finished at the first read.
      if (preview.status === 'running') {
        preview.status = 'complete';
        preview['result'] = previewResult(preview);
        preview['updated'] = new Date().toISOString();
      }
      const { infrastructure_id: _infrastructure, limit: _limit, ...shown } = preview;
      return ok('preview', shown);
    },
  },
];
