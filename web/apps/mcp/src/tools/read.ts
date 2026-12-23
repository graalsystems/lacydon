// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { endpointReadTools } from './endpoints.ts';
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { catalogKey, catalogReadTools, resolveOperations, scrubCatalog, withCatalogKeys } from './catalog.ts';
import { connectionReadTools } from './connections.ts';
import { deviceReadTools } from './devices.ts';
import { dataReadTools } from './read-data.ts';
import { lineageReadTools } from './lineage.ts';
import { lowcodeReadTools } from './lowcode.ts';
import { searchReadTools } from './search.ts';
import { orchestrationReadTools } from './orchestration.ts';
import { sqlReadTools } from './sql.ts';
import { usageReadTools } from './usage.ts';
import { billingReadTools } from './read-billing.ts';
import { kerberosReadTools } from './kerberos.ts';
import { datastoreReadTools } from './datastores.ts';
import { platformReadTools, USAGE_FORBIDDEN_HINT } from './read-platform.ts';
import { workloadReadTools } from './read-workloads.ts';
import { workflowReadTools } from './workflows.ts';
import {
  id,
  isoDate,
  items,
  pageShape,
  pageQuery,
  period,
  projectScope,
  withForbiddenHint,
} from './shared.ts';
import { assertProjectAllowed, defineTool } from './types.ts';
import { mlSessionReadTools } from './ml-sessions.ts';
import { aiReadTools } from './ai.ts';
import { agentReadTools } from './agents.ts';

/**
 * The read tools (`search` removed by ADR 0026). Each one cites the contract operation it calls;
 * `test/contract.test.ts` checks that each (method, path, operationId) triple does exist in
 * `backend/protocol/src/main/resources/merged.yaml`, and that none lands on an operation that
 * the backend does not serve (501 through the contract fallback).
 *
 * This file carries the 8 original tools (ADR 0012, minus `search`: ADR 0026); the others live by domain in
 * `read-workloads.ts`, `read-data.ts` and `read-platform.ts` (ADR 0022). The list exported at the end
 * of the file is THE list.
 */

export const listProjects = defineTool({
  name: 'list_projects',
  title: 'List projects',
  description:
    'List the projects of the tenant. A project is the unit of access rights, quotas and costs: almost every ' +
    'other tool starts from a project id returned here.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/projects', operationId: 'findProjects' }],
  async run(context) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/projects',
      accept: MEDIA.project,
    });
    const page = items<{ id?: string }>(data);
    // When the Application is limited to a project, we only show that one.
    const scoped = context.tenant.projectId
      ? page.items.filter((project) => project.id === context.tenant.projectId)
      : page.items;
    return {
      tenant: context.tenant.tenant,
      ...(context.tenant.projectId ? { restricted_to_project: context.tenant.projectId } : {}),
      total: scoped.length,
      projects: scoped,
    };
  },
});

export const listJobs = defineTool({
  name: 'list_jobs',
  title: 'List jobs',
  description:
    'List the jobs of a project (or of the whole tenant when `project_id` is omitted). Paginated with the ' +
    "contract's `page` / `size`.",
  readOnly: true,
  inputShape: {
    project_id: id('Project to filter on. Omitted: the whole tenant.').optional(),
    type: z
      .enum(['python', 'spark', 'bash', 'lowcode'])
      .optional()
      .describe('Job type. The four runtimes of the v1 scope.'),
    ...pageShape,
  },
  operations: [
    {
      method: 'GET',
      path: '/projects/{projectId}/jobs',
      operationId: 'findJobsByProjectId',
      when: 'project_id given',
    },
    { method: 'GET', path: '/jobs', operationId: 'findJobs', when: 'project_id omitted' },
  ],
  async run(context, args) {
    const query = { ...(args.type ? { type: args.type } : {}), ...pageQuery(args) };
    if (args.project_id) assertProjectAllowed(context.tenant, args.project_id);
    const path = args.project_id ? `/projects/${encodeURIComponent(args.project_id)}/jobs` : '/jobs';
    const { data } = await context.api.call<unknown>({ method: 'GET', path, query, accept: MEDIA.job });
    const page = items<unknown>(data);
    return {
      ...(args.project_id ? { project_id: args.project_id } : {}),
      total: page.total,
      page: page.page,
      size: page.size,
      pages: page.pages,
      jobs: page.items,
    };
  },
});

