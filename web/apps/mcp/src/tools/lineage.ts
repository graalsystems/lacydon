// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { PreconditionError } from '../api/errors.ts';
import { MEDIA } from '../api/media.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool } from './types.ts';
import { id, items, notification, NOTIFY_OPERATIONS, pick, tail, withNotFoundHint } from './shared.ts';

/**
 * Recherche dans le catalogue, lignage OpenLineage, rapport de qualité d'un run et aperçu d'une
 * étape low-code (lot L07, 2026-10-10 ; F5.3, F5.5, F2.5, F2.4).
 *
 * Cinq lectures (`list_lineage_datasets`, `get_lineage`, `get_run_lineage`, `get_run_quality`,
 * `get_preview` ; `search_catalog` vit dans `catalog.ts` depuis le 2026-10-19) et une écriture : `preview_lowcode_step` LANCE un run éphémère
 * (le DAG du job réduit à l'étape et à ses ancêtres, plus une tâche qui imprime au plus `limit`
 * lignes). C'est un run comme un autre côté plateforme — droit `/run/create`, quotas, secrets du
 * projet —, donc une écriture : garde de projet avant le réseau, notification « Agent » après.
 * Le job lui-même n'est pas modifié.
 *
 * Les espaces de noms OpenLineage sont des URI (`postgres://hôte:5432`, `s3://bucket`) : une URI qui
 * porterait des identifiants (`postgres://user:motdepasse@hôte`) aurait sa partie secrète masquée
 * avant de sortir (`scrubUriCredentials`), en plus du filet `redactSecrets` qui ne voit que les NOMS
 * de clés.
 */

/**
 * `schéma://utilisateur:motdepasse@` → `schéma://utilisateur:[redacted]@`, dans toute chaîne. Le mot de
 * passe peut contenir `/` ou `:` (clés secrètes S3/MinIO : revue du 2026-10-19) : tout ce qui suit le
 * premier `:` de l'utilisateur jusqu'au `@` est masqué — quitte à masquer trop, jamais trop peu.
 */
const URI_CREDENTIALS = /\b([a-z][a-z0-9+.-]*:\/\/)([^\s/@:]+):([^\s@]+)@/gi;

/** Paramètres d'une URL signée (S3 présignée, SAS Azure, jeton en clair) : la valeur est masquée. */
const SIGNED_PARAMS =
  /([?&](?:X-Amz-(?:Credential|Signature|Security-Token)|sig|signature|token|access_token)=)[^&\s#"]+/gi;

export function scrubUriCredentials(value: unknown, depth = 0): unknown {
  if (typeof value === 'string')
    return value.replace(URI_CREDENTIALS, '$1$2:[redacted]@').replace(SIGNED_PARAMS, '$1[redacted]');
  if (depth > 32 || value === null || typeof value !== 'object') return value;
  if (Array.isArray(value)) return value.map((item) => scrubUriCredentials(item, depth + 1));
  return Object.fromEntries(
    Object.entries(value as Record<string, unknown>).map(([key, inner]) => [
      key,
      scrubUriCredentials(inner, depth + 1),
    ]),
  );
}

/** Texte libre envoyé en paramètre de requête : borné, sans caractère de contrôle. */
const text = (what: string, max: number) =>
  z
    .string()
    .min(1)
    .max(max)
    // eslint-disable-next-line no-control-regex -- c'est précisément ce qu'on refuse
    .refine((value) => !/[\u0000-\u001f]/.test(value), `${what} must not contain control characters`)
    .describe(what);

const runPath = (jobId: string, runId: string) =>
  `/jobs/${encodeURIComponent(jobId)}/runs/${encodeURIComponent(runId)}`;

const runShape = { job_id: id('Job id.'), run_id: id('Run id (see `list_runs` or `get_run`).') };

export const listLineageDatasets = defineTool({
  name: 'list_lineage_datasets',
  title: 'List lineage datasets',
  description:
    'Datasets that job runs read or wrote, from the OpenLineage events of the runs: namespace and name (the key ' +
    'of `get_lineage`), fields, last run that touched it and its data quality status. Filter with `search` ' +
    '(substring of the namespace, name or a field).',
  readOnly: true,
  inputShape: {
    search: text('Substring of the namespace, name or a field.', 200).optional(),
    limit: z
      .number()
      .int()
      .min(1)
      .max(500)
      .optional()
      .describe('At most this many datasets (1-500, default 100).'),
  },
  operations: [{ method: 'GET', path: '/lineage/datasets', operationId: 'findLineageDatasets' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/lineage/datasets',
      query: {
        ...(args.search === undefined ? {} : { search: args.search }),
        ...(args.limit === undefined ? {} : { limit: args.limit }),
      },
      accept: MEDIA.lineage,
    });
    const datasets = items<unknown>(data).items.map((dataset) =>
      scrubUriCredentials(
        pick(dataset, [
          'namespace',
          'name',
          'fields',
          'last_seen',
          'last_job_id',
          'last_run_id',
          'last_project_id',
          'quality_status',
        ]),
      ),
    );
    return { total: datasets.length, datasets };
  },
});

