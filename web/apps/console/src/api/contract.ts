// SPDX-License-Identifier: Apache-2.0
/**
 * Console REST access — written by hand, strictly on `packages/api/contract/merged.yaml`.
 *
 * Why not the generated orval hooks: `src/generated/` is gitignored and regenerated on demand.
 * If the console imported it, `pnpm -r typecheck` would depend on a prior generation — decision
 * taken on J1 and kept. CI regenerates and typechecks the generated client in a dedicated step:
 * a contract drift therefore breaks CI, without making the repository impossible to typecheck offline.
 */
import {
  ApiError,
  apiFetch,
  apiRequest,
  fetchAllPages,
  getCurrentTenant,
  toPage,
  type JsonPatchOperation,
  type NormalizedPage,
  type SpringPage,
} from '@graal/api';
import type { ContractRunDelivery } from '@/features/runs/run-delivery';
import { JOB_TYPES, type Job, type JobType, type Owner, type Run } from '@/features/jobs/types';
import type { RunStatus } from '@/components/patterns/status-badge';
import { redact, redactAll } from './redact';

// --- contract shapes ------------------------------------------------------

export type ContractTenant = { id?: string; name?: string; realm?: string };
export type ContractProject = {
  id?: string;
  name?: string;
  description?: string;
  owner?: string;
  created?: string;
  updated?: string;
  badge?: string;
  labels?: Record<string, string>;
};
export type ContractJob = {
  id?: string;
  name?: string;
  project_id?: string;
  /** The machine account (`Identity`) the job runs under; `owner` is the user who created it. */
  identity_id?: string;
  owner?: string;
  updated?: string;
  options?: { type?: string; instance_type?: string; docker_image?: string };
  /** Contract `Schedule`: the console keeps the WHOLE cron schedule (see `ContractCronSchedule`). */
  schedule?: ContractSchedule;
  labels?: Record<string, string>;
  /** The job's alerts (`Notifications`), edited by the Alerts tab (workstream P2, 2026-10-19). */
  notifications?: ContractAlertNotifications;
};
export type ContractRun = {
  id?: string;
  job_id?: string;
  project_id?: string;
  /** Execution infrastructure: required at creation, returned afterwards (`JobRun` schema). */
  infrastructure_id?: string;
  /** The device that executes the run, when there is one (`JobRun` schema). */
  device_id?: string;
  /** Delivery to the device in agent mode (ADR 0085, `RunDelivery`); absent for a run on a cluster. */
  delivery?: ContractRunDelivery;
  name?: string;
  status?: string;
  initiator?: string;
  owner?: string;
  created?: string;
  updated?: string;
  parameters?: string[];
  metadata?: Record<string, unknown>;
};
export type ContractLogEntry = { at?: string; message?: string; source?: string; level?: string };
export type ContractRunStats = {
  total?: number;
  completed?: number;
  failed?: number;
  running?: number;
  unknown?: number;
  window_days?: number;
  finished?: number;
  duration_p50_seconds?: number;
  duration_p95_seconds?: number;
  failure_rate?: number;
  last_success_at?: string;
};

// --- contract → screen model adapters -----------------------------------

const RUN_STATUSES: RunStatus[] = [
  'queued',
  'pending',
  'running',
  'succeeded',
  'failed',
  'cancelled',
  'retrying',
  'skipped',
];

export const asJobType = (value: unknown): JobType => JOB_TYPES.find((type) => type === value) ?? 'python';

/**
 * The statuses the API really returns (`EventManager`, `JobManager.TERMINAL`) are not those of
 * the interface: `complete` was unknown there and fell back to `pending` — a finished run showed
 * "Pending" (demo rehearsals on dev, 2026-10-06).
 */
const API_RUN_STATUSES: Readonly<Record<string, RunStatus>> = {
  complete: 'succeeded',
  completed: 'succeeded',
  started: 'running',
  killed: 'cancelled',
  error: 'failed',
};

export const asRunStatus = (value: unknown): RunStatus =>
  RUN_STATUSES.find((status) => status === value) ??
  (typeof value === 'string' ? API_RUN_STATUSES[value.toLowerCase()] : undefined) ??
  'pending';

const num = (value: unknown): number | null => (typeof value === 'number' ? value : null);
const str = (value: unknown, fallback = ''): string => (typeof value === 'string' ? value : fallback);

function ownerOf(run: ContractRun | undefined, fallback: string): Owner {
  const name = str(run?.metadata?.['triggered_by'], run?.initiator ?? fallback);
  if (str(run?.metadata?.['triggered_by_kind']) === 'agent') {
    return { kind: 'agent', name, client: 'mcp-client', onBehalfOf: fallback };
  }
  const initials = name
    .split(/\s+/u)
    .slice(0, 2)
    .map((part) => [...part][0] ?? '')
    .join('')
    .toLocaleUpperCase();
  return { kind: 'user', name, initials: initials || '??' };
}

export function toUiJob(job: ContractJob, lastRun: ContractRun | undefined): Job {
  return {
    id: str(job.id),
    name: str(job.name),
    type: asJobType(job.options?.type ?? job.labels?.['graal.systems/type']),
    status: asRunStatus(lastRun?.status),
    lastRunNumber: num(lastRun?.metadata?.['number']) ?? 0,
    lastRunAt: str(lastRun?.created, str(job.updated)),
    durationSec: num(lastRun?.metadata?.['duration_seconds']),
    schedule: cronOf(job.schedule)?.cron_expression ?? null,
    owner: ownerOf(lastRun, str(job.owner, '—')),
  };
}

export function toUiRun(run: ContractRun, jobName: string, project: string): Run {
  return {
    id: str(run.id),
    number: num(run.metadata?.['number']) ?? 0,
    jobName,
    project,
    status: asRunStatus(run.status),
    startedAt: str(run.created),
    elapsedSec: num(run.metadata?.['duration_seconds']) ?? 0,
    image: str(run.metadata?.['image'], '—'),
    resources: str(run.metadata?.['resources'], '—'),
    instanceType: str(run.metadata?.['instance_type'], '—'),
    attempt: str(run.metadata?.['attempt'], '1 / 1'),
    schedule: null,
    triggeredBy: ownerOf(run, str(run.owner, '—')),
  };
}

// --- calls -----------------------------------------------------------------

/** `GET /modules` (ADR 0130): the add-on modules the server has loaded. */
export type ContractPlatformModules = {
  extension_api: number;
  modules: { id: string; name: string; version: string; features: string[] }[];
};

