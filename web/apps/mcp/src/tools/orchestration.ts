// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import { z } from 'zod';
import { OutOfScopeError, PreconditionError } from '../api/errors.ts';
import { JSON_MEDIA, JSON_PATCH, MEDIA } from '../api/media.ts';
import { RevealedSecret } from '../api/redact.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool, type ContractOperation, type ToolContext } from './types.ts';
import {
  id,
  items,
  newestFirst,
  notification,
  NOTIFY_OPERATIONS,
  pick,
  resolveInfrastructure,
} from './shared.ts';

/**
 * Les outils de l'orchestration (lot `complet/orchestration`, 2026-10-10 — ADR 0049) :
 * planifier un workflow, rejouer une planification sur un intervalle passé (backfill), suivre les
 * tentatives d'étape d'un run de workflow, et les déclencheurs sur événement (fin de run, objet
 * déposé, webhook signé).
 *
 * Deux particularités, toutes deux voulues :
 * 1. **Média `application/json`** (`JSON_MEDIA`) en `Accept` comme en `Content-Type` : ces
 *    opérations ne déclarent que lui, et leur routeur n'a aucun prédicat de média. Le faux les
 *    refuse sous un autre média, pour que la règle ne se perde pas.
 * 2. **Un `202` n'a pas de corps pour le client** (`readBody` du mutator rend `undefined`) : l'arrêt
 *    d'un backfill RELIT le backfill après le `DELETE` au lieu de croire la réponse.
 *
 * Même chaîne que toute écriture : garde de projet avant l'écriture (lecture de la cible), `owner`
 * posé par le backend depuis le jeton (jamais par l'outil), notification « Agent » après le succès.
 * `cancel_backfill` et `delete_trigger` sont **destructifs** : enregistrés seulement avec
 * `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`.
 */

// --- planification cron (partagée avec `schedule_job`) ----------------------------------------

/** Cinq champs séparés par des espaces : minute heure jour-du-mois mois jour-de-semaine. */
export const CRON = /^\s*\S+(\s+\S+){4}\s*$/;

/** Rattrapage des échéances manquées pendant un arrêt du planificateur (`CronSchedule.catch_up`). */
export const CATCH_UP = ['none', 'last', 'all'] as const;

export const catchUpShape = z
  .enum(CATCH_UP)
  .optional()
  .describe(
    'Missed occurrences while the planner was down: none (skip), last (run the most recent one — the ' +
      'platform default), all (run each). Omitted: kept from the current cron schedule.',
  );

type Kind = 'job' | 'workflow';

type CronLike = {
  type?: string;
  cron_expression?: string;
  timezone?: string | null;
  infrastructure_id?: string | null;
  device_id?: string | null;
  catch_up?: string | null;
};

type TargetLike = { id?: string; name?: string; project_id?: string; schedule?: unknown };

const TARGET = {
  job: {
    media: MEDIA.job,
    path: (targetId: string) => `/jobs/${encodeURIComponent(targetId)}`,
    read: { method: 'GET', path: '/jobs/{jobId}', operationId: 'findJobByJobId' },
    patch: { method: 'PATCH', path: '/jobs/{jobId}', operationId: 'updateJob' },
  },
  workflow: {
    media: MEDIA.workflow,
    path: (targetId: string) => `/workflows/${encodeURIComponent(targetId)}`,
    read: { method: 'GET', path: '/workflows/{workflowId}', operationId: 'findWorkflowById' },
    patch: { method: 'PATCH', path: '/workflows/{workflowId}', operationId: 'updateWorkflow' },
  },
} as const satisfies Record<
  Kind,
  { media: string; path: (id: string) => string; read: ContractOperation; patch: ContractOperation }
>;

/** Lit la cible (job ou workflow) et applique la garde de projet. */
async function readTarget(context: ToolContext, kind: Kind, targetId: string): Promise<TargetLike> {
  const { data } = await context.api.call<TargetLike>({
    method: 'GET',
    path: TARGET[kind].path(targetId),
    accept: TARGET[kind].media,
  });
  if (data?.project_id) assertProjectAllowed(context.tenant, data.project_id);
  return data ?? {};
}

const blank = (value: string | null | undefined) => (value === null || value === '' ? undefined : value);

/** Les opérations que déclare un outil de planification (`schedule_job`, `schedule_workflow`). */
export function scheduleOperations(kind: Kind): ContractOperation[] {
  return [
    { ...TARGET[kind].read, when: 'lecture avant patch (garde de projet, planification en place)' },
    TARGET[kind].patch,
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'infrastructure_id omis et planification en place sans infrastructure',
    },
    ...NOTIFY_OPERATIONS,
  ];
}

export type ScheduleArgs = {
  cron_expression: string;
  timezone?: string | undefined;
  infrastructure_id?: string | undefined;
  catch_up?: (typeof CATCH_UP)[number] | undefined;
};

