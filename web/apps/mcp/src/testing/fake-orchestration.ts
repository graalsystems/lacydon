// SPDX-License-Identifier: Apache-2.0
import { error, type FakeRequest, type FakeResponse } from './fake-api.ts';
import { fakeExtra, type ExtraContext } from './fake-extra.ts';

/**
 * Routes of the fake `graal-api` for orchestration (lot of 2026-10-10): backfills of a job or of a
 * workflow, step attempts of a workflow run, event triggers. Shapes of the contract
 * (`Backfill`, `WorkflowRunStep`, `Trigger`, `TriggerEvent`) and refusals of `BackfillManager` /
 * `TriggerManager`, in their order.
 *
 * **Stricter than the backend on one point, deliberately**: these operations declare only
 * `application/json`, and the fake refuses another `Accept` (406) or another `Content-Type` (415). The
 * real router has no media predicate; the fake thus keeps the rule "the tools set
 * `application/json`" (`JSON_MEDIA`) instead of the mutator's default `application/*+json`.
 *
 * Two other traits of the real backend, reproduced because the tools depend on them:
 * - `DELETE …/backfills/{id}` answers **202 WITH the cancelled backfill** — which the mutator does not read
 *   (`readBody` returns `undefined` on a 202): `cancel_backfill` reads it back;
 * - a webhook's `secret` is returned only at creation. The fake PLANTS one in the list
 *   (`PLANTED_TRIGGER_SECRET`, as a backend regression would): no tool must let it
 *   out.
 */

export const PLANTED_TRIGGER_SECRET = 'planted-webhook-secret-must-not-leak';

type Backfill = {
  id: string;
  kind: 'job' | 'workflow';
  target_id: string;
  start: string;
  end: string;
  infrastructure_id?: string;
  max_parallel: number;
  status: 'running' | 'complete' | 'cancelled';
  total: number;
  pending: number;
  launched: number;
  succeeded: number;
  failed: number;
  cancelled: number;
  created_by: string;
  created: string;
  updated: string;
};

type Trigger = Record<string, unknown> & {
  id: string;
  project_id: string;
  name: string;
  type: string;
  target_kind: string;
  target_id: string;
};

type State = {
  backfills: Backfill[];
  triggers: Trigger[];
  /** The webhook secrets, never returned by a read. */
  secrets: Map<string, string>;
  events: Map<string, Array<Record<string, unknown>>>;
  steps: Map<string, Array<Record<string, unknown>>>;
  /** `Accept` / `Content-Type` received by these routes, for the tests. */
  media: Array<{
    method: string;
    path: string;
    accept?: string | undefined;
    contentType?: string | undefined;
  }>;
};

