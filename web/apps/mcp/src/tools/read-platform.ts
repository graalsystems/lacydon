// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { JSON_MEDIA, MEDIA } from '../api/media.ts';
import { assertProjectAllowed, defineTool, type ToolContext } from './types.ts';
import {
  id,
  isoDate,
  items,
  newestFirst,
  pageQuery,
  pageShape,
  paged,
  period,
  pick,
  projectScope,
  tail,
  withForbiddenHint,
} from './shared.ts';

/**
 * Lecture — espaces de travail, expériences et modèles ML, bibliothèques, secrets (NOMS
 * seulement), infrastructures, runtimes, types d'instance, quotas, usages et activité (ADR 0022) ;
 * coût par projet, export du journal des actions et fournisseurs d'identité (F8.8, F8.10, F8.12,
 * 2026-10-10).
 *
 * Chaque sortie est une projection : un secret perd sa valeur (`data`), une infrastructure sa
 * cible (`target`, qui porte un kubeconfig), un utilisateur d'audit son mot de passe, un
 * fournisseur d'identité son `client_secret`. Le filet de
 * `src/api/redact.ts` repasse derrière sur toute sortie.
 */

const WORKSPACE_FIELDS = [
  'id',
  'name',
  'description',
  'type',
  'version',
  'status',
  'public_url',
  'instance_type',
  'infrastructure_id',
  'owner',
  'created',
  'updated',
  'labels',
] as const;

export const listWorkspaces = defineTool({
  name: 'list_workspaces',
  title: 'List workspaces',
  description:
    'List the interactive workspaces of the tenant (Jupyter, VS Code, Superset, Metabase...) with their type, ' +
    'status and URL. Paginated.',
  readOnly: true,
  inputShape: { ...pageShape },
  operations: [{ method: 'GET', path: '/workspaces', operationId: 'findWorkspaces' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/workspaces',
      query: pageQuery(args),
      accept: MEDIA.workspace,
    });
    return paged(items<unknown>(data), 'workspaces', (workspace) => pick(workspace, WORKSPACE_FIELDS));
  },
});

export const getWorkspace = defineTool({
  name: 'get_workspace',
  title: 'Get a workspace',
  description:
    'Details and live status of one workspace. With `include_logs`, also its last log lines (up to ' +
    '`log_limit`, default 100) — useful when a workspace does not start.',
  readOnly: true,
  inputShape: {
    workspace_id: id('Workspace id.'),
    include_logs: z.boolean().optional().describe('Also return the last log lines (one more call).'),
    log_limit: z.number().int().min(1).max(1000).optional().describe('Log lines kept (default 100).'),
  },
  operations: [
    { method: 'GET', path: '/workspaces/{workspaceId}', operationId: 'findWorkspaceById' },
    {
      method: 'GET',
      path: '/workspaces/{workspaceId}/logs',
      operationId: 'getLogsForWorkspace',
      when: 'include_logs',
    },
  ],
  async run(context, args) {
    const path = `/workspaces/${encodeURIComponent(args.workspace_id)}`;
    const { data } = await context.api.call<unknown>({ method: 'GET', path, accept: MEDIA.workspace });
    const workspace = pick(data, WORKSPACE_FIELDS);
    if (!args.include_logs) return { workspace };
    const { data: logs } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/logs`,
      accept: MEDIA.log,
    });
    const { entries, truncated } = tail(items<unknown>(logs).items, args.log_limit ?? 100);
    return { workspace, logs: entries, logs_truncated: truncated };
  },
});

export const listExperiments = defineTool({
  name: 'list_experiments',
  title: 'List ML experiments',
  description:
    'List the machine-learning experiments (MLflow-style) of a project, optionally filtered by name. ' +
    'Paginated. Then use `list_experiment_runs`.',
  readOnly: true,
  inputShape: {
    project_id: id('Project id.'),
    name: z.string().min(1).max(200).optional().describe('Filter on the experiment name.'),
    ...pageShape,
  },
  operations: [{ method: 'GET', path: '/projects/{projectId}/experiments', operationId: 'findExperiments' }],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `/projects/${encodeURIComponent(args.project_id)}/experiments`,
      query: { ...pageQuery(args), ...(args.name ? { name: args.name } : {}) },
      accept: MEDIA.experiment,
    });
    return {
      project_id: args.project_id,
      ...paged(items<unknown>(data), 'experiments', (experiment) =>
        pick(experiment, ['id', 'name', 'description', 'owner', 'created', 'updated', 'labels']),
      ),
    };
  },
});

export const getExperiment = defineTool({
  name: 'get_experiment',
  title: 'Get an ML experiment',
  description:
    'One ML experiment of a project, with the metrics logged by all its runs (key, value, step, run) — the ' +
    'quickest way to compare the runs of an experiment before opening one with `get_experiment_run`.',
  readOnly: true,
  inputShape: { project_id: id('Project id.'), experiment_id: id('Experiment id.') },
  operations: [
    {
      method: 'GET',
      path: '/projects/{projectId}/experiments/{experimentId}',
      operationId: 'findExperimentById',
    },
    {
      method: 'GET',
      path: '/projects/{projectId}/experiments/{experimentId}/metrics',
      // Sic : l'operationId du contrat pour les métriques d'une expérience est `getExperimentById`.
      operationId: 'getExperimentById',
    },
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const path =
      `/projects/${encodeURIComponent(args.project_id)}/experiments/` +
      `${encodeURIComponent(args.experiment_id)}`;
    const { data: experiment } = await context.api.call<unknown>({
      method: 'GET',
      path,
      accept: MEDIA.experiment,
    });
    const { data: metrics } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/metrics`,
      accept: MEDIA.runmetric,
    });
    return {
      experiment: pick(experiment, ['id', 'name', 'description', 'owner', 'created', 'updated', 'labels']),
      metrics: items<unknown>(metrics).items,
    };
  },
});