/** A server from before ADR 0130 (404) has no module, like one that switches the operation off (501). */
export const listPlatformModules = (signal?: AbortSignal) =>
  apiFetch<ContractPlatformModules>({ url: '/modules', method: 'GET', signal }).catch(
    (error: unknown): ContractPlatformModules => {
      if (error instanceof ApiError && (error.status === 404 || error.status === 501))
        return { extension_api: 0, modules: [] };
      throw error;
    },
  );

export const listTenants = (signal?: AbortSignal) =>
  apiFetch<ContractTenant[]>({ url: '/tenants', method: 'GET', signal });

/** `GET /projects` returns a **bare array** per the contract (also measured on graal-api): `toPage` normalizes it. */
export const listProjects = (signal?: AbortSignal) =>
  apiFetch<ContractProject[] | SpringPage<ContractProject>>({ url: '/projects', method: 'GET', signal }).then(
    (payload): NormalizedPage<ContractProject> => toPage(payload),
  );

export const getProject = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ContractProject>({ url: `/projects/${projectId}`, method: 'GET', signal });

export const getProjectStats = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunStats>({ url: `/projects/${projectId}/stats`, method: 'GET', signal });

export const listJobs = (projectId: string, params: { page?: number; size?: number }, signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractJob>>({
    url: `/projects/${projectId}/jobs`,
    method: 'GET',
    params,
    signal,
  }).then((payload): NormalizedPage<ContractJob> => toPage(payload));

/** Row of `GET /projects/{id}/runs`: `RunWithJob` composite, in the contract as in the backend. */
export type ContractRunWithJob = { run?: ContractRun; job?: ContractJob };

/** Number of runs requested for the overview and the job list (`number` is required). */
export const PROJECT_RUNS_LIMIT = 50;

/**
 * `GET /projects/{id}/runs` (`findLatestRunsByProjectId`) returns `{run, job}` rows — media type
 * `jobrun-with-job`, `ProjectHandler` — and requires `number` (otherwise the backend falls back to 5). The
 * console read these rows as flat runs: invisible as long as no run existed live
 * (J3-13), wrong from the first one. We flatten here, once.
 */
export const listProjectRuns = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunWithJob[]>({
    url: `/projects/${projectId}/runs`,
    method: 'GET',
    params: { number: PROJECT_RUNS_LIMIT },
    signal,
  }).then((rows): ContractRun[] =>
    (rows ?? []).flatMap((row) => (row.run ? [{ ...row.run, job_id: row.run.job_id ?? row.job?.id }] : [])),
  );

export const listJobRuns = (jobId: string, signal?: AbortSignal) =>
  apiFetch<ContractRun[]>({ url: `/jobs/${jobId}/runs`, method: 'GET', signal });

export const getRun = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractRun>({ url: `/jobs/${jobId}/runs/${runId}`, method: 'GET', signal });

/**
 * Body of `POST /jobs/{jobId}/runs`. `infrastructure_id` is not optional in practice:
 * without it (or `device_id`), `JobManager#createRunForJob` answers **400 `MISSING_PARAMETER`**
 * (`infrastructure_id`). The console sent `{}`: the "Exécuter" button could only fail.
 * We resolve it with `useRunLauncher` (tenant infrastructure, implicit if there is only one).
 */
export type CreateRunInput = {
  infrastructure_id: string;
  name?: string;
  parameters?: string[];
  /** Instance type chosen at launch (F4.2): replaces the job's one for THIS run. */
  instance_type?: string;
};

export const createRun = (jobId: string, input: CreateRunInput) =>
  apiFetch<ContractRun>({ url: `/jobs/${jobId}/runs`, method: 'POST', data: input, resource: 'jobrun' });

/** The contract cursor travels in the `X-Cursor` header, not in the body. */
export async function getRunLogs(
  jobId: string,
  runId: string,
  cursor: string | undefined,
  signal?: AbortSignal,
): Promise<{ entries: ContractLogEntry[]; cursor: string | undefined }> {
  const { data, response } = await apiRequest<ContractLogEntry[]>({
    url: `/jobs/${jobId}/runs/${runId}/logs`,
    method: 'GET',
    ...(cursor ? { params: { cursor } } : {}),
    signal,
  });
  return { entries: data ?? [], cursor: response.headers.get('X-Cursor') ?? undefined };
}

// --- run detail: events, metrics, files, cancellation ----------

/** `GET /jobs/{jobId}/runs/{runId}/events` (`findEventsByJobIdAndRunId`) — tableau nu d'`Event`. */
export const listRunEvents = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractEvent[]>({ url: `/jobs/${jobId}/runs/${runId}/events`, method: 'GET', signal });

/** Contract `Metric`: an `{at, value}` point of a series. */
/** `resolution: 'hour'`: point from the hourly rollup (beyond 7 days); absent: 30 s reading. */
export type ContractMetric = { at?: string; value?: number; resolution?: string };

/**
 * `GET /jobs/{jobId}/runs/{runId}/metrics?metric=…&from=…&to=…` (`getMetricsForRun`). `metric` is
 * required. The backend falls back to the last hour without `from`/`to`: we pass the run window.
 * Today the metrics adapter is switched off (`DisabledAdapters`): 501 `feature_disabled`,
 * which the tab shows as "feature unavailable".
 */
export const getRunMetrics = (
  jobId: string,
  runId: string,
  params: { metric: string; from?: string | undefined; to?: string | undefined },
  signal?: AbortSignal,
) =>
  apiFetch<ContractMetric[]>({
    url: `/jobs/${jobId}/runs/${runId}/metrics`,
    method: 'GET',
    params,
    signal,
  });

/** `GET /jobs/{jobId}/runs/{runId}/files` (`getRunFiles`) — names of the files attached to the run. */
export const listRunFiles = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<string[]>({ url: `/jobs/${jobId}/runs/${runId}/files`, method: 'GET', signal });

/** `GET /jobs/{jobId}/runs/{runId}/files/{filename}` (`getFile`) — raw content. */
export const getRunFile = (jobId: string, runId: string, filename: string) =>
  apiFetch<Blob>({
    url: `/jobs/${jobId}/runs/${runId}/files/${encodeURIComponent(filename)}`,
    method: 'GET',
    responseType: 'blob',
  });

/**
 * `GET /jobs/{jobId}/runs/{runId}/logs/download` (`downloadLogs`) — the full log as text, read
 * server side (run archive, otherwise pods): the screen only keeps the last 100,000 lines.
 */
export const downloadRunLogs = (jobId: string, runId: string) =>
  apiFetch<Blob>({
    url: `/jobs/${jobId}/runs/${runId}/logs/download`,
    method: 'GET',
    responseType: 'blob',
  });

/**
 * `PATCH /jobs/{jobId}/runs/{runId}` — JSON Patch. Cancel = `replace /status` → `killed`: this is
 * the legacy `kill()`, and `JobManager#internalUpdateRun` then cleans up the run (`cleanForRun`)
 * without touching the status, which the event observer will then move forward.
 */
export const patchRun = (jobId: string, runId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractRun>({ url: `/jobs/${jobId}/runs/${runId}`, method: 'PATCH', data: operations });

// --- identity and permissions -----------------------------------------------------

export type ContractUser = {
  id?: string;
  username?: string;
  firstname?: string;
  lastname?: string;
  email?: string;
};

/** `GET /me` — current principal, used as `principal_id` by the `Can` pattern. */
export const getCurrentUser = (signal?: AbortSignal) =>
  apiFetch<ContractUser>({ url: '/me', method: 'GET', signal });

/**
 * `GET /permissions` (`findPermissions`) — effective permissions of a principal on a
 * resource. All 4 parameters are **required** by the contract.
 */
export const listPermissions = (
  resourceType: string,
  resourceId: string,
  principalType: string,
  principalId: string,
  signal?: AbortSignal,
) =>
  apiFetch<string[]>({
    url: '/permissions',
    method: 'GET',
    params: {
      resource_type: resourceType,
      resource_id: resourceId,
      principal_type: principalType,
      principal_id: principalId,
    },
    signal,
  });

// --- projects ----------------------------------------------------------------

export type CreateProjectInput = {
  name: string;
  description?: string;
  badge?: string;
  labels?: Record<string, string>;
};

/**
 * `resource: 'project'`: the backend requires `Content-Type: application/vnd.graal.systems.v1.project+json`
 * (`RequestPredicates.contentType`), otherwise the route is not found (404). True for every write.
 */
export const createProject = (input: CreateProjectInput) =>
  apiFetch<ContractProject>({ url: '/projects', method: 'POST', data: input, resource: 'project' });

/**
 * `PATCH /projects/{projectId}` (`updateProject`) — JSON Patch: name, description, marker (`badge`),
 * labels (`R2dbcProjectRepositoryAdapterImpl#updateProject` writes them all). `/project/edit` permission.
 */
export const patchProject = (projectId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractProject>({
    url: `/projects/${encodeURIComponent(projectId)}`,
    method: 'PATCH',
    data: operations,
  });

/**
 * `DELETE /projects/{projectId}` (`deleteProjectById`) — 202; the project's jobs, runs, workflows and
 * assignments go with it (`ProjectManager#deleteProjectById`). `/project/delete` permission; a locked
 * project is refused with 400 `PROJECT_LOCKED`.
 */
export const deleteProject = (projectId: string) =>
  apiFetch<void>({ url: `/projects/${encodeURIComponent(projectId)}`, method: 'DELETE' });

// --- job: detail, statistics, editing ------------------------------------

export const getJob = (jobId: string, signal?: AbortSignal) =>
  apiFetch<ContractJob>({ url: `/jobs/${jobId}`, method: 'GET', signal });

export const getJobStats = (jobId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunStats>({ url: `/jobs/${jobId}/stats`, method: 'GET', signal });

/** `PATCH /jobs/{jobId}` — RFC 6902 JSON Patch, never a full PUT (rule 5 of web/CLAUDE.md). */
export const patchJob = (jobId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractJob>({ url: `/jobs/${jobId}`, method: 'PATCH', data: operations });

// --- alerts of a job (workstream P2 "product alerts", 2026-10-19) ----------------------------

/** `WebHookNotification`: `id` and `secret` are set by the server; the secret is returned only once. */
export type ContractWebhookNotification = {
  type: 'webhook';
  id?: string;
  url?: string;
  method?: string;
  headers?: Record<string, string>;
  /** Returned ONCE, in the response of the write that created the notification; never read back. */
  secret?: string;
  include_log_tail?: boolean;
};
export type ContractMailNotification = { type: 'mail'; to?: string; subject?: string };
export type ContractEventHubNotification = { type: 'eventhub'; connection_string?: string; data?: string };
/** The other contract types (`ai`: never implemented, 501) are not edited here. */
export type ContractAlertNotification =
  | ContractWebhookNotification
  | ContractMailNotification
  | ContractEventHubNotification
  | { type: string; [key: string]: unknown };
export const NOTIFICATION_EVENTS = ['on_start', 'on_success', 'on_failure'] as const;
export type NotificationEvent = (typeof NOTIFICATION_EVENTS)[number];
export type ContractAlertNotifications = Partial<Record<NotificationEvent, ContractAlertNotification[]>>;

/** `NotificationDelivery`: an alert delivery, retries included. */
export type ContractNotificationDelivery = {
  id?: string;
  source_kind?: 'job' | 'workflow' | string;
  source_id?: string;
  run_id?: string;
  notification_id?: string;
  type?: 'webhook' | 'mail' | 'eventhub' | string;
  event?: string;
  outcome?: 'delivered' | 'failed' | 'blocked' | string;
  attempts?: number;
  status_code?: number;
  error?: string;
  destination?: string;
  duration_ms?: number;
  created?: string;
};

/**
 * Replaces a job's alerts: ONE JSON Patch operation `add /notifications` (RFC 6902: `add`
 * replaces the existing value). Already known webhooks keep their `id` (and hence their secret);
 * a new one receives an `id` and a secret, returned in the response and nowhere else. The response
 * never enters the cache: the caller invalidates the job query, re-read without the secret.
 */
export const setJobNotifications = (jobId: string, notifications: ContractAlertNotifications) =>
  patchJob(jobId, [{ op: 'add', path: '/notifications', value: notifications }]);

/** `findJobNotificationDeliveries` — the latest deliveries, newest first. */
export const listJobNotificationDeliveries = (jobId: string, signal?: AbortSignal) =>
  apiFetch<ContractNotificationDelivery[]>({
    url: `/jobs/${jobId}/notification-deliveries`,
    method: 'GET',
    headers: { Accept: 'application/json' },
    signal,
  });

// --- workflows --------------------------------------------------------------

/**
 * `CronSchedule.catch_up` (2026-10-10): what the scheduler does with the due times missed while
 * it was stopped — `none` (ignore them), `last` (replay the most recent, the default), `all`
 * (replay each one).
 */
export const CATCH_UP_POLICIES = ['none', 'last', 'all'] as const;
export type CatchUpPolicy = (typeof CATCH_UP_POLICIES)[number];
export const DEFAULT_CATCH_UP: CatchUpPolicy = 'last';
export const isCatchUpPolicy = (value: unknown): value is CatchUpPolicy =>
  typeof value === 'string' && (CATCH_UP_POLICIES as readonly string[]).includes(value);

/**
 * Contract `CronSchedule`. `infrastructure_id` is not optional in practice: a scheduled job or
 * workflow creates its runs ON ITS OWN, and without infrastructure (or device) every due time ends
 * in 400 `MISSING_PARAMETER`. The job definition form rebuilt this schedule as
 * `{type, cron_expression}`: it lost `infrastructure_id` and `timezone` on every save
 * (fixed on 2026-10-10, `scheduleFromValues`).
 */
export type ContractCronSchedule = {
  type: 'cron';
  cron_expression?: string;
  timezone?: string;
  infrastructure_id?: string;
  device_id?: string;
  catch_up?: CatchUpPolicy;
};
export type ContractSchedule = { type: 'once' } | ContractCronSchedule;

/** The cron schedule of a resource, or nothing (manual, absent). */
export const cronOf = (schedule: { type?: string } | undefined | null): ContractCronSchedule | undefined =>
  schedule?.type === 'cron' ? (schedule as ContractCronSchedule) : undefined;

/** Default time zone of a schedule created by the console (that of the job wizard). */
export const DEFAULT_TIMEZONE = 'Europe/Paris';

/**
 * Flat values of a schedule form → contract `Schedule`. Starts from the EXISTING schedule
 * (`previous`): what the form does not edit (`device_id`, `timezone`) is kept, and the
 * JSON Patch only emits what changed. An empty value does not erase the existing one.
 */
export function scheduleFromValues(
  values: {
    scheduleType?: unknown;
    cronExpression?: unknown;
    infrastructureId?: unknown;
    timezone?: unknown;
    catchUp?: unknown;
  },
  previous: { type?: string } | undefined | null,
): ContractSchedule {
  if (values.scheduleType !== 'cron') return { type: 'once' };
  const before = cronOf(previous);
  const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
  const infrastructure = text(values.infrastructureId) || before?.infrastructure_id;
  // An existing cron without a time zone stays so (the scheduler then takes its own); a NEW cron
  // gets that of the job wizard.
  const timezone = text(values.timezone) || before?.timezone || (before ? undefined : DEFAULT_TIMEZONE);
  // `last` is the contract default: it is only written on an existing cron if it was already there,
  // so that a save without a policy change emits no extra operation.
  const catchUp = isCatchUpPolicy(values.catchUp) ? values.catchUp : before?.catch_up;
  const writeCatchUp =
    catchUp !== undefined && (catchUp !== DEFAULT_CATCH_UP || !before || before.catch_up !== undefined);
  return {
    ...before,
    type: 'cron',
    cron_expression: text(values.cronExpression),
    ...(timezone ? { timezone } : {}),
    ...(infrastructure ? { infrastructure_id: infrastructure } : {}),
    ...(writeCatchUp ? { catch_up: catchUp } : {}),
  };
}

/**
 * Contract `Task` (union discriminated by `type`). The console keeps it OPEN: a type or a field
 * it does not know is kept as is on save (graph editor, ADR 0102).
 * `JobTask` carries `ref` (the launched job), `ScriptTask` `script`. Since 2026-10-10, each step can
 * be retried: `retries` (0-10) new attempts, spaced by `retry_delay_seconds` (10 by default).
 */
export type ContractTask = {
  name?: string;
  type?: string;
  depends?: string[];
  description?: string;
  ref?: string;
  script?: string;
  retries?: number;
  retry_delay_seconds?: number;
  timeout_seconds?: number;
  trigger_rule?: 'all_success' | 'all_done' | 'one_failed' | string;
  /**
   * Expression (closed condition grammar) that must be true for the step to succeed: `http`
   * since ADR 0102 (reads `response.*`), `job` and `script` since 2026-11-05 (added to the console
   * contract, the backend sets it in parallel on `JobTask` / `ScriptTask`).
   */
  success_condition?: string;
  /** ADR 0102: fan-out (template that renders a JSON array), `max_parallel` at a time. */
  for_each?: string;
  max_parallel?: number;
  lock?: string;
  infrastructure_id?: string;
  device_id?: string;
  /** Where the editor draws the step (`TaskPosition`); no effect on execution. */
  position?: { x?: number; y?: number };
  [field: string]: unknown;
};

/** `WorkflowInput` (ADR 0102): a declared parameter, checked and completed at each launch. */
export const WORKFLOW_INPUT_TYPES = ['string', 'number', 'boolean', 'json', 'date'] as const;
export type WorkflowInputType = (typeof WORKFLOW_INPUT_TYPES)[number];
export type ContractWorkflowInput = {
  name: string;
  type?: WorkflowInputType | string;
  default?: string;
  description?: string;
  required?: boolean;
  enum?: string[];
};

export type ContractWorkflow = {
  id?: string;
  name?: string;
  description?: string;
  project_id?: string;
  /** Execution identity of the workflow (contract `Workflow` schema). */
  identity_id?: string;
  created?: string;
  updated?: string;
  schedule?: ContractSchedule;
  tasks?: ContractTask[];
  labels?: Record<string, string>;
  /** Declared parameters (ADR 0102, 64 at most). */
  inputs?: ContractWorkflowInput[];
  /** Steps in flight at once in ONE run (1-256, ADR 0102); absent: no cap. */
  max_parallel_tasks?: number;
  /** Active runs of the workflow (lot L2); beyond that, a manual launch receives 409. */
  max_active_runs?: number;
  [field: string]: unknown;
};

export const listWorkflows = (
  projectId: string,
  params: { page?: number; size?: number },
  signal?: AbortSignal,
) =>
  apiFetch<SpringPage<ContractWorkflow>>({
    url: `/projects/${projectId}/workflows`,
    method: 'GET',
    params,
    signal,
  }).then((payload): NormalizedPage<ContractWorkflow> => toPage(payload));

export const createWorkflow = (projectId: string, input: ContractWorkflow) =>
  apiFetch<ContractWorkflow>({
    url: `/projects/${projectId}/workflows`,
    method: 'POST',
    data: input,
    resource: 'workflow',
  });

// --- costs ------------------------------------------------------------------

// Costs (`GET /costs`): features/admin/usage/usage-api.ts (tenant, project, job, workflow dimensions).

// --- execution infrastructures -------------------------------------------

/** Contract `Infrastructure` — what the console reads of it. */
export type ContractInfrastructure = {
  id?: string;
  name?: string;
  type?: string;
  description?: string;
  location?: string;
  country?: string;
  locked?: boolean;
};

/**
 * `GET /infrastructures` (`findInfrastructures`) — bare array. Workstream 12 delivered a
 * **global** one (empty `tenant_id`), visible to all tenants: it is the one the MCP tool
 * `run_job` takes by default, and the one the console takes when it is the only one.
 */
export const listInfrastructures = (signal?: AbortSignal) =>
  apiFetch<ContractInfrastructure[]>({ url: '/infrastructures', method: 'GET', signal });

// --- job form catalogs ----------------------------------------

export type ContractInstanceType = { id?: string; family?: string; cpus?: number; memory?: string };
export type ContractGraph = { id?: string; name?: string; type?: string; owner?: string };

/** `GET /instance-types` — feeds the resource selectors of the job type registry. */
export const listInstanceTypes = (signal?: AbortSignal) =>
  apiFetch<ContractInstanceType[]>({ url: '/instance-types', method: 'GET', signal });

const GRAPHS_PAGE_SIZE = 100;

/**
 * `GET /graphs` — graphs of the low-code editor, `definition` choice of the `lowcode` type. ALL pages
 * (`fetchAllPages`, 100 per page): without `size`, the server only returns 20
 * (2026-10-31, the contract declared 200),
 * and a graph beyond that was missing from the selector.
 */
export const listGraphs = (signal?: AbortSignal): Promise<NormalizedPage<ContractGraph>> =>
  fetchAllPages((page) =>
    apiFetch<SpringPage<ContractGraph> | ContractGraph[]>({
      url: '/graphs',
      method: 'GET',
      params: { page, size: GRAPHS_PAGE_SIZE },
      signal,
    }),
  );

// --- workflow: detail, statistics, runs, events -----------------------

export type ContractWorkflowRun = {
  id?: string;
  workflow_id?: string;
  project_id?: string;
  infrastructure_id?: string;
  name?: string;
  description?: string;
  status?: string;
  owner?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
};

/**
 * Contract `Event`. The legacy (`workflow-run-details.component.ts`) distinguishes the events
 * of the run itself from those of a step by `metadata.step`: no dedicated field in the contract.
 */
export type ContractEvent = {
  id?: string;
  object_type?: string;
  object_id?: string;
  type?: string;
  message?: string;
  at?: string;
  metadata?: Record<string, unknown>;
};

export const getWorkflow = (workflowId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflow>({ url: `/workflows/${workflowId}`, method: 'GET', signal });

/** `PATCH /workflows/{workflowId}` — RFC 6902 JSON Patch, never a full PUT. */
export const patchWorkflow = (workflowId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractWorkflow>({ url: `/workflows/${workflowId}`, method: 'PATCH', data: operations });

export const deleteWorkflow = (workflowId: string) =>
  apiFetch<void>({ url: `/workflows/${workflowId}`, method: 'DELETE' });

export const getWorkflowStats = (workflowId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunStats>({ url: `/workflows/${workflowId}/stats`, method: 'GET', signal });

/** Bare array per the contract (neither `page` nor `size`): the screen paginates in memory. */
export const listWorkflowRuns = (workflowId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRun[]>({ url: `/workflows/${workflowId}/runs`, method: 'GET', signal });

/** Same requirement as for a job: `WorkflowManager#createRun` refuses a run without infrastructure (400). */
export const createWorkflowRun = (
  workflowId: string,
  input: { infrastructure_id: string; name?: string; parameters?: string[] },
) =>
  apiFetch<ContractWorkflowRun>({
    url: `/workflows/${workflowId}/runs`,
    method: 'POST',
    data: input,
    resource: 'workflowrun',
  });

export const getWorkflowRun = (workflowId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRun>({
    url: `/workflows/${workflowId}/runs/${runId}`,
    method: 'GET',
    signal,
  });

/** Stopping a run: `replace /status` → `killed`, exactly the legacy `kill()`. */
export const patchWorkflowRun = (workflowId: string, runId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractWorkflowRun>({
    url: `/workflows/${workflowId}/runs/${runId}`,
    method: 'PATCH',
    data: operations,
  });

export const deleteWorkflowRun = (workflowId: string, runId: string) =>
  apiFetch<void>({ url: `/workflows/${workflowId}/runs/${runId}`, method: 'DELETE' });

export const listWorkflowRunEvents = (workflowId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractEvent[]>({
    url: `/workflows/${workflowId}/runs/${runId}/events`,
    method: 'GET',
    signal,
  });

// --- low-code editor: graphs and code generation ------------------------

/**
 * The contract `Graph` schema has **no field for nodes and edges**: the legacy
 * stores them in `metadata.flow` (and the preview in `metadata.preview`), see
 * `draw/draw.service.ts#createPatchDraftJob`. We take up the same convention, for lack of better —
 * it is a gap in the contract, reported in the porting report.
 */
export type ContractGraphDetail = ContractGraph & {
  description?: string;
  version?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
};

export const getGraph = (graphId: string, signal?: AbortSignal) =>
  apiFetch<ContractGraphDetail>({ url: `/graphs/${graphId}`, method: 'GET', signal });

export const createGraph = (input: ContractGraphDetail) =>
  apiFetch<ContractGraphDetail>({ url: '/graphs', method: 'POST', data: input, resource: 'graph' });

export const patchGraph = (graphId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractGraphDetail>({ url: `/graphs/${graphId}`, method: 'PATCH', data: operations });

export const deleteGraph = (graphId: string) =>
  apiFetch<void>({ url: `/graphs/${graphId}`, method: 'DELETE' });

/**
 * The "Export" button of act 3 — `POST /code?download&source=etl&destination=<langage>`
 * (`downloadCode`), multipart: the low-code DAG as an attachment, a zip archive in return.
 *
 * The contract also describes `POST /tasks/actions` (`applyTask`), which the legacy called from
 * `draw.component.ts`. Measured on 2026-09-25: **the monolith does not expose it** (404) — that
 * route was that of the low-code service, reached directly by the old ingress. The path that
 * exists is the `code` module → `EtlInterpreter` → low-code `/tasks/actions`: 200, zip of
 * 1,264 bytes (`src/code.py` PySpark). So that is the one we call. `source` is `etl`
 * (`EtlInterpreter.isSupported`), `destination` the language (`LowCodeLanguages`).
 */
export const exportGraphCode = (dag: unknown, language: string) => {
  const form = new FormData();
  form.append('file', new Blob([JSON.stringify(dag)], { type: 'application/json' }), 'dag.json');
  return apiFetch<Blob>({
    url: '/code?download',
    method: 'POST',
    params: { source: 'etl', destination: language },
    body: form,
    responseType: 'blob',
  });
};

// --- governance: roles, assignments, audit, notifications (act 7b) -----

export type ContractRole = {
  id?: string;
  name?: string;
  type?: string;
  tenant_id?: string;
  description?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown> | null;
};

export type ContractRoleAssignment = {
  id?: string;
  resource_id?: string;
  resource_type?: string;
  principal_type?: string;
  principal_id?: string;
  role_id?: string;
  tenant_id?: string;
  created?: string;
  updated?: string;
  /** The assignment grants nothing from this instant on; absent: permanent. */
  expires_at?: string;
  /** Response only: present and true past `expires_at`. */
  expired?: boolean;
};

export type ContractIdentity = {
  id?: string;
  type?: string;
  name?: string;
  description?: string;
  locked?: boolean;
  created?: string;
  updated?: string;
};

/**
 * REAL shape of `GET /assignments` (media type `roleprincipalassignment`, measured on
 * 2026-09-25): a composite row `{assignment, role, principal}`, not the flat `RoleAssignment`
 * the contract describes. The `principal` is a `User` or an `Identity` according to
 * `assignment.principal_type` (`user` | `identity` | `group`). Gap reported in J3-13.
 */
export type ContractAssignmentRow = {
  assignment?: ContractRoleAssignment;
  role?: ContractRole;
  principal?: (ContractUser & ContractIdentity) | null;
};

/** Contract `AuditLog`: to date, only sign-ins (`type: 'login'`). */
export type ContractAuditLog = {
  type?: string;
  ip?: string;
  location?: { country?: string; city?: string } | null;
  user?: ContractUser;
  created?: string;
};

/**
 * Notification as the backend carries it (`graal.systems.notification.Notification`):
 * `{icon, to, subject, body, vars}`. The contract `Notification` schema describes something else
 * (a mail/webhook channel configuration) — gap reported. Convention with the MCP server:
 * `icon: 'agent'` and `vars.actor` = the agent's identity (`agent-mcp`).
 */
export type ContractNotification = {
  /** Given by the server, and growing with each writing. */
  id?: number;
  /** The organization it was written in, given by the server. */
  tenant_id?: string;
  /** Who sent it through the API, set by the server. Absent: the platform wrote it. */
  sender?: { type: string; id: string; name: string };
  icon?: string;
  to?: string;
  subject?: string;
  body?: string;
  vars?: Record<string, unknown>;
  /** When the server wrote it (ISO 8601). */
  created?: string;
  /** Path of a console page inside the organization; check it before following (`consolePath`). */
  link?: string;
};

export const listRoles = (signal?: AbortSignal) =>
  apiFetch<ContractRole[]>({ url: '/roles', method: 'GET', signal });

export const getRole = (roleId: string, signal?: AbortSignal) =>
  apiFetch<ContractRole>({ url: `/roles/${roleId}`, method: 'GET', signal });

/** `GET /roles/{id}/permissions` — array of patterns (`/*`, `/job/*`, `/project/read`…). */
export const listRolePermissions = (roleId: string, signal?: AbortSignal) =>
  apiFetch<string[]>({ url: `/roles/${roleId}/permissions`, method: 'GET', signal });

/** `GET /permissions/catalog` — the permissions a custom role may carry (`/tenant/admin` only). */
export const listPermissionCatalogue = (signal?: AbortSignal) =>
  apiFetch<string[]>({ url: '/permissions/catalog', method: 'GET', signal });

/** `PUT /roles/{id}/permissions` replaces the whole list of a custom role; holders are affected at once. */
export const replaceRolePermissions = (roleId: string, permissions: string[]) =>
  apiFetch<string[]>({ url: `/roles/${roleId}/permissions`, method: 'PUT', data: permissions });

export type CreateRoleInput = { name: string; description?: string; type?: string; permissions?: string[] };

export const createRole = (input: CreateRoleInput) =>
  apiFetch<ContractRole>({ url: '/roles', method: 'POST', data: input, resource: 'role' });

export const deleteRole = (roleId: string) => apiFetch<void>({ url: `/roles/${roleId}`, method: 'DELETE' });

/**
 * The `principal` of a row is read from the database by `RoleManager#principalOf` WITHOUT the masking of
 * `UserManager` (`password`); an Application keeps `remote_application_secret` in it. Redacted here,
 * for all assignment reads (lot L4, `redact.ts`).
 */
const withoutPrincipalSecrets = (rows: ContractAssignmentRow[] | undefined): ContractAssignmentRow[] =>
  (rows ?? []).map((row) => (row.principal ? { ...row, principal: redact(row.principal) } : row));

const assignmentsOf = (filter: { resourceType: string; resourceId: string }, signal?: AbortSignal) =>
  apiFetch<ContractAssignmentRow[]>({
    url: '/assignments',
    method: 'GET',
    params: { resource_type: filter.resourceType, resource_id: filter.resourceId },
    signal,
  }).then(withoutPrincipalSecrets);

/**
 * The tenant's assignments. Without a filter, this is the legacy call (`findRoleAssignments(null, null)`)
 * — and it is **broken on the backend side**:
 *
 * ```
 * GET /api/v1/assignments            → 400 {"code":"UNKNOWN"}
 * log: RoleManager : Unknown principal type client
 * GET /api/v1/assignments?resource_type=project&resource_id=<id> → 200
 * ```
 *
 * `RoleManager` can only resolve `user`, `identity` and `group`; a single assignment held
 * by an OAuth **client** (there is one in this database since a runner was provisioned)
 * makes the WHOLE list fail. This is exactly the situation of act 7b, where `agent-mcp`
 * will hold a role: the Assignments screen would be red on demo day.
 *
 * Fallback, as long as the backend is not fixed: we query **per resource** (the tenant, then
 * each project), which answers 200. It is more requests and it does not see the assignments
 * held by a job or a workflow — this is said on screen and in `docs/handoff/J3-13.md`.
 * The day the global list answers, the fallback no longer triggers: nothing to undo.
 */
export async function listAssignments(
  filter?: { resourceType: string; resourceId: string } | undefined,
  signal?: AbortSignal,
): Promise<ContractAssignmentRow[]> {
  if (filter) return assignmentsOf(filter, signal);
  try {
    return await apiFetch<ContractAssignmentRow[]>({ url: '/assignments', method: 'GET', signal }).then(
      withoutPrincipalSecrets,
    );
  } catch (error) {
    // 401: the session must be redone, the fallback would change nothing. 403 (since backend debt 13,
    // 2026-10-02; it was a 400 UNAUTHORIZED): no permission on the GLOBAL list — the
    // per-resource fallback shows what the caller can see, as before.
    if (!(error instanceof ApiError) || error.status === 401) throw error;
    const tenantId = getCurrentTenant();
    const projects = await listProjects(signal);
    const scopes = [
      ...(tenantId ? [{ resourceType: 'tenant', resourceId: tenantId }] : []),
      ...projects.items
        .map((project) => project.id)
        .filter((id): id is string => Boolean(id))
        .map((id) => ({ resourceType: 'project', resourceId: id })),
    ];
    const perScope = await Promise.all(
      // A failing resource must not take the others down: the fallback is already a degraded
      // situation, it must not also be all-or-nothing.
      scopes.map((scope) => assignmentsOf(scope, signal).catch(() => [] as ContractAssignmentRow[])),
    );
    return perScope.flat();
  }
}

export const createAssignment = (input: ContractRoleAssignment) =>
  apiFetch<ContractRoleAssignment>({
    url: '/assignments',
    method: 'POST',
    data: input,
    resource: 'assignment',
  });

/** The revocation of act 7b: one `DELETE` per assignment (no bulk deletion in the contract). */
export const deleteAssignment = (assignmentId: string) =>
  apiFetch<void>({ url: `/assignments/${assignmentId}`, method: 'DELETE' });

export const listAuditLogs = (signal?: AbortSignal) =>
  apiFetch<ContractAuditLog[]>({ url: '/auditlogs', method: 'GET', signal });

/**
 * `GET /identities` — the backend returns `secret` UNSEALED to an administrator (`Views.Internal`,
 * `IdentityManager#findIdentities` → `open`): redacted before the cache (lot L4, `redact.ts`).
 */
export const listIdentities = (signal?: AbortSignal) =>
  apiFetch<ContractIdentity[]>({ url: '/identities', method: 'GET', signal }).then(redactAll);

/** `GET /notifications` — those of the current user (the backend refuses a machine token: 401). */
export const listNotifications = (signal?: AbortSignal, size?: number) =>
  apiFetch<ContractNotification[]>({
    url: '/notifications',
    method: 'GET',
    ...(size ? { params: { size } } : {}),
    signal,
  });

// --- orchestration (2026-10-10): step attempts, backfills, triggers ------------------

/**
 * The orchestration operations (backend `OrchestrationRestApiConfig`) are declared as
 * `application/json` in the contract, without a `vnd` media type, and their router sets no media predicate.
 * We name this media type in `Accept` anyway: it is the one the contract declares, and the MSW mock
 * checks it. Writes are sent as `application/json` (no `resource`), edits as JSON Patch.
 */
const PLAIN_JSON = { Accept: 'application/json' } as const;

/**
 * `WorkflowRunStep`: an attempt of a step of a workflow run (a retried step has several;
 * an item of a `for_each` is a row `<step>[i]`). Since ADR 0102: `outputs` (what the
 * attempt produced, read by downstream templates) and `progress` (where a waiting step stands).
 */
export type ContractWorkflowRunStep = {
  task_name?: string;
  attempt?: number;
  job_id?: string;
  job_run_id?: string;
  status?: 'starting' | 'running' | 'succeeded' | 'failed' | 'skipped' | string;
  error?: string;
  outputs?: Record<string, unknown>;
  progress?: string;
  created?: string;
  updated?: string;
};

/** `GET /workflows/{workflowId}/runs/{runId}/steps` (`findWorkflowRunSteps`) — tableau nu. */
export const listWorkflowRunSteps = (workflowId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRunStep[]>({
    url: `/workflows/${workflowId}/runs/${runId}/steps`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

/** `WorkflowStepDecision`: the decision on a waiting `approval` step. */
export type ContractWorkflowStepDecision = { approved: boolean; comment?: string };

/**
 * `decideWorkflowRunStep` (ADR 0102) — 200 with the decided attempt; 409 `workflow_step_not_waiting`
 * when the step is not waiting for a decision, 403 outside the `approvers`. Body as `application/json`.
 */
export const decideWorkflowRunStep = (
  workflowId: string,
  runId: string,
  taskName: string,
  decision: ContractWorkflowStepDecision,
) =>
  apiFetch<ContractWorkflowRunStep>({
    url: `/workflows/${workflowId}/runs/${runId}/steps/${encodeURIComponent(taskName)}/decision`,
    method: 'POST',
    data: decision,
    headers: PLAIN_JSON,
  });

/** `WorkflowValidation`: `valid`, the refusal reasons, and the steps by depth. */
export type ContractWorkflowValidation = { valid?: boolean; errors?: string[]; levels?: string[][] };

/**
 * `validateWorkflow` (ADR 0102) — the full validation of a definition, WITHOUT writing: always 200
 * when the project can be read. The graph editor calls it (debounced) on every change.
 */
export const validateWorkflow = (projectId: string, workflow: ContractWorkflow, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowValidation>({
    url: `/projects/${projectId}/workflows/validate`,
    method: 'POST',
    data: workflow,
    headers: PLAIN_JSON,
    signal,
  });

/** `WorkflowRevision` (ADR 0102 §6): a saved definition; `definition` only when reading ONE revision. */
export type ContractWorkflowRevision = {
  workflow_id?: string;
  revision?: number;
  created?: string;
  author?: string;
  name?: string;
  tasks_count?: number;
  definition?: ContractWorkflow;
};

/** `findWorkflowRevisions` — newest first, without their definition; same permission as reading the workflow. */
export const listWorkflowRevisions = (workflowId: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRevision[]>({
    url: `/workflows/${workflowId}/revisions`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

/** `findWorkflowRevision` — a revision with its definition (a `Workflow`). */
export const getWorkflowRevision = (workflowId: string, revision: number, signal?: AbortSignal) =>
  apiFetch<ContractWorkflowRevision>({
    url: `/workflows/${workflowId}/revisions/${revision}`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

export type BackfillKind = 'job' | 'workflow';

/** `Backfill`: the replay of a cron schedule over a past interval, one run per due time. */
export type ContractBackfill = {
  id?: string;
  kind?: BackfillKind;
  target_id?: string;
  start?: string;
  end?: string;
  infrastructure_id?: string;
  device_id?: string;
  max_parallel?: number;
  status?: 'running' | 'complete' | 'cancelled' | string;
  total?: number;
  pending?: number;
  launched?: number;
  succeeded?: number;
  failed?: number;
  cancelled?: number;
  created_by?: string;
  created?: string;
  updated?: string;
};

/** Body of `POST …/backfills`: `end` must not be in the future, `max_parallel` from 1 to 5. */
export type CreateBackfillInput = {
  start: string;
  end: string;
  max_parallel: number;
  infrastructure_id?: string;
};

const backfillsUrl = (kind: BackfillKind, targetId: string) => `/${kind}s/${targetId}/backfills`;

/** `findJobBackfills` / `findWorkflowBackfills` — newest first. */
export const listBackfills = (kind: BackfillKind, targetId: string, signal?: AbortSignal) =>
  apiFetch<ContractBackfill[]>({
    url: backfillsUrl(kind, targetId),
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

/** `createJobBackfill` / `createWorkflowBackfill` — 201, ou 400 `BACKFILL_INVALID` / `BACKFILL_OVERLAP`. */
export const createBackfill = (kind: BackfillKind, targetId: string, input: CreateBackfillInput) =>
  apiFetch<ContractBackfill>({
    url: backfillsUrl(kind, targetId),
    method: 'POST',
    data: input,
    headers: PLAIN_JSON,
  });

/**
 * `cancelJobBackfill` / `cancelWorkflowBackfill` — 202 with the `cancelled` backfill as body; the
 * client does not read the body of a 202 (`readBody`): the screen re-reads the list.
 */
export const cancelBackfill = (kind: BackfillKind, targetId: string, backfillId: string) =>
  apiFetch<ContractBackfill | undefined>({
    url: `${backfillsUrl(kind, targetId)}/${backfillId}`,
    method: 'DELETE',
    headers: PLAIN_JSON,
  });

export const TRIGGER_TYPES = ['run_completed', 'object_created', 'webhook'] as const;
export type TriggerType = (typeof TRIGGER_TYPES)[number];
export const TRIGGER_END_STATUSES = ['complete', 'failed', 'killed'] as const;
export type TriggerEndStatus = (typeof TRIGGER_END_STATUSES)[number];

/** Contract `Trigger` (ADR 0046). `type` is immutable; `secret` is only returned at creation and on rotation. */
export type ContractTrigger = {
  id?: string;
  project_id?: string;
  name?: string;
  description?: string;
  enabled?: boolean;
  type?: TriggerType | string;
  target_kind?: BackfillKind;
  target_id?: string;
  infrastructure_id?: string;
  device_id?: string;
  source_kind?: 'job' | 'workflow' | 'bucket';
  source_id?: string;
  statuses?: TriggerEndStatus[];
  prefix?: string;
  secret?: string;
  /** webhook: the PUBLIC URL to call (`GRAAL_TRIGGERS_PUBLIC_URL` on the API side; default: the console). */
  hook_url?: string;
  owner?: string;
  created?: string;
  updated?: string;
  last_fired_at?: string;
};

/** `TriggerEvent`: an event seen by a trigger; it launches at most one run. */
export type ContractTriggerEvent = {
  event_key?: string;
  status?: 'pending' | 'fired' | 'failed' | 'duplicate' | string;
  run_id?: string;
  detail?: string;
  created?: string;
};

/**
 * A webhook secret must never enter the cache (rule of the Access area, `redact.ts`):
 * every READ is redacted. Creation and rotation return it to the caller, which
 * keeps it in the local state of a single screen (`TriggerSecretReveal`).
 */
export const listTriggers = (projectId: string, signal?: AbortSignal) =>
  apiFetch<ContractTrigger[]>({
    url: `/projects/${projectId}/triggers`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  }).then(redactAll);

export const getTrigger = (triggerId: string, signal?: AbortSignal) =>
  apiFetch<ContractTrigger>({
    url: `/triggers/${triggerId}`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  }).then(redact);

/** `createTrigger` — 201; for a webhook, the body carries `secret` in clear text, ONCE. */
export const createTrigger = (projectId: string, input: ContractTrigger) =>
  apiFetch<ContractTrigger>({
    url: `/projects/${projectId}/triggers`,
    method: 'POST',
    data: input,
    headers: PLAIN_JSON,
  });

/** `updateTrigger`: JSON Patch; enabling or disabling = `replace /enabled`. */
export const patchTrigger = (triggerId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractTrigger>({
    url: `/triggers/${triggerId}`,
    method: 'PATCH',
    data: operations,
    headers: PLAIN_JSON,
  }).then(redact);

/** `deleteTriggerById` — 202 without body. */
export const deleteTrigger = (triggerId: string) =>
  apiFetch<void>({ url: `/triggers/${triggerId}`, method: 'DELETE', headers: PLAIN_JSON });

/** `findTriggerEvents` — the latest events, newest first. */
export const listTriggerEvents = (triggerId: string, signal?: AbortSignal) =>
  apiFetch<ContractTriggerEvent[]>({
    url: `/triggers/${triggerId}/events`,
    method: 'GET',
    headers: PLAIN_JSON,
    signal,
  });

/** `rotateTriggerSecret` — returns the trigger with its NEW secret, once; the old one no longer signs anything. */
export const rotateTriggerSecret = (triggerId: string) =>
  apiFetch<ContractTrigger>({ url: `/triggers/${triggerId}/secret`, method: 'POST', headers: PLAIN_JSON });