type Graph = { nodes?: unknown[]; edges?: unknown[]; columns?: unknown[] };

export const getLineage = defineTool({
  name: 'get_lineage',
  title: 'Get the lineage of a dataset',
  description:
    'Lineage graph around one dataset (find it with `list_lineage_datasets`): upstream and downstream datasets ' +
    'and the jobs between them, `depth` job hops in both directions (1-5, default 2), plus column-level edges ' +
    '(which source field feeds which target field, and how). A dataset no run ever touched answers not_found.',
  readOnly: true,
  inputShape: {
    namespace: text(
      'OpenLineage namespace of the dataset, e.g. s3://energie-demo or postgres://host:5432.',
      1024,
    ),
    name: text('OpenLineage name of the dataset, e.g. gold/conso_temp_daily or public.ventes.', 1024),
    depth: z
      .number()
      .int()
      .min(1)
      .max(5)
      .optional()
      .describe('Job hops in both directions (1-5, default 2).'),
  },
  operations: [{ method: 'GET', path: '/lineage/graph', operationId: 'findLineageGraph' }],
  async run(context, args) {
    const { data } = await withNotFoundHint(
      context.api.call<Graph>({
        method: 'GET',
        path: '/lineage/graph',
        query: {
          namespace: args.namespace,
          name: args.name,
          ...(args.depth === undefined ? {} : { depth: args.depth }),
        },
        accept: MEDIA.lineage,
      }),
      'list_lineage_datasets gives the namespace and name of every dataset a run read or wrote.',
    );
    return scrubUriCredentials({
      namespace: args.namespace,
      name: args.name,
      nodes: (data?.nodes ?? []).map((node) =>
        pick(node, ['id', 'kind', 'namespace', 'name', 'project_id', 'quality_status']),
      ),
      edges: (data?.edges ?? []).map((edge) => pick(edge, ['from', 'to'])),
      columns: (data?.columns ?? []).map((column) =>
        pick(column, ['from_dataset', 'from_field', 'to_dataset', 'to_field', 'transformation']),
      ),
    });
  },
});

export const getRunLineage = defineTool({
  name: 'get_run_lineage',
  title: 'Get the lineage events of a run',
  description:
    'Raw OpenLineage events a job run emitted (START, COMPLETE, FAIL...), with their input and output datasets ' +
    'and facets: what this run read and wrote. The last `limit` events are kept (1-500, default 100). Credentials ' +
    'embedded in a URI are masked.',
  readOnly: true,
  inputShape: {
    ...runShape,
    limit: z
      .number()
      .int()
      .min(1)
      .max(500)
      .optional()
      .describe('Keep the last N events (1-500, default 100).'),
  },
  operations: [{ method: 'GET', path: '/jobs/{jobId}/runs/{runId}/lineage', operationId: 'findRunLineage' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `${runPath(args.job_id, args.run_id)}/lineage`,
      accept: MEDIA.lineage,
    });
    const all = items<unknown>(data).items;
    const { entries, truncated } = tail(all, args.limit ?? 100);
    return {
      job_id: args.job_id,
      run_id: args.run_id,
      total: all.length,
      truncated,
      events: scrubUriCredentials(entries),
    };
  },
});