function seed(now = new Date('2026-09-24T14:32:00+02:00')): State {
  const iso = (offsetMs: number) => new Date(now.getTime() - offsetMs).toISOString();
  return {
    // A backfill IN PROGRESS (August), so that `cancel_backfill` has something to stop.
    backfills: [
      {
        id: 'bkf_august',
        kind: 'job',
        target_id: 'job_8f2c',
        start: '2026-08-01T00:00:00.000Z',
        end: '2026-08-10T00:00:00.000Z',
        infrastructure_id: 'inf_k3d',
        max_parallel: 2,
        status: 'running',
        total: 10,
        pending: 6,
        launched: 4,
        succeeded: 3,
        failed: 0,
        cancelled: 0,
        created_by: 'usr_camille',
        created: iso(3_600_000),
        updated: iso(60_000),
      },
    ],
    triggers: [
      {
        id: 'trg_chain',
        project_id: 'prj_conso',
        name: 'aggregate after ingestion',
        enabled: true,
        type: 'run_completed',
        target_kind: 'workflow',
        target_id: 'wf_daily',
        infrastructure_id: 'inf_k3d',
        source_kind: 'job',
        source_id: 'job_1a7e',
        statuses: ['complete'],
        owner: 'usr_camille',
        created: iso(86_400_000 * 3),
        updated: iso(86_400_000 * 3),
        last_fired_at: iso(86_000_000),
      },
      {
        id: 'trg_hook',
        project_id: 'prj_conso',
        name: 'external rerun',
        enabled: true,
        type: 'webhook',
        target_kind: 'job',
        target_id: 'job_8f2c',
        infrastructure_id: 'inf_k3d',
        owner: 'usr_camille',
        created: iso(86_400_000 * 2),
        updated: iso(86_400_000 * 2),
      },
      {
        id: 'trg_meteo',
        project_id: 'prj_meteo',
        name: 'meteo',
        enabled: true,
        type: 'webhook',
        target_kind: 'job',
        target_id: 'job_meteo',
        owner: 'usr_lea',
        created: iso(86_400_000),
        updated: iso(86_400_000),
      },
    ],
    secrets: new Map([['trg_hook', PLANTED_TRIGGER_SECRET]]),
    events: new Map([
      [
        'trg_chain',
        [
          {
            event_key: 'run:run_1a7e_3309',
            status: 'failed',
            detail: 'Parameter infrastructure_id is mandatory',
            created: iso(172_800_000),
          },
          { event_key: 'run:run_1a7e_3310', status: 'fired', run_id: 'wfr_0001', created: iso(86_000_000) },
        ],
      ],
    ]),
    steps: new Map([
      [
        'wfr_0002',
        [
          {
            task_name: 'ingest',
            attempt: 1,
            job_id: 'job_1a7e',
            job_run_id: 'run_ingest_1',
            status: 'failed',
            error: 'exit code 1',
            created: iso(120_000),
            updated: iso(100_000),
          },
          {
            task_name: 'ingest',
            attempt: 2,
            job_id: 'job_1a7e',
            job_run_id: 'run_ingest_2',
            status: 'succeeded',
            // ADR 0102: what the step published (GRAAL_RUN_RESULTS), long enough to be shortened.
            outputs: {
              rows: 1284,
              files: Array.from(
                { length: 40 },
                (_, index) => `raw/eco2mix/2026-09-${String(index + 1).padStart(2, '0')}.csv`,
              ),
              summary: 'x'.repeat(3000),
            },
            created: iso(90_000),
            updated: iso(40_000),
          },
          {
            task_name: 'aggregate',
            attempt: 1,
            job_id: 'job_8f2c',
            job_run_id: 'run_aggregate_1',
            status: 'running',
            created: iso(30_000),
            updated: iso(1_000),
          },
          {
            task_name: 'publish',
            attempt: 1,
            status: 'running',
            progress: 'waiting for approval',
            created: iso(20_000),
            updated: iso(20_000),
          },
        ],
      ],
    ]),
    media: [],
  };
}

let state = seed();

export function resetOrchestration(): void {
  state = seed();
}

/** Test access to the orchestration state. */
export const fakeOrchestration = {
  backfills: () => state.backfills,
  triggers: () => state.triggers,
  secretOf: (triggerId: string) => state.secrets.get(triggerId),
  media: () => state.media,
};

const JSON_HEADERS = { 'Content-Type': 'application/json' };
const json = (body: unknown, status = 200): FakeResponse => ({ status, headers: JSON_HEADERS, body });

type Route = {
  method: string;
  pattern: RegExp;
  operationId: string;
  handle: (request: FakeRequest, params: string[], context: ExtraContext) => FakeResponse;
};

type Target = { project_id: string; schedule?: Record<string, unknown> | undefined };

function targetOf(kind: string, targetId: string, context: ExtraContext): Target | undefined {
  if (kind === 'job') return context.jobs.find((job) => job.id === targetId);
  const workflow = fakeExtra.workflows().find((item) => item.id === targetId);
  return workflow
    ? { project_id: workflow.project_id, schedule: workflow.schedule as Record<string, unknown> | undefined }
    : undefined;
}

const notFound = (kind: string, targetId: string) =>
  error(404, kind === 'job' ? 'JOB_NOT_FOUND' : 'WORKFLOW_NOT_FOUND', `${kind} ${targetId} unknown.`);

const invalid = (message: string) => error(400, 'BACKFILL_INVALID', message);