/**
 * Pose (ou remplace) la planification cron d'un job ou d'un workflow, en JSON Patch RFC 6902.
 *
 * `schedule` est une union discriminée par `type` : on la remplace d'un bloc (`replace /schedule`,
 * mesuré sur le vrai backend le 2026-09-25). Remplacer d'un bloc PERDAIT ce que l'appelant ne
 * redisait pas (défaut relevé le 2026-10-10) : changer l'heure d'un cron effaçait son fuseau, son
 * `catch_up` et son `device_id`, et ramenait son infrastructure à la PREMIÈRE exposée. Désormais,
 * un champ omis garde la valeur de la planification cron en place ; l'infrastructure n'est résolue
 * (configuration, puis `GET /infrastructures`) que si la planification en place n'en a pas.
 */
export async function planCron(context: ToolContext, kind: Kind, targetId: string, args: ScheduleArgs) {
  if (!CRON.test(args.cron_expression)) {
    throw new TypeError(
      `« ${args.cron_expression} » n'est pas une expression cron à 5 champs (minute heure jour mois jour-semaine).`,
    );
  }
  const before = await readTarget(context, kind, targetId);
  const current = (before.schedule ?? undefined) as CronLike | undefined;
  const cron = current?.type === 'cron' ? current : undefined;

  const kept: string[] = [];
  const keep = <T>(field: string, requested: T | undefined, existing: T | undefined): T | undefined => {
    if (requested !== undefined) return requested;
    if (existing !== undefined) kept.push(field);
    return existing;
  };
  const timezone = keep('timezone', args.timezone, blank(cron?.timezone));
  const catchUp = keep('catch_up', args.catch_up, blank(cron?.catch_up) as ScheduleArgs['catch_up']);
  // Une infrastructure demandée remplace l'ancienne cible d'exécution, appareil compris.
  const deviceId =
    args.infrastructure_id === undefined ? keep('device_id', undefined, blank(cron?.device_id)) : undefined;
  let infrastructureId = keep('infrastructure_id', args.infrastructure_id, blank(cron?.infrastructure_id));
  // `CronSchedule` porte `infrastructure_id` : une planification sans lui (ni appareil) produirait,
  // à chaque échéance, le même 500 que `run_job` sans infrastructure (acte 7, 2026-09-25).
  if (infrastructureId === undefined && deviceId === undefined) {
    infrastructureId = await resolveInfrastructure(context, undefined);
  }

  const schedule = {
    type: 'cron',
    cron_expression: args.cron_expression.trim(),
    ...(infrastructureId ? { infrastructure_id: infrastructureId } : {}),
    ...(deviceId ? { device_id: deviceId } : {}),
    ...(timezone ? { timezone } : {}),
    ...(catchUp ? { catch_up: catchUp } : {}),
  };
  const unchanged =
    cron !== undefined &&
    cron.cron_expression === schedule.cron_expression &&
    blank(cron.infrastructure_id) === infrastructureId &&
    blank(cron.device_id) === deviceId &&
    blank(cron.timezone) === timezone &&
    blank(cron.catch_up) === catchUp;
  if (unchanged) {
    throw new OutOfScopeError(
      `Le ${kind} ${targetId} porte déjà exactement cette planification.`,
      'Aucune écriture émise : rien à changer.',
    );
  }
  // RFC 6902 : `replace` exige que le membre existe, `add` sinon (tout job neuf porte `{type: once}`).
  const patch: JsonPatchOperation[] = [
    { op: current === undefined ? 'add' : 'replace', path: '/schedule', value: schedule },
  ];
  const { data } = await context.api.call<TargetLike>({
    method: 'PATCH',
    path: TARGET[kind].path(targetId),
    contentType: JSON_PATCH,
    accept: TARGET[kind].media,
    body: patch,
  });
  return { before, data, patch, schedule, kept };
}

export const scheduleWorkflow = defineTool({
  name: 'schedule_workflow',
  title: 'Schedule a workflow',
  description:
    'Set (or replace) the cron schedule of a workflow, as an RFC 6902 JSON Patch — same rules as `schedule_job`: ' +
    'an omitted time zone, catch-up policy or infrastructure keeps the value of the current cron schedule. ' +
    'There is no tool to remove a schedule: that stays a human action in the console.',
  readOnly: false,
  inputShape: {
    workflow_id: id('Workflow id.'),
    cron_expression: z
      .string()
      .min(1)
      .describe('5-field cron expression (e.g. "0 5 * * *" = every day at 05:00).'),
    timezone: z
      .string()
      .optional()
      .describe('IANA time zone (e.g. Europe/Paris). Omitted: kept, or the platform default.'),
    infrastructure_id: id(
      'Infrastructure of the scheduled runs. Omitted: kept, or the first one exposed.',
    ).optional(),
    catch_up: catchUpShape,
  },
  operations: scheduleOperations('workflow'),
  async run(context, args) {
    const planned = await planCron(context, 'workflow', args.workflow_id, args);
    const notified = await context.notify({
      icon: 'calendar',
      subject: `Workflow planifié : ${planned.data?.name ?? planned.before.name ?? args.workflow_id}`,
      body: `Un agent MCP a planifié le workflow ${args.workflow_id} sur « ${planned.schedule.cron_expression} ».`,
      vars: {
        action: 'schedule_workflow',
        workflow_id: args.workflow_id,
        cron_expression: planned.schedule.cron_expression,
        timezone: planned.schedule.timezone ?? '',
        catch_up: planned.schedule.catch_up ?? '',
      },
      to: await recipientsFor(context.api, planned.before.project_id),
    });
    return {
      workflow: pick(planned.data, ['id', 'name', 'project_id', 'schedule', 'updated']),
      patch: planned.patch,
      schedule: planned.schedule,
      kept_from_current: planned.kept,
      ...notification(notified),
      next: 'create_backfill (kind workflow) to replay past occurrences, get_workflow_run to follow runs.',
    };
  },
});