export const listExperimentRuns = defineTool({
  name: 'list_experiment_runs',
  title: 'List ML experiment runs',
  description:
    'List the runs of an ML experiment (status, start/end, artifact URI). Use `get_experiment_run` for the ' +
    'metrics and parameters of one run — e.g. to compare models.',
  readOnly: true,
  inputShape: { project_id: id('Project id.'), experiment_id: id('Experiment id.') },
  operations: [
    {
      method: 'GET',
      path: '/projects/{projectId}/experiments/{experimentId}/runs',
      operationId: 'findRunsForExperiment',
    },
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path:
        `/projects/${encodeURIComponent(args.project_id)}/experiments/` +
        `${encodeURIComponent(args.experiment_id)}/runs`,
      accept: MEDIA.experimentrun,
    });
    return {
      experiment_id: args.experiment_id,
      ...paged(items<unknown>(data), 'runs', (run) =>
        pick(run, ['id', 'name', 'status', 'owner', 'start', 'end', 'artifact_uri', 'labels']),
      ),
    };
  },
});

export const getExperimentRun = defineTool({
  name: 'get_experiment_run',
  title: 'Get an ML experiment run',
  description:
    'One ML experiment run with its logged metrics (key, value, step) and parameters (key, value).',
  readOnly: true,
  inputShape: {
    project_id: id('Project id.'),
    experiment_id: id('Experiment id.'),
    run_id: id('Experiment run id.'),
  },
  operations: [
    {
      method: 'GET',
      path: '/projects/{projectId}/experiments/{experimentId}/runs/{runId}',
      operationId: 'findExperimentRunById',
    },
    {
      method: 'GET',
      path: '/projects/{projectId}/experiments/{experimentId}/runs/{runId}/metrics',
      operationId: 'getExperimentRunMetrics',
    },
    {
      method: 'GET',
      path: '/projects/{projectId}/experiments/{experimentId}/runs/{runId}/params',
      operationId: 'getExperimentRunParams',
    },
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const path =
      `/projects/${encodeURIComponent(args.project_id)}/experiments/` +
      `${encodeURIComponent(args.experiment_id)}/runs/${encodeURIComponent(args.run_id)}`;
    const { data: run } = await context.api.call<unknown>({
      method: 'GET',
      path,
      accept: MEDIA.experimentrun,
    });
    const { data: metrics } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/metrics`,
      accept: MEDIA.runmetric,
    });
    const { data: params } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/params`,
      accept: MEDIA.runparam,
    });
    return { run, metrics: items<unknown>(metrics).items, params: items<unknown>(params).items };
  },
});

export const listModels = defineTool({
  name: 'list_models',
  title: 'List ML models',
  description:
    'Without `model_id`: the models of the registry, optionally filtered by name. With `model_id`: the ' +
    'versions of that model. Paginated.',
  readOnly: true,
  inputShape: {
    model_id: id('Model id. Given: list its versions.').optional(),
    name: z.string().min(1).max(200).optional().describe('Filter on the name.'),
    ...pageShape,
  },
  operations: [
    { method: 'GET', path: '/models', operationId: 'findModels', when: 'model_id omis' },
    {
      method: 'GET',
      path: '/models/{modelId}/versions',
      operationId: 'findVersionsForModel',
      when: 'model_id fourni',
    },
  ],
  async run(context, args) {
    const query = { ...pageQuery(args), ...(args.name ? { name: args.name } : {}) };
    if (args.model_id) {
      const { data } = await context.api.call<unknown>({
        method: 'GET',
        path: `/models/${encodeURIComponent(args.model_id)}/versions`,
        query,
        accept: MEDIA.modelversion,
      });
      return {
        model_id: args.model_id,
        ...paged(items<unknown>(data), 'versions', (version) =>
          pick(version, [
            'id',
            'name',
            'description',
            'created',
            'updated',
            'source',
            'run_id',
            'experiment_id',
            'stage',
            'aliases',
            'status',
          ]),
        ),
      };
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/models',
      query,
      accept: MEDIA.model,
    });
    return paged(items<unknown>(data), 'models', (model) =>
      pick(model, ['id', 'name', 'project_id', 'description', 'created', 'updated', 'labels']),
    );
  },
});

export const listLibraries = defineTool({
  name: 'list_libraries',
  title: 'List code libraries',
  description:
    'List the code files uploaded to the tenant library store (by `upload_code` or the console): key, file ' +
    'name, size, date. A `key` is what `create_job` takes as `code_key`.',
  readOnly: true,
  inputShape: {
    ids: z.array(z.string().min(1).max(512)).max(50).optional().describe('Only these library keys.'),
  },
  operations: [{ method: 'GET', path: '/libraries', operationId: 'findLibraries' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/libraries',
      query: args.ids?.length ? { id: args.ids } : {},
      accept: MEDIA.blobmetadata,
    });
    const libraries = items<unknown>(data).items.map((library) =>
      pick(library, ['key', 'filename', 'size', 'content_type', 'last_modified']),
    );
    return { total: libraries.length, libraries };
  },
});