export const getRunQuality = defineTool({
  name: 'get_run_quality',
  title: 'Get the data quality report of a run',
  description:
    'Data quality report of a job run (expectations checked by its quality steps): overall status (passed, ' +
    'warning, failed, unknown) and the detailed report. A run without a quality step, or not finished yet, has ' +
    'no report and answers not_found.',
  readOnly: true,
  inputShape: runShape,
  operations: [{ method: 'GET', path: '/jobs/{jobId}/runs/{runId}/quality', operationId: 'findRunQuality' }],
  async run(context, args) {
    const { data } = await withNotFoundHint(
      context.api.call<{ project_id?: string }>({
        method: 'GET',
        path: `${runPath(args.job_id, args.run_id)}/quality`,
        accept: MEDIA.quality,
      }),
      'No quality report for this run: it has no quality step, or it has not finished (get_run for its status).',
    );
    if (data?.project_id) assertProjectAllowed(context.tenant, data.project_id);
    return {
      quality: scrubUriCredentials(
        pick(data, ['job_id', 'run_id', 'project_id', 'status', 'created', 'report']),
      ),
    };
  },
});

/** Issues normalisées d'une étape (`RunReport.OUTCOMES` du backend), dans l'ordre où l'agent les lit. */
const OUTCOME_ORDER = ['failure', 'warning', 'unknown', 'skipped', 'success'];

type ReportStep = { outcome?: string; duration_seconds?: number };

export const getRunReport = defineTool({
  name: 'get_run_report',
  title: 'Get the execution report of a run',
  description:
    'Execution report a job run declared, whatever its tool (dbt, a script, a custom image): its commands with ' +
    'their exit code, then one entry per step (model, test, source, loaded table...) with a normalized `outcome` ' +
    '(success, failure, warning, skipped, unknown), the raw `status` of the producer, duration, rows affected, ' +
    'failing rows and message. Failures first; `only_failures` keeps the failed and warning steps. ' +
    '`available` is false when the run declared no report (a run declares one by printing a GRAAL_RUN_REPORT ' +
    'line in its log).',
  readOnly: true,
  inputShape: {
    ...runShape,
    only_failures: z.boolean().optional().describe('Keep only the failed and warning steps (default false).'),
    limit: z
      .number()
      .int()
      .min(1)
      .max(1000)
      .optional()
      .describe('Maximum number of steps returned (1-1000, default 200).'),
  },
  operations: [{ method: 'GET', path: '/jobs/{jobId}/runs/{runId}/report', operationId: 'getRunReport' }],
  async run(context, args) {
    const { data } = await context.api.call<{
      available?: boolean;
      producer?: string;
      invocations?: unknown[];
      steps?: ReportStep[];
    }>({
      method: 'GET',
      path: `${runPath(args.job_id, args.run_id)}/report`,
      accept: 'application/json',
    });
    const rank = (step: ReportStep) => {
      const index = OUTCOME_ORDER.indexOf(step.outcome ?? 'unknown');
      return index < 0 ? OUTCOME_ORDER.indexOf('unknown') : index;
    };
    const all = (data?.steps ?? [])
      .map((step, index) => ({ step, index }))
      .sort((a, b) => rank(a.step) - rank(b.step) || a.index - b.index)
      .map(({ step }) => step);
    const counts: Record<string, number> = {};
    for (const step of all) {
      const outcome = OUTCOME_ORDER[rank(step)]!;
      counts[outcome] = (counts[outcome] ?? 0) + 1;
    }
    const kept = args.only_failures
      ? all.filter((step) => step.outcome === 'failure' || step.outcome === 'warning')
      : all;
    const limit = args.limit ?? 200;
    return {
      job_id: args.job_id,
      run_id: args.run_id,
      available: data?.available === true,
      producer: data?.producer ?? null,
      invocations: data?.invocations ?? [],
      counts,
      returned: Math.min(kept.length, limit),
      truncated: kept.length > limit,
      steps: scrubUriCredentials(kept.slice(0, limit)),
    };
  },
});