// --- backfills -------------------------------------------------------------------------------

const kindShape = z.enum(['job', 'workflow']).describe('What is backfilled: a job or a workflow.');

/** Date-heure ISO 8601 complète, avec son décalage (`Z` ou `±hh:mm`) : le backend lit un `Instant`. */
const dateTime = (what: string) =>
  z
    .string()
    .regex(
      /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d{1,9})?)?(Z|[+-]\d{2}:\d{2})$/,
      `${what}: ISO 8601 date-time with offset expected (e.g. 2026-10-01T00:00:00Z)`,
    )
    .describe(what);

const BACKFILL_PATH = {
  job: '/jobs/{jobId}/backfills',
  workflow: '/workflows/{workflowId}/backfills',
} as const;

const backfillPath = (kind: Kind, targetId: string, backfillId?: string) =>
  `${TARGET[kind].path(targetId)}/backfills${backfillId ? `/${encodeURIComponent(backfillId)}` : ''}`;

const BACKFILL_FIELDS = [
  'id',
  'kind',
  'target_id',
  'start',
  'end',
  'infrastructure_id',
  'device_id',
  'max_parallel',
  'status',
  'total',
  'pending',
  'launched',
  'succeeded',
  'failed',
  'cancelled',
  'created_by',
  'created',
  'updated',
] as const;

type BackfillLike = { id?: string; status?: string; total?: number; [key: string]: unknown };

const both = (operation: (kind: Kind) => ContractOperation, when?: string): ContractOperation[] =>
  (['job', 'workflow'] as const).map((kind) => ({
    ...operation(kind),
    when: `kind ${kind}${when ? ` — ${when}` : ''}`,
  }));

export const createBackfill = defineTool({
  name: 'create_backfill',
  title: 'Backfill a schedule',
  description:
    'Replay the cron schedule of a job or a workflow over a PAST interval: one run per occurrence in ' +
    '[start, end], each with its logical date, at most `max_parallel` at a time (1-5). The target must be ' +
    'scheduled by cron (`schedule_job`, `schedule_workflow`); `end` must not be in the future; an interval ' +
    'that overlaps a running backfill of the same target is refused. Follow it with `get_backfill`.',
  readOnly: false,
  inputShape: {
    kind: kindShape,
    target_id: id('Id of the job or workflow.'),
    start: dateTime('Start of the interval (inclusive).'),
    end: dateTime('End of the interval (inclusive), not in the future.'),
    max_parallel: z.number().int().min(1).max(5).optional().describe('Runs at a time (1-5, default 1).'),
    infrastructure_id: id('Infrastructure of the runs. Omitted: the one of the cron schedule.').optional(),
  },
  operations: [
    ...both((kind) => TARGET[kind].read, 'lecture de la cible (garde de projet, planification cron)'),
    { method: 'POST', path: BACKFILL_PATH.job, operationId: 'createJobBackfill', when: 'kind job' },
    {
      method: 'POST',
      path: BACKFILL_PATH.workflow,
      operationId: 'createWorkflowBackfill',
      when: 'kind workflow',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const start = Date.parse(args.start);
    const end = Date.parse(args.end);
    if (Number.isNaN(start) || Number.isNaN(end)) throw new TypeError('`start` et `end` : dates invalides.');
    // Mêmes bornes que `BackfillManager.logicalDates`, vérifiées avant le réseau.
    if (start >= end) throw new TypeError('`start` doit précéder `end`.');
    if (end > Date.now()) {
      throw new TypeError('`end` ne doit pas être dans le futur : un backfill rejoue des échéances passées.');
    }
    const target = await readTarget(context, args.kind, args.target_id);
    const schedule = target.schedule as CronLike | undefined;
    if (schedule && schedule.type !== 'cron') {
      throw new PreconditionError(
        `Le ${args.kind} ${args.target_id} n'est pas planifié par cron : il n'y a pas d'échéances à rejouer.`,
        `Le planifier d'abord avec ${args.kind === 'job' ? 'schedule_job' : 'schedule_workflow'}.`,
      );
    }
    const { data } = await context.api.call<BackfillLike>({
      method: 'POST',
      path: backfillPath(args.kind, args.target_id),
      contentType: JSON_MEDIA,
      accept: JSON_MEDIA,
      body: {
        start: new Date(start).toISOString(),
        end: new Date(end).toISOString(),
        ...(args.max_parallel === undefined ? {} : { max_parallel: args.max_parallel }),
        ...(args.infrastructure_id ? { infrastructure_id: args.infrastructure_id } : {}),
      },
    });
    const notified = await context.notify({
      icon: 'history',
      subject: `Backfill lancé : ${target.name ?? args.target_id}`,
      body:
        `Un agent MCP a lancé le rejeu du ${args.kind} ${args.target_id} du ${new Date(start).toISOString()} ` +
        `au ${new Date(end).toISOString()} (${data?.total ?? '?'} runs).`,
      vars: {
        action: 'create_backfill',
        kind: args.kind,
        target_id: args.target_id,
        backfill_id: data?.id ?? '',
        total: String(data?.total ?? ''),
      },
      to: await recipientsFor(context.api, target.project_id),
    });
    return {
      backfill: pick(data, BACKFILL_FIELDS),
      backfill_id: data?.id ?? null,
      ...notification(notified),
      next: 'get_backfill with kind, target_id and backfill_id to follow it.',
    };
  },
});

export const getBackfill = defineTool({
  name: 'get_backfill',
  title: 'Get a backfill',
  description:
    'Progress of a backfill of a job or a workflow (status, total, pending, launched, succeeded, failed, ' +
    'cancelled). Without `backfill_id`: the backfills of that target, most recent first.',
  readOnly: true,
  inputShape: {
    kind: kindShape,
    target_id: id('Id of the job or workflow.'),
    backfill_id: id('Backfill id. Omitted: list the backfills of the target.').optional(),
  },
  operations: [
    {
      method: 'GET',
      path: `${BACKFILL_PATH.job}/{backfillId}`,
      operationId: 'findJobBackfill',
      when: 'kind job, backfill_id',
    },
    {
      method: 'GET',
      path: `${BACKFILL_PATH.workflow}/{backfillId}`,
      operationId: 'findWorkflowBackfill',
      when: 'kind workflow, backfill_id',
    },
    {
      method: 'GET',
      path: BACKFILL_PATH.job,
      operationId: 'findJobBackfills',
      when: 'kind job, backfill_id omis',
    },
    {
      method: 'GET',
      path: BACKFILL_PATH.workflow,
      operationId: 'findWorkflowBackfills',
      when: 'kind workflow, backfill_id omis',
    },
  ],
  async run(context, args) {
    if (args.backfill_id) {
      const { data } = await context.api.call<BackfillLike>({
        method: 'GET',
        path: backfillPath(args.kind, args.target_id, args.backfill_id),
        accept: JSON_MEDIA,
      });
      return { backfill: pick(data, BACKFILL_FIELDS) };
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: backfillPath(args.kind, args.target_id),
      accept: JSON_MEDIA,
    });
    const backfills = newestFirst(items<BackfillLike & { created?: string }>(data).items);
    return {
      kind: args.kind,
      target_id: args.target_id,
      total: backfills.length,
      backfills: backfills.map((backfill) => pick(backfill, BACKFILL_FIELDS)),
    };
  },
});