export const listSecrets = defineTool({
  name: 'list_secrets',
  title: 'List secret names',
  description:
    'List the NAMES of the secrets of the tenant (id, name, description, labels) — so that a job can reference ' +
    'them. Secret VALUES are never returned by any tool.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/secrets', operationId: 'findSecrets' }],
  async run(context) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/secrets',
      accept: MEDIA.secret,
    });
    // Projection stricte : `data` (la valeur) n'est JAMAIS recopiée.
    const secrets = items<unknown>(data).items.map((secret) =>
      pick(secret, ['id', 'name', 'description', 'labels', 'created', 'updated']),
    );
    return { total: secrets.length, secrets };
  },
});

export const listInfrastructures = defineTool({
  name: 'list_infrastructures',
  title: 'List infrastructures',
  description:
    'List the execution infrastructures (Kubernetes clusters...) the tenant can run on: id, type, location, ' +
    'allowed instance types. Connection details are never returned. An id is what `run_job` and ' +
    '`create_workspace` take as `infrastructure_id`.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/infrastructures', operationId: 'findInfrastructures' }],
  async run(context) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/infrastructures',
      accept: MEDIA.infrastructure,
    });
    const infrastructures = items<{ target?: unknown }>(data).items.map((infrastructure) => ({
      ...pick(infrastructure, [
        'id',
        'name',
        'type',
        'description',
        'location',
        'country',
        'allowed_instance_types',
        'locked',
      ]),
      // La cible porte le kubeconfig : seul son type sort.
      ...(infrastructure.target
        ? { target_type: pick(infrastructure.target, ['type'])['type'] ?? null }
        : {}),
    }));
    return { total: infrastructures.length, infrastructures };
  },
});

export const listRuntimes = defineTool({
  name: 'list_runtimes',
  title: 'List runtimes',
  description:
    'Without `runtime_id`: the runtimes (container images) available to jobs, with their status. With ' +
    '`runtime_id`: the versions of that runtime.',
  readOnly: true,
  inputShape: { runtime_id: id('Runtime id. Given: list its versions.').optional() },
  operations: [
    { method: 'GET', path: '/runtimes', operationId: 'findRuntimes', when: 'runtime_id omis' },
    {
      method: 'GET',
      path: '/runtimes/{runtimeId}/versions',
      operationId: 'findVersionsForRuntime',
      when: 'runtime_id fourni',
    },
  ],
  async run(context, args) {
    if (args.runtime_id) {
      const { data } = await context.api.call<unknown>({
        method: 'GET',
        path: `/runtimes/${encodeURIComponent(args.runtime_id)}/versions`,
        accept: MEDIA.runtimeversion,
      });
      const versions = items<unknown>(data).items.map((version) =>
        pick(version, ['id', 'name', 'technical_name', 'description', 'created']),
      );
      return { runtime_id: args.runtime_id, total: versions.length, versions };
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/runtimes',
      accept: MEDIA.runtime,
    });
    // `dockerfile` est volumineux et sans intérêt pour choisir un runtime : il ne sort pas.
    const runtimes = items<unknown>(data).items.map((runtime) =>
      pick(runtime, ['id', 'name', 'technical_name', 'description', 'status', 'enabled', 'labels']),
    );
    return { total: runtimes.length, runtimes };
  },
});

export const listInstanceTypes = defineTool({
  name: 'list_instance_types',
  title: 'List instance types',
  description:
    'List the instance types (CPU, memory, GPU sizes) that jobs and workspaces can use. An id is what ' +
    '`create_job` and `create_workspace` take as `instance_type`. Each type carries `price_per_minute`: the ' +
    'price of ONE minute of ONE instance, excluding VAT, in `price_currency` (EUR) — the very figure the ' +
    'cost cap of an agent policy estimates with. Worst-case cost of a run = price_per_minute × instances ' +
    '(every pod: driver + executors/workers) × maximum minutes (its timeout, or the policy duration cap). ' +
    '`price_per_minute: null` means no price is posted for that type: under a cost cap, a run on it is ' +
    'refused with AGENT_RUN_COST_UNKNOWN.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/instance-types', operationId: 'findInstanceTypes' }],
  async run(context) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/instance-types',
      accept: MEDIA.instanceType,
    });
    const types = items<Record<string, unknown>>(data).items.map(priced);
    return {
      total: types.length,
      pricing: INSTANCE_PRICING,
      instance_types: types,
    };
  },
});

/** How to read `price_per_minute` (tranibor-agents#104), returned with the list so an agent never guesses. */
export const INSTANCE_PRICING = {
  unit: 'per instance per minute',
  vat: 'excluded',
  worst_case: 'price_per_minute × instances × max minutes',
  null_price: 'no price posted: under a cost cap the run is refused with AGENT_RUN_COST_UNKNOWN',
} as const;

/**
 * `price_per_minute` and `price_currency` always present: graal-api omits them when the price grid has no
 * price for the type (NON_EMPTY, ADR 0014); here that absence is an explicit `null`, never 0.
 */
function priced(type: Record<string, unknown>): Record<string, unknown> {
  const raw = type.price_per_minute;
  const price =
    typeof raw === 'number' && Number.isFinite(raw)
      ? raw
      : typeof raw === 'string' && raw.trim() !== '' && Number.isFinite(Number(raw))
        ? Number(raw)
        : null;
  return {
    ...type,
    price_per_minute: price,
    price_currency:
      price === null ? null : typeof type.price_currency === 'string' ? type.price_currency : 'EUR',
  };
}