/** Champs du schéma `LowCodePreview` du contrat. */
const PREVIEW_FIELDS = [
  'id',
  'job_id',
  'project_id',
  'task_id',
  'run_id',
  'status',
  'result',
  'error',
  'owner',
  'created',
  'updated',
] as const;

const DONE = new Set(['complete', 'failed']);

type Preview = { id?: string; project_id?: string; run_id?: string; status?: string };

export const getPreview = defineTool({
  name: 'get_preview',
  title: 'Get a low-code step preview',
  description:
    'State of a preview started by `preview_lowcode_step`: pending or running, then complete with the columns ' +
    'and sample rows the step produced (`result`), or failed with the reason (`error`). Poll it until `done` is ' +
    'true; `get_run_logs` on its run_id tells more about a failure.',
  readOnly: true,
  inputShape: { job_id: id('Job id.'), preview_id: id('Preview id returned by `preview_lowcode_step`.') },
  operations: [
    { method: 'GET', path: '/jobs/{jobId}/previews/{previewId}', operationId: 'findLowCodePreview' },
  ],
  async run(context, args) {
    const { data } = await context.api.call<Preview>({
      method: 'GET',
      path: `/jobs/${encodeURIComponent(args.job_id)}/previews/${encodeURIComponent(args.preview_id)}`,
      accept: MEDIA.preview,
    });
    if (data?.project_id) assertProjectAllowed(context.tenant, data.project_id);
    return { preview: pick(data, PREVIEW_FIELDS), done: DONE.has(data?.status ?? '') };
  },
});

/**
 * Le corps d'un `202`. Le mutator de `@graal/api` ne lit AUCUN corps de 202 (il rend `undefined`,
 * pensé pour les 202 vides de `startWorkspace`) ; `createLowCodePreview` en porte un, l'aperçu créé.
 * Le flux n'ayant pas été consommé, on le relit ici. À retirer quand le mutator lira les 202.
 */
async function acceptedBody<T>(result: { data: T | undefined; response: Response }): Promise<T | undefined> {
  if (result.data !== undefined || result.response.status !== 202 || result.response.bodyUsed)
    return result.data;
  const raw = await result.response.text().catch(() => '');
  if (!raw) return undefined;
  try {
    return JSON.parse(raw) as T;
  } catch {
    return undefined;
  }
}

/** Identifiant d'une tâche du DAG (`LowCodePreviewManager.TASK_ID`). */
const TASK_ID = /^[A-Za-z0-9][A-Za-z0-9_-]{0,127}$/;

type LowCodeJob = {
  name?: string;
  project_id?: string;
  options?: { type?: string; definition?: unknown };
};

/** Les identifiants des tâches du DAG du job, quand la définition est lisible (objet ou chaîne JSON). */
function taskIds(definition: unknown): string[] | undefined {
  let dag = definition;
  if (typeof dag === 'string') {
    try {
      dag = JSON.parse(dag) as unknown;
    } catch {
      return undefined;
    }
  }
  const tasks = (dag as { tasks?: unknown } | null)?.tasks;
  if (!Array.isArray(tasks)) return undefined;
  return tasks
    .map((task) => (task as { id?: unknown } | null)?.id)
    .filter((value): value is string => typeof value === 'string');
}