export const cancelBackfill = defineTool({
  name: 'cancel_backfill',
  title: 'Cancel a backfill',
  description:
    'Stop a running backfill: occurrences not yet launched will not run (runs already launched go on — stop ' +
    'them with `cancel_run` / `cancel_workflow_run`). A backfill already complete or cancelled is left ' +
    'untouched and reported as such.',
  readOnly: false,
  destructive: true,
  idempotent: true,
  inputShape: {
    kind: kindShape,
    target_id: id('Id of the job or workflow.'),
    backfill_id: id('Backfill id.'),
  },
  operations: [
    ...both((kind) => TARGET[kind].read, 'lecture de la cible (garde de projet)'),
    ...both(
      (kind) => ({
        method: 'GET',
        path: `${BACKFILL_PATH[kind]}/{backfillId}`,
        operationId: kind === 'job' ? 'findJobBackfill' : 'findWorkflowBackfill',
      }),
      'avant l’arrêt, puis relecture : le client ne lit pas le corps d’un 202',
    ),
    {
      method: 'DELETE',
      path: `${BACKFILL_PATH.job}/{backfillId}`,
      operationId: 'cancelJobBackfill',
      when: 'kind job',
    },
    {
      method: 'DELETE',
      path: `${BACKFILL_PATH.workflow}/{backfillId}`,
      operationId: 'cancelWorkflowBackfill',
      when: 'kind workflow',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const target = await readTarget(context, args.kind, args.target_id);
    const path = backfillPath(args.kind, args.target_id, args.backfill_id);
    const { data: before } = await context.api.call<BackfillLike>({
      method: 'GET',
      path,
      accept: JSON_MEDIA,
    });
    if (before?.status && before.status !== 'running') {
      return {
        backfill_id: args.backfill_id,
        cancelled: false,
        status: before.status,
        reason: 'backfill already finished',
      };
    }
    await context.api.call<unknown>({ method: 'DELETE', path, accept: JSON_MEDIA });
    // 202 : le backend rend le backfill annulé, mais le mutator ne lit pas le corps d'un 202.
    const { data: after } = await context.api.call<BackfillLike>({ method: 'GET', path, accept: JSON_MEDIA });
    const notified = await context.notify({
      icon: 'square',
      subject: `Backfill arrêté : ${target.name ?? args.target_id}`,
      body: `Un agent MCP a arrêté le backfill ${args.backfill_id} du ${args.kind} ${args.target_id}.`,
      vars: {
        action: 'cancel_backfill',
        kind: args.kind,
        target_id: args.target_id,
        backfill_id: args.backfill_id,
      },
      to: await recipientsFor(context.api, target.project_id),
    });
    return {
      backfill_id: args.backfill_id,
      cancelled: true,
      status: after?.status ?? null,
      backfill: pick(after, BACKFILL_FIELDS),
      ...notification(notified),
      next: 'Runs already launched go on: cancel_run / cancel_workflow_run to stop them.',
    };
  },
});

// --- tentatives d'étape d'un run de workflow -------------------------------------------------

type StepLike = {
  task_name?: string;
  attempt?: number;
  job_id?: string;
  job_run_id?: string;
  status?: string;
  error?: string;
  progress?: string;
  outputs?: unknown;
  created?: string;
  updated?: string;
};

type OutputLimits = { text: number; items: number; keys: number; depth: number };

/** Deux passes de plus en plus serrées : on garde la forme (clés, premiers éléments) avant le détail. */
const OUTPUT_PASSES: OutputLimits[] = [
  { text: 256, items: 10, keys: 30, depth: 4 },
  { text: 64, items: 3, keys: 10, depth: 2 },
];

function shrink(value: unknown, limits: OutputLimits, depth: number): unknown {
  if (typeof value === 'string') {
    return value.length > limits.text
      ? `${value.slice(0, limits.text)}… (+${value.length - limits.text} chars)`
      : value;
  }
  if (value === null || typeof value !== 'object') return value;
  if (depth >= limits.depth) {
    return Array.isArray(value) ? `[${value.length} items]` : `{${Object.keys(value).length} keys}`;
  }
  if (Array.isArray(value)) {
    const kept = value.slice(0, limits.items).map((item) => shrink(item, limits, depth + 1));
    return value.length > limits.items ? [...kept, `… +${value.length - limits.items} more items`] : kept;
  }
  const entries = Object.entries(value);
  const out: Record<string, unknown> = {};
  for (const [key, inner] of entries.slice(0, limits.keys)) out[key] = shrink(inner, limits, depth + 1);
  if (entries.length > limits.keys) out['…'] = `+${entries.length - limits.keys} more keys`;
  return out;
}

/**
 * Les sorties d'une tentative (ADR 0102, 64 Kio au plus côté graal-api), ramenées sous `maxChars` de
 * JSON en gardant leur forme lisible : chaînes coupées avec leur longueur, listes et objets résumés.
 */
export function readableOutputs(
  outputs: unknown,
  maxChars: number,
): { outputs: unknown; truncated: boolean } {
  if (outputs === undefined || outputs === null) return { outputs: undefined, truncated: false };
  const full = JSON.stringify(outputs);
  if (full.length <= maxChars) return { outputs, truncated: false };
  for (const limits of OUTPUT_PASSES) {
    const shrunk = shrink(outputs, limits, 0);
    if (JSON.stringify(shrunk).length <= maxChars) return { outputs: shrunk, truncated: true };
  }
  const keys =
    typeof outputs === 'object' && !Array.isArray(outputs) ? Object.keys(outputs).slice(0, 50) : [];
  return { outputs: { truncated_from_chars: full.length, keys }, truncated: true };
}

const STEP_FIELDS = [
  'task_name',
  'attempt',
  'job_id',
  'job_run_id',
  'status',
  'progress',
  'error',
  'created',
  'updated',
];

export const getWorkflowRunSteps = defineTool({
  name: 'get_workflow_run_steps',
  title: 'Get the steps of a workflow run',
  description:
    'Every attempt of every step of a workflow run (task name, attempt number, job run, status, progress, ' +
    'error), and per task its latest attempt with its `outputs` (what steps.<name>.outputs reads; shortened ' +
    'past max_output_chars, flagged outputs_truncated) — to see which step failed, whether a retry took ' +
    'over, what a step produced, and where a waiting step stands (sensor, lock, "waiting for approval": see ' +
    '`decide_workflow_step`). A for_each item is a task named `<name>[<index>]`. Follow a job run with ' +
    '`get_run` / `get_run_logs`.',
  readOnly: true,
  inputShape: {
    workflow_id: id('Workflow id.'),
    run_id: id('Workflow run id.'),
    max_output_chars: z
      .number()
      .int()
      .min(200)
      .max(20_000)
      .optional()
      .describe('JSON size kept of the outputs of each task (default 1500).'),
  },
  operations: [
    {
      method: 'GET',
      path: '/workflows/{workflowId}/runs/{runId}/steps',
      operationId: 'findWorkflowRunSteps',
    },
  ],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path:
        `/workflows/${encodeURIComponent(args.workflow_id)}/runs/${encodeURIComponent(args.run_id)}` +
        '/steps',
      accept: JSON_MEDIA,
    });
    const steps = items<StepLike>(data).items;
    const latest = new Map<string, StepLike & { attempts: number }>();
    for (const step of steps) {
      const name = step.task_name ?? '?';
      const seen = latest.get(name);
      const attempts = Math.max(seen?.attempts ?? 0, step.attempt ?? 1);
      if (!seen || (step.attempt ?? 1) >= (seen.attempt ?? 1)) latest.set(name, { ...step, attempts });
      else seen.attempts = attempts;
    }
    const maxChars = args.max_output_chars ?? 1500;
    return {
      workflow_id: args.workflow_id,
      run_id: args.run_id,
      total_attempts: steps.length,
      tasks: [...latest.values()].map((step) => {
        const view = pick(step, [
          'task_name',
          'attempts',
          'status',
          'progress',
          'job_id',
          'job_run_id',
          'error',
          'updated',
        ]);
        const shown = readableOutputs(step.outputs, maxChars);
        return shown.outputs === undefined
          ? view
          : { ...view, outputs: shown.outputs, ...(shown.truncated ? { outputs_truncated: true } : {}) };
      }),
      steps: steps.map((step) => pick(step, STEP_FIELDS)),
    };
  },
});