export const listQuotas = defineTool({
  name: 'list_quotas',
  title: 'List quotas',
  description:
    'Quotas of the tenant: for each one its key, limit and current consumption (e.g. max workspaces, max ' +
    'CPUs). Check it before creating resources.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/quotas', operationId: 'findQuotas' }],
  async run(context) {
    const { data } = await context.api.call<unknown>({ method: 'GET', path: '/quotas', accept: MEDIA.quota });
    const quotas = items<{ limit?: number; current?: number }>(data).items.map((quota) => ({
      ...pick(quota, ['key', 'name', 'description', 'level', 'scope', 'limit', 'current']),
      ...(typeof quota.limit === 'number' && typeof quota.current === 'number'
        ? { remaining: quota.limit - quota.current }
        : {}),
    }));
    return { total: quotas.length, quotas };
  },
});

export const listUsages = defineTool({
  name: 'list_usages',
  title: 'List usages',
  description:
    'Metered usage records (instance time, egress, logs, support) over a period, for the tenant or one ' +
    'project. `get_costs` gives the amounts; this gives the quantities behind them.',
  readOnly: true,
  inputShape: {
    from: isoDate('Start of the period, ISO 8601.').optional(),
    to: isoDate('End of the period, ISO 8601.').optional(),
    for: id('Scope: a project id. Omitted: the whole tenant.').optional(),
    limit: z.number().int().min(1).max(500).optional().describe('Maximum records returned (default 100).'),
  },
  operations: [{ method: 'GET', path: '/usages', operationId: 'findUsages' }],
  async run(context, args) {
    if (args.for) assertProjectAllowed(context.tenant, args.for);
    const { data } = await withForbiddenHint(
      context.api.call<unknown>({
        method: 'GET',
        path: '/usages',
        query: { ...period(args), ...projectScope(args.for) },
        accept: MEDIA.usage,
      }),
      USAGE_FORBIDDEN_HINT,
    );
    const all = items<{ product_type?: string; quantity?: number }>(data).items;
    const byType: Record<string, number> = {};
    for (const usage of all) {
      if (usage.product_type && typeof usage.quantity === 'number') {
        byType[usage.product_type] = (byType[usage.product_type] ?? 0) + usage.quantity;
      }
    }
    const limit = args.limit ?? 100;
    return {
      scope: args.for ?? context.tenant.tenant,
      total: all.length,
      quantity_by_type: byType,
      truncated: all.length > limit,
      usages: all.slice(0, limit),
    };
  },
});

/**
 * Lire l'audit du locataire (connexions `GET /auditlogs`, actions `GET /audit/actions`) exige
 * `/tenant/admin` ou `/audit/read` sur le locataire (9a9b9a95 pour les connexions). Sans ce rôle,
 * le 403 garde le corps du contrat, mais le hint générique (« RBAC par projet ») égarerait
 * l'agent : il nomme ici le rôle manquant et qui peut l'accorder.
 */
const AUDIT_FORBIDDEN_HINT =
  "Lire l'audit du locataire exige le rôle /audit/read (ou /tenant/admin) sur le locataire. " +
  "Ne pas réessayer : le dire à l'utilisateur, un administrateur l'accorde à l'Application de l'agent.";

const withAuditHint = <T>(call: Promise<T>) => withForbiddenHint(call, AUDIT_FORBIDDEN_HINT);

/**
 * L'usage (facturation) du LOCATAIRE est réservé à `/tenant/admin` (lot des lectures sans droit) ;
 * celui d'un projet suit la lecture du projet.
 */
export const USAGE_FORBIDDEN_HINT =
  "L'usage et les coûts du locataire exigent le rôle /tenant/admin ; ceux d'un projet, le droit de lire ce projet. " +
  "Ne pas réessayer : préciser `for` (un projet de l'agent), ou le dire à l'utilisateur.";

