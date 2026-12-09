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
 * Les outils de lecture (`search` retiré par l'ADR 0026). Chacun cite l'opération du contrat qu'il appelle ; `test/contract.test.ts`
 * vérifie que chaque couple (méthode, chemin, operationId) existe bien dans
 * `backend/protocol/src/main/resources/merged.yaml`, et qu'aucun ne tombe sur une opération que
 * le backend ne sert pas (501 par le repli du contrat).
 *
 * Ce fichier porte les 8 outils d'origine (ADR 0012, moins `search` : ADR 0026) ; les autres vivent par domaine dans
 * `read-workloads.ts`, `read-data.ts` et `read-platform.ts` (ADR 0022). La liste exportée en fin
 * de fichier est LA liste.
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
    // Quand l'Application est limitée à un projet, on ne montre que celui-là.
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
      when: 'project_id fourni',
    },
    { method: 'GET', path: '/jobs', operationId: 'findJobs', when: 'project_id omis' },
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
      when: 'run_id fourni',
    },
    { method: 'GET', path: '/jobs/{jobId}/runs', operationId: 'findRunsByJobId', when: 'run_id omis' },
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
 * #1048 : la raison NOMMÉE d'un run en échec (`metadata.failure` posé par graal-api depuis l'événement `failed`),
 * remontée en tête de la réponse de `get_run` : un agent distingue « coupé à la durée max » d'un échec de son code.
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

/** Après une première ligne, ce calme met fin à l'attente : l'agent lit sans attendre l'échéance. */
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
        // Le contrat porte la pagination du journal dans l'en-tête X-Cursor (le LogViewer le lit aussi).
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

    // Suivi : le flux SSE du run, lu jusqu'à `end`, l'échéance, ou un calme après les premières lignes.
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
        // Calme après des lignes : on rend la main sans attendre l'échéance.
        if (entries.length > 0 || controller.signal.aborted) break;
        // Fermé sans `end` ni ligne (relais, durée maximale) : on rouvre, brièvement espacé.
        await new Promise((resolve) => setTimeout(resolve, 500));
      }
    } catch (error) {
      // Flux indisponible (429 saturé, 501 coupé, ancien serveur) : une lecture simple par curseur.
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
    { method: 'GET', path: '/layers', operationId: 'findLayers', when: 'aucun argument' },
    {
      method: 'GET',
      path: '/layers/{layer_name}/databases',
      operationId: 'findDatabases',
      when: 'layer seul',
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
    // Sur 404 : relire les niveaux pour accepter un nom affiché (mêmes opérations, sans autre effet).
    ...resolveOperations('table'),
  ],
  async run(context, args) {
    if (args.table && !(args.layer && args.database)) {
      throw new TypeError('`table` exige `layer` et `database`.');
    }
    if (args.database && !args.layer) throw new TypeError('`database` exige `layer`.');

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
      // Une table porte `uri`, `public_uri`, `properties`, `metadata` : masqués comme dans get_table.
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
    { method: 'GET', path: '/buckets', operationId: 'findBuckets', when: 'bucket_id omis' },
    {
      method: 'GET',
      path: '/buckets/{bucketId}/data',
      operationId: 'getDataFiles',
      when: 'bucket_id fourni',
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
      // `path` est obligatoire sur cette opération du contrat.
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
    // Le montant sort en `amount` + `currency` (le `MonetaryAmount` de `CostStats.total`, déplié par
    // `CostStatsMixin`) — et non en `total: number` comme l'écrit `merged.yaml` : mesuré le
    // 2026-09-28 sur le vrai graal-api. On lit ce que l'API rend, sans deviner.
    const stats = (data ?? {}) as { amount?: unknown; currency?: unknown };
    return {
      scope: args.for ?? context.tenant.tenant,
      amount: typeof stats.amount === 'number' ? stats.amount : null,
      currency: typeof stats.currency === 'string' ? stats.currency : null,
      costs: data,
    };
  },
});

/** Les 8 outils de lecture d'origine (ADR 0012 moins `search`, ADR 0026), dans leur ordre historique. */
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
  // Lot L01 (2026-10-10) : factures, transactions, moyens de paiement, fournisseur — lecture seule.
  ...billingReadTools,
  ...orchestrationReadTools,
  // ADR 0080 §7 : passerelle LLM, RAG, assistants, dérive, gouvernance des agents, agents intégrés.
  ...aiReadTools,
  ...agentReadTools,
  // Lot L07 (2026-10-10) : connexions de données, recherche, lignage, qualité, aperçu.
  ...connectionReadTools,
  ...lineageReadTools,
  // ADR 0085 (lot E5, 2026-10-19) : devices edge — lister, lire ; l'enrôlement reste humain.
  ...deviceReadTools,
  // Couche de gouvernance du catalogue (contrat 929e8437, 2026-10-19) : recherche à facettes, fiche de
  // table complète, aperçu, statistiques, historique, glossaire.
  ...catalogReadTools,
  // ADR 0102 (2026-11-03) : valider une définition de workflow, sans écriture.
  ...workflowReadTools,
  // ADR 0114 (KG2e, 2026-11-09) : le KDC Kerberos géré et la configuration du poste ; JAMAIS d'émission de certificat.
  ...kerberosReadTools,
  // ADR 0120 (lot 5, 2026-11-14) : magasins gérés non SQL et politique effective des moteurs, en lecture.
  ...datastoreReadTools,
];