// --- déclencheurs ----------------------------------------------------------------------------

const TRIGGER_TYPES = ['run_completed', 'object_created', 'webhook'] as const;
const RUN_STATUSES = ['complete', 'failed', 'killed'] as const;

/** Les champs rendus d'un déclencheur — `secret` n'y est JAMAIS (le filet le masquerait de toute façon). */
const TRIGGER_FIELDS = [
  'id',
  'project_id',
  'name',
  'description',
  'enabled',
  'type',
  'target_kind',
  'target_id',
  'infrastructure_id',
  'device_id',
  'source_kind',
  'source_id',
  'statuses',
  'prefix',
  'owner',
  'created',
  'updated',
  'last_fired_at',
] as const;

type TriggerLike = {
  id?: string;
  name?: string;
  type?: string;
  project_id?: string;
  secret?: string;
  hook_url?: string;
};

const hookUrl = (context: ToolContext, triggerId: string) =>
  `${context.api.baseUrl}/triggers/${encodeURIComponent(triggerId)}/hooks`;

/** Comment signer un appel au webhook (`TriggerManager.sign`, ADR 0046). */
const SIGNATURE = {
  method: 'POST',
  headers: {
    'X-Graal-Timestamp': 'Unix time in seconds; refused beyond 5 minutes of drift',
    'X-Graal-Signature': 'sha256=<lowercase hex HMAC-SHA256(secret, timestamp + "." + raw request body)>',
    'X-Graal-Delivery': 'optional delivery id: the same id again is a duplicate (200), not a new run',
  },
  body: 'any JSON (at most 64 KiB); no bearer token — the signature is the credential',
  responses: '202 new event, 200 duplicate, 401 for any refusal (bad signature, stale timestamp, disabled)',
} as const;