export const listActivity = defineTool({
  name: 'list_activity',
  title: 'List activity',
  description:
    '`kind: "audit"` (default): the audit log of the tenant — sign-ins and security events, newest first, with ' +
    'the user and IP; requires the /audit/read (or /tenant/admin) role. `kind: "notifications"`: the notifications of the calling user (a machine token may be ' +
    'refused: use a user token). `kind: "project"`: the timeline of one project (`project_id`) — jobs, runs, ' +
    'workflows, experiments created or changed, comments — newest first, readable by whoever reads the project; ' +
    'pass `cursor` (from `next_cursor`) for older entries. Comment one with `comment_activity`.',
  readOnly: true,
  inputShape: {
    kind: z.enum(['audit', 'notifications', 'project']).optional().describe('Which feed. Default: audit.'),
    project_id: id(
      'Project whose timeline is read (kind project). Omitted: the configured project.',
    ).optional(),
    cursor: z
      .string()
      .min(1)
      .max(512)
      .optional()
      .describe('`next_cursor` of a previous page (kind project).'),
    limit: z.number().int().min(1).max(500).optional().describe('Maximum entries returned (default 50).'),
  },
  operations: [
    { method: 'GET', path: '/auditlogs', operationId: 'getAuditLogs', when: 'kind audit' },
    { method: 'GET', path: '/notifications', operationId: 'findNotifications', when: 'kind notifications' },
    { method: 'GET', path: '/activities', operationId: 'get_activities_from_timeline', when: 'kind project' },
  ],
  async run(context, args) {
    const limit = args.limit ?? 50;
    if (args.kind === 'project') {
      const projectId = args.project_id ?? context.tenant.projectId;
      if (!projectId)
        throw new TypeError('`project_id` is required with kind "project" (see `list_projects`).');
      assertProjectAllowed(context.tenant, projectId);
      // La timeline sert au plus 100 activités par page (`TimelineQuery.MAX_LIMIT`).
      const { data, response } = await context.api.call<unknown>({
        method: 'GET',
        path: '/activities',
        query: { resource_id: projectId, resource_type: 'project', batch_size: Math.min(limit, 100) },
        accept: 'application/json',
        cursor: args.cursor,
      });
      const entries = items<unknown>(data).items;
      return {
        kind: 'project',
        project_id: projectId,
        total: entries.length,
        entries: entries.map((entry) => pick(entry, ['id', 'time', 'data', 'reaction_count'])),
        next_cursor: response.headers.get('X-Cursor'),
      };
    }
    if (args.kind === 'notifications') {
      const { data } = await context.api.call<unknown>({
        method: 'GET',
        path: '/notifications',
        accept: MEDIA.notification,
      });
      const all = items<unknown>(data).items;
      return {
        kind: 'notifications',
        total: all.length,
        entries: all.slice(-limit).map((entry) => pick(entry, ['icon', 'subject', 'body', 'vars'])),
      };
    }
    const { data } = await withAuditHint(
      context.api.call<unknown>({
        method: 'GET',
        path: '/auditlogs',
        accept: MEDIA.auditlog,
      }),
    );
    const all = newestFirst(items<{ created?: string; user?: unknown }>(data).items);
    return {
      kind: 'audit',
      total: all.length,
      entries: all.slice(0, limit).map((entry) => ({
        ...pick(entry, ['type', 'ip', 'location', 'created']),
        // L'utilisateur du contrat porte `password` : seule son identité sort.
        ...(entry.user ? { user: pick(entry.user, ['id', 'username', 'firstname', 'lastname']) } : {}),
      })),
    };
  },
});

/**
 * Les filtres communs au journal des actions et à son export (`findAuditActions`,
 * `exportAuditActions`) : mêmes noms, mêmes valeurs que le contrat (F8.10, 2026-10-10).
 */
const auditFilterShape = {
  from: isoDate('Only the actions recorded at or after this instant, ISO 8601.').optional(),
  to: isoDate('Only the actions recorded strictly before this instant, ISO 8601.').optional(),
  principal_type: z
    .enum(['USER', 'CLIENT', 'DEVICE'])
    .optional()
    .describe(
      'USER = a human through the console, CLIENT = an agent or an application, DEVICE = a signed device.',
    ),
  principal_id: id('Only the actions of this principal.').optional(),
  project_id: id('Only the actions on this project.').optional(),
  action: z
    .string()
    .regex(/^\/[a-z0-9_/-]+$/, 'action: a permission such as /job/create')
    .max(128)
    .optional()
    .describe('Only this permission, e.g. /job/create.'),
  result: z.enum(['ALLOWED', 'DENIED']).optional().describe('Only the allowed, or only the denied, actions.'),
  actor: z
    .enum(['HUMAN', 'AGENT', 'DEVICE'])
    .optional()
    .describe(
      'Who acted, derived from the verified token: HUMAN = a user token, AGENT = a client token (MCP server, ' +
        'graal Application, job identity), DEVICE = a signed device.',
    ),
  kind: z
    .enum(['READ', 'WRITE'])
    .optional()
    .describe('READ = GET or HEAD (authenticated reads are recorded too), WRITE = any other method.'),
};

type AuditFilters = {
  from?: string | undefined;
  to?: string | undefined;
  principal_type?: string | undefined;
  principal_id?: string | undefined;
  action?: string | undefined;
  result?: string | undefined;
  actor?: string | undefined;
  kind?: string | undefined;
};

/** Les paramètres de requête des filtres posés (le projet est résolu à part : garde de projet). */
function auditQuery(args: AuditFilters, projectId: string | undefined) {
  return {
    ...period(args),
    ...(args.principal_type ? { principal_type: args.principal_type } : {}),
    ...(args.principal_id ? { principal_id: args.principal_id } : {}),
    ...(projectId ? { project_id: projectId } : {}),
    ...(args.action ? { action: args.action } : {}),
    ...(args.result ? { result: args.result } : {}),
    ...(args.actor ? { actor: args.actor } : {}),
    ...(args.kind ? { kind: args.kind } : {}),
  };
}

/** Projection d'une ligne d'audit : `ip` est omise exprès (l'adresse d'un humain n'est pas utile à un agent). */
const AUDIT_ACTION_FIELDS = [
  'id',
  'created',
  'actor',
  'kind',
  'principal_type',
  'principal_id',
  'principal_name',
  'azp',
  'project_id',
  'resource_type',
  'resource_id',
  'action',
  'operation_id',
  'method',
  'path',
  'result',
  'http_status',
  'request_id',
] as const;

/** Le projet de la requête d'audit : celui demandé, sinon celui de la configuration (garde de projet). */
function auditProject(context: ToolContext, requested: string | undefined): string | undefined {
  const projectId = requested ?? context.tenant.projectId;
  if (projectId) assertProjectAllowed(context.tenant, projectId);
  return projectId;
}