export const getJob = defineTool({
  name: 'get_job',
  title: 'Get a job',
  description:
    'Full definition of a job: runtime options, schedule, libraries, names of the secrets it mounts. With ' +
    '`include_stats`, also the run counters (total, completed, failed, running).',
  readOnly: true,
  inputShape: {
    job_id: id('Job id.'),
    include_stats: z.boolean().optional().describe('Also return run statistics (one more call).'),
  },
  operations: [
    { method: 'GET', path: '/jobs/{jobId}', operationId: 'findJobByJobId' },
    { method: 'GET', path: '/jobs/{jobId}/stats', operationId: 'getStatsByJobId', when: 'include_stats' },
  ],
  async run(context, args) {
    const path = `/jobs/${encodeURIComponent(args.job_id)}`;
    const { data } = await context.api.call<unknown>({ method: 'GET', path, accept: MEDIA.job });
    if (!args.include_stats) return { job: data };
    const { data: stats } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/stats`,
      accept: MEDIA.stats,
    });
    return { job: data, stats };
  },
});

export const getRun = defineTool({
  name: 'get_run',
  title: 'Get a job run',
  description:
    'State of a job execution: status, initiator, timestamps. Without `run_id`, returns the latest run of the ' +
    'job — use it right after `run_job`. With `include_events`, also the lifecycle events of the run. A failed ' +
    'run with a named reason also returns `failure` (`reason`, `message`; `DEADLINE_EXCEEDED` = stopped at its ' +
    'maximum duration, with `max_duration_seconds`, not a failure of its code); no `failure` = no named reason.',
  readOnly: true,
  inputShape: {
    job_id: id('Job id.'),
    run_id: id('Run id. Omitted: the most recent run of the job.').optional(),
    include_events: z.boolean().optional().describe('Also return the run events (requires `run_id`).'),
  },
  operations: [
    {
      method: 'GET',
      path: '/jobs/{jobId}/runs/{runId}',
      operationId: 'findRunByJobIdAndRunId',
      when: 'run_id given',
    },
    { method: 'GET', path: '/jobs/{jobId}/runs', operationId: 'findRunsByJobId', when: 'run_id omitted' },
    {
      method: 'GET',
      path: '/jobs/{jobId}/runs/{runId}/events',
      operationId: 'findEventsByJobIdAndRunId',
      when: 'include_events',
    },
  ],
  async run(context, args) {
    const job = encodeURIComponent(args.job_id);
    if (args.include_events && !args.run_id) throw new TypeError('`include_events` requires `run_id`.');
    if (args.run_id) {
      const path = `/jobs/${job}/runs/${encodeURIComponent(args.run_id)}`;
      const { data } = await context.api.call<unknown>({ method: 'GET', path, accept: MEDIA.jobrun });
      if (!args.include_events) return { run: data, ...failureOf(data) };
      const { data: events } = await context.api.call<unknown>({
        method: 'GET',
        path: `${path}/events`,
        accept: MEDIA.event,
      });
      return { run: data, ...failureOf(data), events: items<unknown>(events).items };
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `/jobs/${job}/runs`,
      accept: MEDIA.jobrun,
    });
    const page = items<{ created?: string }>(data);
    const latest = [...page.items].sort((a, b) => String(b.created).localeCompare(String(a.created)))[0];
    return { total_runs: page.total, run: latest ?? null, ...failureOf(latest) };
  },
});

/**
 * #1048: the NAMED reason of a failed run (`metadata.failure` set by graal-api from the `failed` event),
 * moved to the top of the `get_run` response: an agent tells "cut at maximum duration" apart from a failure of
 * its code.
 */
function failureOf(run: unknown): { failure?: Record<string, unknown> } {
  if (typeof run !== 'object' || run === null) return {};
  const metadata = (run as { metadata?: unknown }).metadata;
  if (typeof metadata !== 'object' || metadata === null) return {};
  const failure = (metadata as { failure?: unknown }).failure;
  return typeof failure === 'object' && failure !== null && !Array.isArray(failure)
    ? { failure: failure as Record<string, unknown> }
    : {};
}

/** After a first line, this quiet period ends the wait: the agent reads without waiting for the deadline. */
const LOGS_QUIET_MS = 2_000;

export const getRunLogs = defineTool({
  name: 'get_run_logs',
  title: 'Get job run logs',
  description:
    'Log of a job execution. Incremental: pass the previous `next_cursor` as `cursor` to receive only the new ' +
    'lines. Keeps the LAST `limit` lines when more are available. To FOLLOW a running job, set `wait_seconds` ' +
    '(e.g. 30): the call waits for new lines (live stream) and returns as soon as some arrived and the log went ' +
    'quiet, or the run ended (`ended: true`, with its final `status`). Loop with `next_cursor` until `ended` — ' +
    'no need to poll get_run.',
  readOnly: true,
  inputShape: {
    job_id: id('Job id.'),
    run_id: id('Run id.'),
    cursor: z.string().max(4096).optional().describe('Cursor returned by a previous call.'),
    limit: z
      .number()
      .int()
      .min(1)
      .max(2000)
      .optional()
      .describe('Maximum number of lines returned (default 200).'),
    wait_seconds: z
      .number()
      .int()
      .min(0)
      .max(50)
      .optional()
      .describe('Wait up to this many seconds for new lines or the end of the run (default 0: answer now).'),
  },
  operations: [
    { method: 'GET', path: '/jobs/{jobId}/runs/{runId}/logs', operationId: 'getLogs' },
    { method: 'GET', path: '/jobs/{jobId}/runs/{runId}/logs/stream', operationId: 'streamLogs' },
  ],
  async run(context, args) {
    const base = `/jobs/${encodeURIComponent(args.job_id)}/runs/${encodeURIComponent(args.run_id)}/logs`;
    const limit = args.limit ?? 200;
    const shape = (
      entries: unknown[],
      nextCursor: string | null | undefined,
      extra: Record<string, unknown>,
    ) => {
      const truncated = entries.length > limit;
      return {
        job_id: args.job_id,
        run_id: args.run_id,
        // The contract carries the log pagination in the X-Cursor header (the LogViewer reads it too).
        next_cursor: nextCursor ?? null,
        returned: Math.min(entries.length, limit),
        total_available: entries.length,
        truncated,
        entries: truncated ? entries.slice(-limit) : entries,
        ...extra,
      };
    };

    const read = async () => {
      const { data, response } = await context.api.call<unknown>({
        method: 'GET',
        path: base,
        query: args.cursor === undefined ? {} : { cursor: args.cursor },
        accept: MEDIA.log,
      });
      return shape(items<unknown>(data).items, response.headers.get('X-Cursor'), {});
    };

    const wait = args.wait_seconds ?? 0;
    if (wait === 0) return read();

    // Follow: the run's SSE stream, read until `end`, the deadline, or a quiet period after the first lines.
    const started = Date.now();
    const deadline = started + wait * 1000;
    const entries: unknown[] = [];
    let cursor = args.cursor;
    let status: string | undefined;
    let ended = false;
    try {
      while (!ended && Date.now() < deadline) {
        const controller = new AbortController();
        const remaining = Math.max(0, deadline - Date.now());
        let timer = setTimeout(() => controller.abort(), remaining);
        const quiet = () => {
          clearTimeout(timer);
          timer = setTimeout(
            () => controller.abort(),
            Math.min(LOGS_QUIET_MS, Math.max(0, deadline - Date.now())),
          );
        };
        try {
          await context.api.stream(`${base}/stream`, {
            signal: controller.signal,
            lastEventId: cursor,
            onMessage: (message) => {
              if (message.event === 'end') {
                ended = true;
                status = (JSON.parse(message.data) as { status?: string }).status ?? status;
                return true;
              }
              if (message.event === 'status') {
                status = (JSON.parse(message.data) as { status?: string }).status ?? status;
                return false;
              }
              if (message.event !== 'log') return false;
              const batch = JSON.parse(message.data) as unknown;
              if (Array.isArray(batch)) entries.push(...(batch as unknown[]));
              if (message.id) cursor = message.id;
              quiet();
              return false;
            },
          });
        } catch (error) {
          if (!controller.signal.aborted) throw error;
        } finally {
          clearTimeout(timer);
        }
        // Quiet after some lines: we hand back control without waiting for the deadline.
        if (entries.length > 0 || controller.signal.aborted) break;
        // Closed without `end` or a line (relay, maximum duration): we reopen, briefly spaced.
        await new Promise((resolve) => setTimeout(resolve, 500));
      }
    } catch (error) {
      // Stream unavailable (429 saturated, 501 disabled, old server): a plain read by cursor.
      if (error instanceof ApiError && [404, 403, 400].includes(error.status)) throw error;
      if (entries.length === 0) return { ...(await read()), streamed: false };
    }
    return shape(entries, cursor ?? null, { status: status ?? null, ended, waited_ms: Date.now() - started });
  },
});

export const listCatalog = defineTool({
  name: 'list_catalog',
  title: 'Browse the data catalog',
  description:
    'Browse the data catalog level by level: layers → databases → tables → fields. No argument: the layers; ' +
    'with `layer`: its databases; then `database`: its tables; then `table`: its fields. Each level is designated ' +
    'by its `id`, its `technical_name` or its displayed `name` (a displayed name is resolved when unique). ' +
    'To find a table by name, tag or column, prefer `search_catalog`; for everything about one table (columns, ' +
    'qualified_name for query_sql), `get_table`.',
  readOnly: true,
  inputShape: {
    layer: catalogKey(
      'Layer: `id`, `technical_name` or displayed name, as `list_catalog` lists them.',
    ).optional(),
    database: catalogKey('Database: `id`, `technical_name` or displayed name.').optional(),
    table: catalogKey('Table: `id`, `technical_name` or displayed name.').optional(),
  },
  operations: [
    { method: 'GET', path: '/layers', operationId: 'findLayers', when: 'no argument' },
    {
      method: 'GET',
      path: '/layers/{layer_name}/databases',
      operationId: 'findDatabases',
      when: 'layer only',
    },
    {
      method: 'GET',
      path: '/layers/{layer_name}/databases/{database_name}/tables',
      operationId: 'findTables1',
      when: 'layer + database',
    },
    {
      method: 'GET',
      path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}/fields',
      operationId: 'findFields',
      when: 'layer + database + table',
    },
    // On 404: reread the levels to accept a displayed name (same operations, no other effect).
    ...resolveOperations('table'),
  ],
  async run(context, args) {
    if (args.table && !(args.layer && args.database)) {
      throw new TypeError('`table` requires `layer` and `database`.');
    }
    if (args.database && !args.layer) throw new TypeError('`database` requires `layer`.');

    if (!args.layer) {
      const { data } = await context.api.call<unknown>({
        method: 'GET',
        path: '/layers',
        accept: MEDIA.layer,
      });
      const page = items<unknown>(data);
      return { level: 'layers', total: page.total, layers: scrubCatalog(page.items) };
    }

    const level = args.table ? 'fields' : args.database ? 'tables' : 'databases';
    const found = await withCatalogKeys(context, { ...args, layer: args.layer }, (keys) => {
      const layer = encodeURIComponent(keys.layer);
      const database = encodeURIComponent(keys.database ?? '');
      const table = encodeURIComponent(keys.table ?? '');
      const [path, accept] =
        level === 'fields'
          ? [`/layers/${layer}/databases/${database}/tables/${table}/fields`, MEDIA.field]
          : level === 'tables'
            ? [`/layers/${layer}/databases/${database}/tables`, MEDIA.table]
            : [`/layers/${layer}/databases`, MEDIA.database];
      return context.api.call<unknown>({ method: 'GET', path, accept });
    });
    const page = items<unknown>(found.result.data);
    return {
      level,
      ...(found.resolved_from ? { resolved: found.keys, resolved_from: found.resolved_from } : {}),
      total: page.total,
      // A table carries `uri`, `public_uri`, `properties`, `metadata`: masked as in get_table.
      [level]: scrubCatalog(page.items),
    };
  },
});

export const listBucketFiles = defineTool({
  name: 'list_bucket_files',
  title: 'List bucket files',
  description:
    'Without `bucket_id`, list the buckets of the tenant. With it, list one directory level of the bucket ' +
    '(files and sub-directories). Read a file with `read_bucket_file`.',
  readOnly: true,
  inputShape: {
    bucket_id: id('Bucket id.').optional(),
    path: z.string().max(1024).optional().describe('Directory inside the bucket. Default: the root (`/`).'),
  },
  operations: [
    { method: 'GET', path: '/buckets', operationId: 'findBuckets', when: 'bucket_id omitted' },
    {
      method: 'GET',
      path: '/buckets/{bucketId}/data',
      operationId: 'getDataFiles',
      when: 'bucket_id given',
    },
  ],
  async run(context, args) {
    if (!args.bucket_id) {
      const { data } = await context.api.call<unknown>({
        method: 'GET',
        path: '/buckets',
        accept: MEDIA.bucket,
      });
      const page = items<unknown>(data);
      return { level: 'buckets', total: page.total, buckets: page.items };
    }
    const path = args.path ?? '/';
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `/buckets/${encodeURIComponent(args.bucket_id)}/data`,
      // `path` is mandatory on this contract operation.
      query: { path },
      accept: MEDIA.file,
    });
    const page = items<unknown>(data);
    return { level: 'files', bucket_id: args.bucket_id, path, total: page.total, files: page.items };
  },
});

export const getCosts = defineTool({
  name: 'get_costs',
  title: 'Get costs',
  description:
    'Costs of the tenant (or of one project) over a period. The amount of the period is `amount`, in the ' +
    'currency `currency` (e.g. `0.0084` `EUR`); `costs` carries the raw API answer (`period`/`cumulative` series, ' +
    '`by_type` breakdown when computed). Rights are per project, and so are costs; `get_costs_by_project` ' +
    'ranks every project at once.',
  readOnly: true,
  inputShape: {
    from: isoDate('Start of the period, ISO 8601 (e.g. 2026-09-01T00:00:00Z).').optional(),
    to: isoDate('End of the period, ISO 8601.').optional(),
    for: id('Scope: a project id. Omitted: the whole tenant.').optional(),
  },
  operations: [{ method: 'GET', path: '/costs', operationId: 'getCosts' }],
  async run(context, args) {
    if (args.for) assertProjectAllowed(context.tenant, args.for);
    const { data } = await withForbiddenHint(
      context.api.call<unknown>({
        method: 'GET',
        path: '/costs',
        query: { ...period(args), ...projectScope(args.for) },
        accept: MEDIA.costs,
      }),
      USAGE_FORBIDDEN_HINT,
    );
    // The amount comes out as `amount` + `currency` (the `MonetaryAmount` of `CostStats.total`, unfolded by
    // `CostStatsMixin`) — and not as `total: number` as `merged.yaml` writes it: measured on
    // 2026-09-28 on the real graal-api. We read what the API returns, without guessing.
    const stats = (data ?? {}) as { amount?: unknown; currency?: unknown };
    return {
      scope: args.for ?? context.tenant.tenant,
      amount: typeof stats.amount === 'number' ? stats.amount : null,
      currency: typeof stats.currency === 'string' ? stats.currency : null,
      costs: data,
    };
  },
});

/** The 8 original read tools (ADR 0012 minus `search`, ADR 0026), in their historical order. */
export const coreReadTools = [
  listProjects,
  listJobs,
  getJob,
  getRun,
  getRunLogs,
  listCatalog,
  listBucketFiles,
  getCosts,
];

export const readTools = [
  ...coreReadTools,
  ...workloadReadTools,
  ...dataReadTools,
  ...platformReadTools,
  ...lowcodeReadTools,
  ...sqlReadTools,
  ...searchReadTools,
  ...usageReadTools,
  ...endpointReadTools,
  ...mlSessionReadTools,
  // Lot L01 (2026-10-10): invoices, transactions, payment methods, provider — read-only.
  ...billingReadTools,
  ...orchestrationReadTools,
  // ADR 0080 §7: LLM gateway, RAG, assistants, drift, agent governance, built-in agents.
  ...aiReadTools,
  ...agentReadTools,
  // Lot L07 (2026-10-10): data connections, search, lineage, quality, preview.
  ...connectionReadTools,
  ...lineageReadTools,
  // ADR 0085 (lot E5, 2026-10-19): edge devices — list, read; enrollment stays human.
  ...deviceReadTools,
  // Catalog governance layer (contract 929e8437, 2026-10-19): faceted search, full table
  // record, preview, statistics, history, glossary.
  ...catalogReadTools,
  // ADR 0102 (2026-11-03): validate a workflow definition, without writing.
  ...workflowReadTools,
  // ADR 0114 (KG2e, 2026-11-09): the managed Kerberos KDC and workstation configuration; NEVER any certificate issuance.
  ...kerberosReadTools,
  // ADR 0120 (lot 5, 2026-11-14): non-SQL managed data stores and effective engine policy, read-only.
  ...datastoreReadTools,
];