/**
 * L'URL du webhook : celle que rend l'API (`hook_url`, son adresse PUBLIQUE, `GRAAL_TRIGGERS_PUBLIC_URL`),
 * à défaut celle par laquelle CE serveur joint l'API (qui peut être interne).
 */
function publicHookUrl(context: ToolContext, trigger: unknown, triggerId: string): string {
  const fromApi = (trigger as TriggerLike | undefined)?.hook_url;
  return typeof fromApi === 'string' && fromApi.length > 0 ? fromApi : hookUrl(context, triggerId);
}

function triggerView(context: ToolContext, trigger: unknown) {
  const view = pick(trigger, TRIGGER_FIELDS);
  return view['type'] === 'webhook' && typeof view['id'] === 'string'
    ? { ...view, hook_url: publicHookUrl(context, trigger, view['id']) }
    : view;
}

/** Lit un déclencheur et applique la garde de projet. */
async function readTrigger(context: ToolContext, triggerId: string): Promise<TriggerLike> {
  const { data } = await context.api.call<TriggerLike>({
    method: 'GET',
    path: `/triggers/${encodeURIComponent(triggerId)}`,
    accept: JSON_MEDIA,
  });
  if (data?.project_id) assertProjectAllowed(context.tenant, data.project_id);
  return data ?? {};
}

const READ_TRIGGER: ContractOperation = {
  method: 'GET',
  path: '/triggers/{triggerId}',
  operationId: 'findTriggerById',
  when: 'lecture du déclencheur (garde de projet)',
};

export const listTriggers = defineTool({
  name: 'list_triggers',
  title: 'List event triggers',
  description:
    'List the event triggers of a project: what starts a job or a workflow when a run ends ' +
    '(run_completed), when an object lands in a bucket (object_created) or when a signed webhook is called ' +
    '(webhook, with its URL). Secrets are never returned.',
  readOnly: true,
  inputShape: { project_id: id('Project id.') },
  operations: [{ method: 'GET', path: '/projects/{projectId}/triggers', operationId: 'findProjectTriggers' }],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `/projects/${encodeURIComponent(args.project_id)}/triggers`,
      accept: JSON_MEDIA,
    });
    const triggers = items<unknown>(data).items;
    return {
      project_id: args.project_id,
      total: triggers.length,
      triggers: triggers.map((trigger) => triggerView(context, trigger)),
    };
  },
});