/**
 * Le journal d'audit des ACTIONS (R2.4, `GET /audit/actions`), qui remplace `search` dans le
 * compte des 50 (ADR 0022 amendée par 0026). Il dit à l'agent, et à qui le supervise, ce que lui
 * et les autres ont lu, écrit ou se sont vu refuser (les lectures authentifiées y sont depuis
 * F8.10, 2026-10-10). Le backend exige `/tenant/admin` ou `/audit/read` : sans ce rôle, la
 * réponse est un refus du contrat, rendu tel quel.
 * Un agent limité à un projet (`GRAAL_MCP_PROJECT_ID`) ne lit que les actions de ce projet.
 */
export const listAuditActions = defineTool({
  name: 'list_audit_actions',
  title: 'List audit actions',
  description:
    'The audit trail of the ACTIONS of the tenant, human or agent: one line per API call — writes (POST, PUT, ' +
    'PATCH, DELETE), authenticated reads (GET, HEAD) and RBAC refusals — newest first, with who acted (`actor`: ' +
    'HUMAN, AGENT or DEVICE), the call `kind` (READ or WRITE), the principal (`USER` = a human, `CLIENT` = an ' +
    'agent or an application), the permission at stake (`action`, e.g. `/job/create`), the result and the HTTP ' +
    'status. Never carries a request body, a secret or a token. Paginated by cursor: pass back `next_cursor`. ' +
    'Requires the /audit/read (or /tenant/admin) role; `export_audit_actions` counts a whole period, ' +
    '`list_activity` gives the sign-ins.',
  readOnly: true,
  inputShape: {
    ...auditFilterShape,
    cursor: z.string().min(1).max(512).optional().describe('`next_cursor` returned by a previous call.'),
    limit: z.number().int().min(1).max(200).optional().describe('Page size (1 to 200, default 50).'),
  },
  operations: [{ method: 'GET', path: '/audit/actions', operationId: 'findAuditActions' }],
  async run(context, args) {
    const projectId = auditProject(context, args.project_id);
    const { data, response } = await withAuditHint(
      context.api.call<unknown>({
        method: 'GET',
        path: '/audit/actions',
        query: {
          ...auditQuery(args, projectId),
          ...(args.cursor ? { cursor: args.cursor } : {}),
          limit: args.limit ?? 50,
        },
        accept: MEDIA.auditaction,
      }),
    );
    const entries = items<unknown>(data).items.map((entry) => pick(entry, AUDIT_ACTION_FIELDS));
    return {
      ...(projectId ? { project_id: projectId } : {}),
      returned: entries.length,
      // Le contrat porte la page suivante dans l'en-tête X-Cursor, absent sur la dernière page.
      next_cursor: response.headers.get('X-Cursor'),
      entries,
    };
  },
});

/** Ce que le backend exporte au plus (`AuditActionQuery.EXPORT_MAX_ROWS`) : au-delà, resserrer `from`/`to`. */
export const AUDIT_EXPORT_SERVER_MAX = 100_000;

/** Compte des lignes par valeur d'un champ (`result`, `actor`, `kind`) : la synthèse d'un export tronqué. */
function countBy(lines: Array<Record<string, unknown>>, key: string): Record<string, number> {
  const counts: Record<string, number> = {};
  for (const line of lines) {
    const value = line[key];
    if (typeof value === 'string' && value) counts[value] = (counts[value] ?? 0) + 1;
  }
  return counts;
}

/**
 * L'export du journal des actions (F8.10, `GET /audit/actions/export?format=json`) : TOUTES les
 * lignes qui passent les filtres, sans curseur, en un tableau JSON (`application/json`, pièce
 * jointe). Le backend en sert au plus 100 000 ; l'outil n'en rend que `limit` (500 par défaut,
 * 2 000 au plus) — les plus récentes — mais compte la période entière (`total`, `by_result`,
 * `by_actor`, `by_kind`). Même droit, même garde de projet, même projection que `list_audit_actions`.
 */
export const exportAuditActions = defineTool({
  name: 'export_audit_actions',
  title: 'Export audit actions',
  description:
    'Every action of the audit trail that matches the filters over a period, in one call (no cursor): the ' +
    'total count, counts per `result`, `actor` and `kind`, and the newest `limit` lines (default 500, at most ' +
    '2000; `truncated` says when more matched). Same filters, fields and role (/audit/read or /tenant/admin) as ' +
    '`list_audit_actions`. The server exports at most 100000 lines: narrow `from`/`to` beyond. The export is ' +
    'itself recorded as a read.',
  readOnly: true,
  inputShape: {
    ...auditFilterShape,
    limit: z
      .number()
      .int()
      .min(1)
      .max(2000)
      .optional()
      .describe('Maximum lines returned, newest first (default 500, at most 2000). Counts cover all lines.'),
  },
  operations: [{ method: 'GET', path: '/audit/actions/export', operationId: 'exportAuditActions' }],
  async run(context, args) {
    const projectId = auditProject(context, args.project_id);
    const { data } = await withAuditHint(
      context.api.call<unknown>({
        method: 'GET',
        path: '/audit/actions/export',
        // `format=json` : sans lui, le backend choisit selon l'Accept (text/csv → CSV, sinon JSON).
        query: { ...auditQuery(args, projectId), format: 'json' },
        accept: 'application/json',
      }),
    );
    const all = items<Record<string, unknown>>(data).items;
    const limit = args.limit ?? 500;
    const entries = all.slice(0, limit).map((entry) => pick(entry, AUDIT_ACTION_FIELDS));
    return {
      ...(projectId ? { project_id: projectId } : {}),
      total: all.length,
      returned: entries.length,
      truncated: all.length > limit,
      // Le backend s'arrête à 100 000 lignes : un total qui l'atteint n'est pas toute la période.
      server_capped: all.length >= AUDIT_EXPORT_SERVER_MAX,
      by_result: countBy(all, 'result'),
      by_actor: countBy(all, 'actor'),
      by_kind: countBy(all, 'kind'),
      entries,
    };
  },
});