function createBackfill(
  request: FakeRequest,
  kind: 'job' | 'workflow',
  targetId: string,
  context: ExtraContext,
) {
  const target = targetOf(kind, targetId, context);
  if (!target) return notFound(kind, targetId);
  const input = (request.body ?? {}) as Partial<Backfill>;
  // Order of `BackfillManager.logicalDates`.
  if (target.schedule?.['type'] !== 'cron') return invalid('the target is not scheduled by cron');
  if (!input.start || !input.end) return invalid('start and end are mandatory');
  const start = Date.parse(input.start);
  const end = Date.parse(input.end);
  if (!(start < end)) return invalid('start must be before end');
  if (end > Date.now()) return invalid('end must not be in the future');
  const parallel = input.max_parallel ?? 1;
  if (parallel < 1 || parallel > 5) return invalid('max_parallel must be between 1 and 5');
  const overlap = state.backfills.some(
    (other) =>
      other.kind === kind &&
      other.target_id === targetId &&
      other.status === 'running' &&
      Date.parse(other.start) <= end &&
      start <= Date.parse(other.end),
  );
  if (overlap) return error(400, 'BACKFILL_OVERLAP', 'a running backfill of this target covers these dates');
  // The fake counts one due date per day of the interval (the fake's crons are daily).
  const total = Math.floor((end - start) / 86_400_000) + 1;
  const now = new Date().toISOString();
  const backfill: Backfill = {
    id: `bkf_${Math.random().toString(36).slice(2, 8)}`,
    kind,
    target_id: targetId,
    start: new Date(start).toISOString(),
    end: new Date(end).toISOString(),
    ...(input.infrastructure_id || target.schedule?.['infrastructure_id']
      ? { infrastructure_id: String(input.infrastructure_id ?? target.schedule?.['infrastructure_id']) }
      : {}),
    max_parallel: parallel,
    status: 'running',
    total,
    pending: total - Math.min(parallel, total),
    launched: Math.min(parallel, total),
    succeeded: 0,
    failed: 0,
    cancelled: 0,
    created_by: 'agent-mcp',
    created: now,
    updated: now,
  };
  state.backfills.push(backfill);
  return json(backfill, 201);
}

function backfillRoutes(kind: 'job' | 'workflow'): Route[] {
  const prefix = kind === 'job' ? 'jobs' : 'workflows';
  const Kind = kind === 'job' ? 'Job' : 'Workflow';
  const find = (targetId: string, backfillId: string) =>
    state.backfills.find(
      (item) => item.kind === kind && item.target_id === targetId && item.id === backfillId,
    );
  return [
    {
      method: 'POST',
      pattern: new RegExp(`^/${prefix}/([^/]+)/backfills$`),
      operationId: `create${Kind}Backfill`,
      handle: (request, [targetId], context) => createBackfill(request, kind, targetId!, context),
    },
    {
      method: 'GET',
      pattern: new RegExp(`^/${prefix}/([^/]+)/backfills$`),
      operationId: `find${Kind}Backfills`,
      handle: (_request, [targetId], context) =>
        targetOf(kind, targetId!, context)
          ? json(state.backfills.filter((item) => item.kind === kind && item.target_id === targetId))
          : notFound(kind, targetId!),
    },
    {
      method: 'GET',
      pattern: new RegExp(`^/${prefix}/([^/]+)/backfills/([^/]+)$`),
      operationId: `find${Kind}Backfill`,
      handle: (_request, [targetId, backfillId]) => {
        const backfill = find(targetId!, backfillId!);
        return backfill
          ? json(backfill)
          : error(404, 'BACKFILL_NOT_FOUND', `Backfill ${backfillId} unknown.`);
      },
    },
    {
      method: 'DELETE',
      pattern: new RegExp(`^/${prefix}/([^/]+)/backfills/([^/]+)$`),
      operationId: `cancel${Kind}Backfill`,
      handle: (_request, [targetId, backfillId]) => {
        const backfill = find(targetId!, backfillId!);
        if (!backfill) return error(404, 'BACKFILL_NOT_FOUND', `Backfill ${backfillId} unknown.`);
        if (backfill.status === 'running') {
          Object.assign(backfill, {
            status: 'cancelled',
            cancelled: backfill.pending,
            pending: 0,
            updated: new Date().toISOString(),
          });
        }
        // 202 WITH the body, like `BackfillHandler.cancelBackfill`.
        return json(backfill, 202);
      },
    },
  ];
}

const triggerInvalid = (message: string) => error(400, 'TRIGGER_INVALID', message);

/** The shape returned by a read: never the secret… except the planted regression of `trg_hook`. */
function readable(trigger: Trigger): Trigger {
  return trigger.id === 'trg_hook' ? { ...trigger, secret: PLANTED_TRIGGER_SECRET } : trigger;
}