/** Préfixe d'objet : mêmes règles que `TriggerManager.validate` (1024, ni `..` ni caractère de contrôle). */
const prefixShape = z
  .string()
  .max(1024)
  .refine((value) => !value.includes('..'), "prefix must not contain '..'")
  // eslint-disable-next-line no-control-regex -- c'est précisément ce qu'on refuse
  .refine((value) => !/[\u0000-\u001f]/.test(value), 'prefix must not contain control characters')
  .optional()
  .describe('object_created: the key prefix watched in the bucket (e.g. raw/eco2mix/).');

export const createTrigger = defineTool({
  name: 'create_trigger',
  title: 'Create an event trigger',
  description:
    'Create a trigger that starts a job or a workflow of the project on an event. run_completed: when a run ' +
    'of `source_kind` job|workflow `source_id` ends with one of `statuses` (default complete). ' +
    'object_created: when an object lands under `prefix` in bucket `source_id` (objects already there do ' +
    'not fire). webhook: when its URL is called with a valid HMAC signature — the signing secret is returned ' +
    'ONCE, in this result only: hand it to the user. Created enabled unless `enabled` is false.',
  readOnly: false,
  revealsSecret: true,
  inputShape: {
    project_id: id('Project id.'),
    name: z.string().min(1).max(255).describe('Trigger name.'),
    description: z.string().max(2000).optional(),
    type: z.enum(TRIGGER_TYPES).describe('run_completed, object_created or webhook (immutable).'),
    target_kind: z.enum(['job', 'workflow']).describe('What is started.'),
    target_id: id('Id of the job or workflow started (in this project).'),
    infrastructure_id: id(
      'Infrastructure of the started runs. Omitted: the one of the target cron schedule (required otherwise).',
    ).optional(),
    source_kind: z
      .enum(['job', 'workflow', 'bucket'])
      .optional()
      .describe('run_completed: job or workflow. object_created: bucket (implied). webhook: none.'),
    source_id: id('run_completed: the job or workflow watched. object_created: the bucket.').optional(),
    statuses: z
      .array(z.enum(RUN_STATUSES))
      .min(1)
      .max(3)
      .optional()
      .describe('run_completed: end statuses that fire (default: complete).'),
    prefix: prefixShape,
    enabled: z.boolean().optional().describe('Default true.'),
  },
  operations: [
    { method: 'POST', path: '/projects/{projectId}/triggers', operationId: 'createTrigger' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    // Validations par type, avant le réseau (`TriggerManager.validate` les refait côté API).
    if (args.type === 'run_completed') {
      if (args.source_kind !== 'job' && args.source_kind !== 'workflow') {
        throw new TypeError('run_completed : `source_kind` doit valoir job ou workflow.');
      }
      if (!args.source_id)
        throw new TypeError('run_completed : `source_id` (le job ou workflow surveillé) manque.');
      if (args.source_kind === args.target_kind && args.source_id === args.target_id) {
        throw new TypeError('run_completed : un run ne peut pas déclencher sa propre cible (boucle).');
      }
      if (args.prefix !== undefined)
        throw new TypeError('run_completed : `prefix` ne vaut que pour object_created.');
    } else if (args.type === 'object_created') {
      if (args.source_kind !== undefined && args.source_kind !== 'bucket') {
        throw new TypeError('object_created : la source est un bucket (`source_kind` bucket ou omis).');
      }
      if (!args.source_id) throw new TypeError('object_created : `source_id` (le bucket) manque.');
      if (args.prefix === undefined) {
        throw new TypeError('object_created : `prefix` manque (chaîne vide = tout le bucket).');
      }
      if (args.statuses) throw new TypeError('object_created : `statuses` ne vaut que pour run_completed.');
    } else {
      if (args.source_kind || args.source_id || args.statuses || args.prefix !== undefined) {
        throw new TypeError(
          'webhook : pas de source, de `statuses` ni de `prefix` — l’appel signé est l’événement.',
        );
      }
    }
    assertProjectAllowed(context.tenant, args.project_id);

    const { data } = await context.api.call<TriggerLike>({
      method: 'POST',
      path: `/projects/${encodeURIComponent(args.project_id)}/triggers`,
      contentType: JSON_MEDIA,
      accept: JSON_MEDIA,
      body: {
        name: args.name,
        type: args.type,
        target_kind: args.target_kind,
        target_id: args.target_id,
        ...(args.description ? { description: args.description } : {}),
        ...(args.infrastructure_id ? { infrastructure_id: args.infrastructure_id } : {}),
        ...(args.enabled === undefined ? {} : { enabled: args.enabled }),
        ...(args.type === 'run_completed'
          ? {
              source_kind: args.source_kind,
              source_id: args.source_id,
              ...(args.statuses ? { statuses: args.statuses } : {}),
            }
          : {}),
        ...(args.type === 'object_created'
          ? { source_kind: 'bucket', source_id: args.source_id, prefix: args.prefix }
          : {}),
      },
    });
    const triggerId = data?.id ?? '';
    // La notification ne porte JAMAIS le secret : identifiant et type seulement.
    const notified = await context.notify({
      icon: 'zap',
      subject: `Déclencheur créé : ${data?.name ?? args.name}`,
      body: `Un agent MCP a créé le déclencheur « ${args.name} » (${args.type}) vers le ${args.target_kind} ${args.target_id}.`,
      vars: {
        action: 'create_trigger',
        project_id: args.project_id,
        trigger_id: triggerId,
        type: args.type,
        target_kind: args.target_kind,
        target_id: args.target_id,
      },
      to: await recipientsFor(context.api, args.project_id),
    });

    const webhook =
      args.type === 'webhook' && triggerId
        ? {
            webhook: {
              url: publicHookUrl(context, data, triggerId),
              url_note: data?.hook_url
                ? 'The public address of the webhook, as configured on graal-api (GRAAL_TRIGGERS_PUBLIC_URL).'
                : 'Built from GRAAL_API_URL (how this MCP server reaches the API): graal-api did not return its ' +
                  'public address (GRAAL_TRIGGERS_PUBLIC_URL unset); an external caller may need another one.',
              // L'UNIQUE exception au filet anti-secrets (`src/api/redact.ts`) : rendu ici, une fois.
              secret: data?.secret
                ? new RevealedSecret(data.secret, 'webhook HMAC secret, returned on creation only')
                : null,
              secret_notice: data?.secret
                ? 'Shown ONCE: no tool returns it again. Give it to the user to store in their secret manager; ' +
                  'a lost secret is rotated in the console (the old one stops working).'
                : 'The API returned no secret: rotate it in the console to obtain one.',
              signature: SIGNATURE,
            },
          }
        : {};

    return {
      trigger: triggerView(context, data),
      trigger_id: triggerId || null,
      ...webhook,
      ...notification(notified),
      next: 'list_trigger_events with this trigger_id to see what it fired.',
    };
  },
});

export const listTriggerEvents = defineTool({
  name: 'list_trigger_events',
  title: 'List the events of a trigger',
  description:
    'The events a trigger has seen, most recent first: event key, status (pending, fired, failed, duplicate), ' +
    'the run it started and why it failed. One event starts at most one run.',
  readOnly: true,
  inputShape: {
    trigger_id: id('Trigger id (see `list_triggers`).'),
    limit: z.number().int().min(1).max(200).optional().describe('Events returned (1-200, default 50).'),
  },
  operations: [
    READ_TRIGGER,
    { method: 'GET', path: '/triggers/{triggerId}/events', operationId: 'findTriggerEvents' },
  ],
  async run(context, args) {
    const trigger = await readTrigger(context, args.trigger_id);
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `/triggers/${encodeURIComponent(args.trigger_id)}/events`,
      accept: JSON_MEDIA,
    });
    const events = newestFirst(items<{ created?: string }>(data).items);
    const limit = args.limit ?? 50;
    return {
      trigger: pick(trigger, ['id', 'name', 'type', 'enabled', 'target_kind', 'target_id', 'last_fired_at']),
      total: events.length,
      truncated: events.length > limit,
      events: events
        .slice(0, limit)
        .map((event) => pick(event, ['event_key', 'status', 'run_id', 'detail', 'created'])),
    };
  },
});