/** Un montant du contrat (`number`), ou sa forme texte si un `BigDecimal` sort en chaîne ; sinon `null`. */
function amountOf(value: unknown): number | null {
  if (typeof value === 'number' && Number.isFinite(value)) return value;
  if (typeof value === 'string' && value.trim() !== '' && Number.isFinite(Number(value)))
    return Number(value);
  return null;
}

/**
 * Le taux d'utilisation d'une ligne de `GET /costs/projects` (ADR 0089, chantier 4) : seulement quand l'API le porte
 * (la ligne a de l'usage d'instance, `cpu_allocated_core_hours`). Un champ que l'API omet (inconnu) sort `null`,
 * jamais 0 : un agent ne doit pas lire « 0 % utilisé » là où rien n'a été mesuré.
 */
function utilization(cost: Record<string, unknown>): Record<string, number | null> {
  if (amountOf(cost['cpu_allocated_core_hours']) === null) return {};
  return Object.fromEntries(
    [
      'cpu_allocated_core_hours',
      'cpu_used_core_hours',
      'cpu_utilization',
      'memory_allocated_gb_hours',
      'memory_used_gb_hours',
      'memory_utilization',
      'utilization_coverage',
    ].map((field) => [field, amountOf(cost[field])]),
  );
}

const COSTS_BY_PROJECT_FORBIDDEN_HINT =
  'Le coût par projet du locataire exige le rôle /tenant/admin. ' +
  "Ne pas réessayer : pour un seul projet, `get_costs` avec `for` (un projet de l'agent), ou le dire à l'utilisateur.";

/**
 * Le coût de chaque projet du locataire sur une fenêtre (F8.12, `GET /costs/projects`) : l'usage
 * relevé multiplié par la grille des prix, le plus cher d'abord ; l'usage rattaché à aucun projet a
 * sa ligne, sans `project_id` (rendu `null` ici). Réservé à `/tenant/admin`. Un agent limité à un
 * projet n'en voit que la ligne de ce projet.
 */
export const getCostsByProject = defineTool({
  name: 'get_costs_by_project',
  title: 'Get costs by project',
  description:
    'Cost of every project of the tenant over a period (default: the last 365 days), most expensive first: ' +
    '`project_id` (null = usage attached to no project), `amount`, `currency`, `by_type` (INSTANCE, EGRESS, ' +
    'LOGS) and `unpriced` (products consumed without a price, counted as zero); and the utilization of what was ' +
    'reserved (ADR 0089): `cpu_allocated_core_hours`, `cpu_used_core_hours`, `cpu_utilization` (0–1, used ÷ ' +
    'allocated over the measured workloads), the memory equivalents in GiB·h, and `utilization_coverage` (share ' +
    'of the allocation that was measured); null = unknown, never 0. Requires the /tenant/admin role; for one ' +
    'project, `get_costs` with `for`.',
  readOnly: true,
  inputShape: {
    from: isoDate('Start of the period, ISO 8601 (default: 365 days ago).').optional(),
    to: isoDate('End of the period, ISO 8601 (default: now).').optional(),
  },
  operations: [{ method: 'GET', path: '/costs/projects', operationId: 'getCostsByProject' }],
  async run(context, args) {
    const { data } = await withForbiddenHint(
      context.api.call<unknown>({
        method: 'GET',
        path: '/costs/projects',
        query: period(args),
        accept: MEDIA.costs,
      }),
      COSTS_BY_PROJECT_FORBIDDEN_HINT,
    );
    const all = items<{
      project_id?: unknown;
      amount?: unknown;
      currency?: unknown;
      by_type?: unknown;
      unpriced?: unknown;
      cpu_allocated_core_hours?: unknown;
      cpu_used_core_hours?: unknown;
      cpu_utilization?: unknown;
      memory_allocated_gb_hours?: unknown;
      memory_used_gb_hours?: unknown;
      memory_utilization?: unknown;
      utilization_coverage?: unknown;
    }>(data).items.map((cost) => ({
      project_id: typeof cost.project_id === 'string' && cost.project_id ? cost.project_id : null,
      amount: amountOf(cost.amount),
      currency: typeof cost.currency === 'string' ? cost.currency : null,
      by_type: Object.fromEntries(
        Object.entries(cost.by_type && typeof cost.by_type === 'object' ? cost.by_type : {}).map(
          ([type, amount]) => [type, amountOf(amount)],
        ),
      ),
      unpriced: Array.isArray(cost.unpriced)
        ? cost.unpriced.filter((item): item is string => typeof item === 'string')
        : [],
      ...utilization(cost),
    }));
    const restricted = context.tenant.projectId;
    const projects = restricted ? all.filter((cost) => cost.project_id === restricted) : all;
    return {
      ...period(args),
      ...(restricted ? { restricted_to_project: restricted } : {}),
      total: projects.length,
      projects,
    };
  },
});