function createTrigger(request: FakeRequest, projectId: string, context: ExtraContext): FakeResponse {
  if (!context.projects.some((project) => project['id'] === projectId)) {
    return error(404, 'PROJECT_NOT_FOUND', `Project ${projectId} unknown.`);
  }
  const input = (request.body ?? {}) as Record<string, unknown>;
  const type = String(input['type'] ?? '');
  const targetKind = String(input['target_kind'] ?? '');
  const targetId = String(input['target_id'] ?? '');
  // Order of `TriggerManager.validate`, then `checkTarget`.
  if (!input['name']) return triggerInvalid('name is mandatory (at most 255 characters)');
  if (!['run_completed', 'object_created', 'webhook'].includes(type)) {
    return triggerInvalid('type must be one of run_completed, object_created, webhook');
  }
  if (targetKind !== 'job' && targetKind !== 'workflow')
    return triggerInvalid('target_kind must be job or workflow');
  if (!targetId) return triggerInvalid('target_id is mandatory');
  if (type === 'run_completed') {
    if (input['source_kind'] !== 'job' && input['source_kind'] !== 'workflow') {
      return triggerInvalid('source_kind must be job or workflow');
    }
    if (!input['source_id']) return triggerInvalid('source_id is mandatory');
  }
  if (type === 'object_created' && !input['source_id']) {
    return triggerInvalid('source_id (the bucket) is mandatory');
  }
  const target = targetOf(targetKind, targetId, context);
  if (!target || target.project_id !== projectId) {
    return triggerInvalid(`target ${targetId} is not a ${targetKind} of this project`);
  }
  const infrastructureId =
    (input['infrastructure_id'] as string | undefined) ??
    (target.schedule?.['type'] === 'cron'
      ? (target.schedule['infrastructure_id'] as string | undefined)
      : undefined);
  if (!infrastructureId && !input['device_id']) {
    return error(400, 'MISSING_PARAMETER', 'Parameter infrastructure_id is mandatory');
  }
  const now = new Date().toISOString();
  const trigger: Trigger = {
    id: `trg_${Math.random().toString(36).slice(2, 8)}`,
    project_id: projectId,
    name: String(input['name']),
    ...(input['description'] ? { description: input['description'] } : {}),
    enabled: input['enabled'] ?? true,
    type,
    target_kind: targetKind,
    target_id: targetId,
    ...(infrastructureId ? { infrastructure_id: infrastructureId } : {}),
    ...(type === 'run_completed'
      ? {
          source_kind: input['source_kind'],
          source_id: input['source_id'],
          statuses: (input['statuses'] as string[] | undefined) ?? ['complete'],
        }
      : {}),
    ...(type === 'object_created'
      ? { source_kind: 'bucket', source_id: input['source_id'], prefix: input['prefix'] ?? '' }
      : {}),
    owner: 'agent-mcp',
    created: now,
    updated: now,
  };
  state.triggers.push(trigger);
  if (type !== 'webhook') return json(trigger, 201);
  const secret = `whsec_${Math.random().toString(36).slice(2)}${Math.random().toString(36).slice(2)}`;
  state.secrets.set(trigger.id, secret);
  // The secret is returned only HERE (and at rotation).
  return json({ ...trigger, secret }, 201);
}

const findTrigger = (triggerId: string) => state.triggers.find((item) => item.id === triggerId);
const triggerNotFound = (triggerId: string) =>
  error(404, 'TRIGGER_NOT_FOUND', `Trigger ${triggerId} unknown.`);