export const deleteTrigger = defineTool({
  name: 'delete_trigger',
  title: 'Delete an event trigger',
  description:
    'DELETE an event trigger for good: it stops firing, and a webhook URL starts answering 401. Runs it ' +
    'already started are not touched. To only pause a trigger, disable it in the console instead.',
  readOnly: false,
  destructive: true,
  idempotent: true,
  inputShape: { trigger_id: id('Trigger id.') },
  operations: [
    { ...READ_TRIGGER, when: 'lecture avant suppression (garde de projet)' },
    { method: 'DELETE', path: '/triggers/{triggerId}', operationId: 'deleteTriggerById' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const before = await readTrigger(context, args.trigger_id);
    // 202 sans corps (`TriggerHandler.deleteTrigger`).
    await context.api.call<unknown>({
      method: 'DELETE',
      path: `/triggers/${encodeURIComponent(args.trigger_id)}`,
      accept: JSON_MEDIA,
    });
    const notified = await context.notify({
      icon: 'trash',
      subject: `Déclencheur supprimé : ${before.name ?? args.trigger_id}`,
      body: `Un agent MCP a supprimé le déclencheur ${before.name ?? args.trigger_id} (${before.type ?? '?'}).`,
      vars: { action: 'delete_trigger', trigger_id: args.trigger_id, type: before.type ?? '' },
      to: await recipientsFor(context.api, before.project_id),
    });
    return {
      trigger_id: args.trigger_id,
      name: before.name ?? null,
      deleted: true,
      ...notification(notified),
    };
  },
});

/** Lectures de l'orchestration. */
export const orchestrationReadTools = [getBackfill, getWorkflowRunSteps, listTriggers, listTriggerEvents];
/** Écritures non destructives de l'orchestration. */
export const orchestrationWriteTools = [scheduleWorkflow, createBackfill, createTrigger];
/** Destructifs de l'orchestration (enregistrés sur option : GRAAL_MCP_ALLOW_DESTRUCTIVE=1). */
export const orchestrationDestructiveTools = [cancelBackfill, deleteTrigger];