export const previewLowcodeStep = defineTool({
  name: 'preview_lowcode_step',
  title: 'Preview one step of a low-code job',
  description:
    'Run one step of a low-code job on a sample and see what it produces, without changing the job: graal ' +
    'starts an ephemeral run of the DAG reduced to that step and its ancestors, printing at most `limit` rows ' +
    '(1-500). A write step is previewed through what it would write. It is a real run (rights, quotas, project ' +
    'secrets): follow it with `get_preview`.',
  readOnly: false,
  inputShape: {
    job_id: id('Low-code job id (see `list_jobs` with type lowcode).'),
    task: z
      .string()
      .regex(TASK_ID, 'task: the id of a step of the DAG (letters, digits, _ or -)')
      .describe('Id of the DAG step to preview (see `get_job`, options.definition.tasks).'),
    limit: z
      .number()
      .int()
      .min(1)
      .max(500)
      .optional()
      .describe('At most this many rows (1-500, default 100).'),
    infrastructure_id: id(
      "Execution infrastructure. Omitted: GRAAL_MCP_INFRASTRUCTURE_ID, else the infrastructure of the job's last run.",
    ).optional(),
  },
  operations: [
    {
      method: 'GET',
      path: '/jobs/{jobId}',
      operationId: 'findJobByJobId',
      when: 'lecture avant aperçu (garde de projet, type, étape)',
    },
    { method: 'POST', path: '/jobs/{jobId}/previews', operationId: 'createLowCodePreview' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const path = `/jobs/${encodeURIComponent(args.job_id)}`;
    const { data: job } = await context.api.call<LowCodeJob>({ method: 'GET', path, accept: MEDIA.job });
    if (job?.project_id) assertProjectAllowed(context.tenant, job.project_id);
    const type = job?.options?.type;
    if (type && type !== 'lowcode') {
      throw new PreconditionError(
        `Le job ${args.job_id} est de type « ${type} » : seul un job low-code se prévisualise par étape.`,
        'list_jobs avec type lowcode donne les jobs prévisualisables.',
      );
    }
    const known = taskIds(job?.options?.definition);
    if (known && !known.includes(args.task)) {
      throw new TypeError(
        `No step \`${args.task}\` in the DAG of job ${args.job_id}. Known steps: ${known.join(', ') || '(none)'}.`,
      );
    }
    // Sans infrastructure nommée, le backend prend celle du dernier run du job (sinon 400 nommé) :
    // plus juste que « la première exposée », puisque le job y a déjà tourné.
    const infrastructureId = args.infrastructure_id ?? context.tenant.infrastructureId;
    const created = await context.api.call<Preview | undefined>({
      method: 'POST',
      path: `${path}/previews`,
      contentType: 'application/json',
      accept: MEDIA.preview,
      body: {
        task: args.task,
        ...(args.limit === undefined ? {} : { limit: args.limit }),
        ...(infrastructureId ? { infrastructure_id: infrastructureId } : {}),
      },
    });
    const data = await acceptedBody(created);
    const notified = await context.notify({
      icon: 'eye',
      subject: `Aperçu lancé : ${job?.name ?? args.job_id} › ${args.task}`,
      body: `Un agent MCP a lancé l'aperçu de l'étape « ${args.task} » du job ${args.job_id} (run ${data?.run_id ?? '?'}).`,
      vars: {
        action: 'preview_lowcode_step',
        job_id: args.job_id,
        task: args.task,
        preview_id: data?.id ?? '',
        run_id: data?.run_id ?? '',
      },
      to: await recipientsFor(context.api, job?.project_id ?? data?.project_id),
    });
    return {
      preview: pick(data, PREVIEW_FIELDS),
      preview_id: data?.id ?? null,
      run_id: data?.run_id ?? null,
      status: data?.status ?? null,
      ...notification(notified),
      next: 'get_preview until done is true.',
    };
  },
});

export const lineageReadTools = [
  listLineageDatasets,
  getLineage,
  getRunLineage,
  getRunQuality,
  // Lot L4 (2026-10-21, ADR 0083 §4) : le rapport déclaré par le run, quel que soit son outil.
  getRunReport,
  getPreview,
];
export const previewWriteTools = [previewLowcodeStep];