const ROUTES: Route[] = [
  ...backfillRoutes('job'),
  ...backfillRoutes('workflow'),
  {
    method: 'GET',
    pattern: /^\/workflows\/([^/]+)\/runs\/([^/]+)\/steps$/,
    operationId: 'findWorkflowRunSteps',
    handle: (_request, [workflowId, runId]) => {
      const run = fakeExtra
        .workflowRuns()
        .find((item) => item.id === runId && item.workflow_id === workflowId);
      if (!run) return error(404, 'RUN_NOT_FOUND', `Run ${runId} unknown.`);
      return json(state.steps.get(runId!) ?? []);
    },
  },
  {
    // ADR 0102: decide on a pending `approval` step (409 if it is not waiting).
    method: 'POST',
    pattern: /^\/workflows\/([^/]+)\/runs\/([^/]+)\/steps\/([^/]+)\/decision$/,
    operationId: 'decideWorkflowRunStep',
    handle: (request, [workflowId, runId, taskName]) => {
      const run = fakeExtra
        .workflowRuns()
        .find((item) => item.id === runId && item.workflow_id === workflowId);
      if (!run) return error(404, 'RUN_NOT_FOUND', `Run ${runId} unknown.`);
      const steps = state.steps.get(runId!) ?? [];
      const step = steps.filter((item) => item['task_name'] === taskName).at(-1);
      if (!step) return error(404, 'STEP_NOT_FOUND', `Unknown step ${taskName}.`);
      if (step['status'] !== 'running' || step['progress'] !== 'waiting for approval') {
        return error(409, 'workflow_step_not_waiting', `Step ${taskName} is not waiting for a decision.`);
      }
      const input = (request.body ?? {}) as { approved?: unknown; comment?: string };
      if (typeof input.approved !== 'boolean') return error(400, 'WORKFLOW_INVALID', 'approved is mandatory');
      const now = new Date().toISOString();
      delete step['progress'];
      Object.assign(step, {
        status: input.approved ? 'succeeded' : 'failed',
        outputs: {
          approved: input.approved,
          decided_by: 'agent-mcp',
          comment: input.comment ?? null,
          decided_at: now,
        },
        ...(input.approved ? {} : { error: input.comment ?? 'rejected' }),
        updated: now,
      });
      return json(step);
    },
  },
  {
    method: 'GET',
    pattern: /^\/projects\/([^/]+)\/triggers$/,
    operationId: 'findProjectTriggers',
    handle: (_request, [projectId]) =>
      json(state.triggers.filter((item) => item.project_id === projectId).map(readable)),
  },
  {
    method: 'POST',
    pattern: /^\/projects\/([^/]+)\/triggers$/,
    operationId: 'createTrigger',
    handle: (request, [projectId], context) => createTrigger(request, projectId!, context),
  },
  {
    method: 'GET',
    pattern: /^\/triggers\/([^/]+)$/,
    operationId: 'findTriggerById',
    handle: (_request, [triggerId]) => {
      const trigger = findTrigger(triggerId!);
      return trigger ? json(readable(trigger)) : triggerNotFound(triggerId!);
    },
  },
  {
    method: 'DELETE',
    pattern: /^\/triggers\/([^/]+)$/,
    operationId: 'deleteTriggerById',
    handle: (_request, [triggerId]) => {
      if (!findTrigger(triggerId!)) return triggerNotFound(triggerId!);
      state.triggers = state.triggers.filter((item) => item.id !== triggerId);
      state.secrets.delete(triggerId!);
      // 202 WITHOUT a body (`TriggerHandler.deleteTrigger`).
      return { status: 202, headers: {}, body: undefined };
    },
  },
  {
    method: 'GET',
    pattern: /^\/triggers\/([^/]+)\/events$/,
    operationId: 'findTriggerEvents',
    handle: (_request, [triggerId]) =>
      findTrigger(triggerId!) ? json(state.events.get(triggerId!) ?? []) : triggerNotFound(triggerId!),
  },
];

/** Media refusal of the fake (see the header): `Accept` and `Content-Type` = `application/json`. */
function mediaRefusal(request: FakeRequest): FakeResponse | undefined {
  const accept = request.headers['accept'];
  const contentType = request.headers['content-type'];
  state.media.push({ method: request.method, path: request.path, accept, contentType });
  if (accept !== 'application/json') {
    return error(
      406,
      'NOT_ACCEPTABLE',
      `The fake requires Accept: application/json (received: ${accept ?? 'nothing'}).`,
    );
  }
  if (request.body !== undefined && !/^application\/json(;|$)/.test(contentType ?? '')) {
    return error(
      415,
      'UNSUPPORTED_MEDIA_TYPE',
      `The fake requires Content-Type: application/json (received: ${contentType ?? 'nothing'}).`,
    );
  }
  return undefined;
}

/** Returns the response of an orchestration route, or `undefined` to let the others answer. */
export function handleOrchestration(request: FakeRequest, context: ExtraContext): FakeResponse | undefined {
  for (const route of ROUTES) {
    if (route.method !== request.method) continue;
    const match = route.pattern.exec(request.path);
    if (!match) continue;
    const imposed = context.fault(route.operationId);
    if (imposed) return imposed;
    const refused = mediaRefusal(request);
    if (refused) return refused;
    return route.handle(
      request,
      match.slice(1).map((segment) => decodeURIComponent(segment)),
      context,
    );
  }
  return undefined;
}