/**
 * Les champs d'un fournisseur d'identité qui sortent. `client_secret` (le secret OIDC, ou le mot de
 * passe de liaison d'un annuaire) n'y est PAS : le contrat le dit en écriture seule, mais le backend
 * le descelle à la lecture (ADR 0015). Le filet `redactSecrets` repasse derrière, `metadata` comprise.
 */
const IDENTITY_PROVIDER_FIELDS = [
  'id',
  'name',
  'type',
  'client_id',
  'description',
  'metadata',
  'created',
  'updated',
] as const;

export const listIdentityProviders = defineTool({
  name: 'list_identity_providers',
  title: 'List identity providers',
  description:
    'List the identity providers of the tenant (OIDC, Keycloak OIDC, SAML, LDAP, Active Directory, social ' +
    'providers): id, name, type, `client_id` (the OIDC client id, or the bind DN of a directory), description ' +
    'and the type-specific `metadata` (discovery_url, sso_url, connection_url, users_dn...). The client secret ' +
    'or bind credential is never returned. Requires /tenant/admin (or /identity-provider/read): without it the ' +
    'list comes back empty, not refused.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/identity-providers', operationId: 'findIdentityProviders' }],
  async run(context) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/identity-providers',
      accept: MEDIA.identityProvider,
    });
    // Projection stricte : `client_secret` n'est JAMAIS recopié.
    const providers = items<unknown>(data).items.map((provider) => pick(provider, IDENTITY_PROVIDER_FIELDS));
    return { total: providers.length, identity_providers: providers };
  },
});

export const getMfaPolicy = defineTool({
  name: 'get_mfa_policy',
  title: 'Get the two-factor policy',
  description:
    'The two-factor authentication policy of the tenant, read back from its Keycloak realm: `policy` ' +
    '(OFF, ADMINS = required for tenant administrators, ALL = required for every account), `method` (OTP or ' +
    'WEBAUTHN) and, under ADMINS, `administrators` (the number of accounts the policy applies to). An account ' +
    'without a configured factor is asked to set one up at its next sign-in. Requires /tenant/admin. ' +
    'Read-only: the policy is changed by a tenant administrator in the console (Security > Two-factor).',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/mfa-policy', operationId: 'getMfaPolicy' }],
  async run(context) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/mfa-policy',
      accept: MEDIA.mfaPolicy,
    });
    return pick(data, ['policy', 'method', 'administrators'] as const);
  },
});

/** Ce qu'un agent lit du coffre des secrets (ADR 0095) : jamais un identifiant, seulement leurs NOMS. */
const SECRET_STORE_FIELDS = [
  'provider',
  'writes',
  'parameters',
  'credentials_set',
  'values',
  'providers',
  'ambient_identity',
  'updated',
] as const;

export const getSecretStore = defineTool({
  name: 'get_secret_store',
  title: 'Get the secret store of the tenant',
  description:
    'Where the values of the tenant secrets live (ADR 0095): `provider` (`database` = the encrypted store of the ' +
    'platform, the default; or the external store the tenant designated: `azure-key-vault`, `hashicorp-vault`, ' +
    '`aws-secrets-manager`), `writes` (where new values go), `values` (how many values live in the database and in ' +
    'the external store), the non-secret connection `parameters` and the NAMES of the credentials that are set ' +
    '(`credentials_set`) — never their values. Requires /tenant/admin. Read-only: designating, migrating or removing ' +
    'a store is done by a tenant administrator in the console (Settings > Secret store); credentials never go ' +
    'through an agent.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/secret-store', operationId: 'getSecretStore' }],
  async run(context) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/secret-store',
      accept: JSON_MEDIA,
    });
    // Projection stricte : un champ que graal-api ne rend pas aujourd'hui (des identifiants) ne sortirait pas.
    return pick(data, SECRET_STORE_FIELDS);
  },
});

export const checkSecretStore = defineTool({
  name: 'check_secret_store',
  title: 'Check the secret store of the tenant',
  description:
    'Checks that the external secret store of the tenant answers (ADR 0095): graal-api writes then reads back a ' +
    'probe value in it. Returns `ok` and, when it fails, the named `code` (SECRET_STORE_UNAVAILABLE: network, ' +
    'timeout or service error; SECRET_STORE_DENIED: credentials or rights) and a `message` without any credential. ' +
    'The database store is always ok. Writes nothing in graal; requires /tenant/admin. Use it to explain why a run ' +
    'that reads a secret failed with a SECRET_STORE_* error.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'POST', path: '/secret-store/check', operationId: 'checkSecretStore' }],
  async run(context) {
    const { data } = await context.api.call<unknown>({
      method: 'POST',
      path: '/secret-store/check',
      accept: JSON_MEDIA,
    });
    return pick(data, ['ok', 'provider', 'duration_ms', 'code', 'message'] as const);
  },
});

export const platformReadTools = [
  listWorkspaces,
  getWorkspace,
  listExperiments,
  getExperiment,
  listExperimentRuns,
  getExperimentRun,
  listModels,
  listLibraries,
  listSecrets,
  listInfrastructures,
  listRuntimes,
  listInstanceTypes,
  listQuotas,
  listUsages,
  getCostsByProject,
  listActivity,
  listAuditActions,
  exportAuditActions,
  listIdentityProviders,
  getMfaPolicy,
  getSecretStore,
  checkSecretStore,
];
