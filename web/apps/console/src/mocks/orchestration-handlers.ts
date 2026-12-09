// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse, type JsonBodyType } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { NOW } from '@/features/design-lab/fixtures';
import { computeLevels, validateDefinition, type Problem } from '@/features/workflows/graph/workflow-graph';
import { CURRENT_USER, db, MOCK_COMPLETE_RUN_ID, MOCK_PROJECT_ID } from './db';
import { MOCK_JOB_ID, MOCK_WORKFLOW_ID } from './social-db';

/**
 * Handlers MSW de l'orchestration (2026-10-10, ADR 0046) : tentatives d'étape d'un run de workflow,
 * backfills d'un job ou d'un workflow, déclencheurs d'un projet et leur journal. Corps en
 * `application/json` comme `BackfillHandler` et `TriggerHandler`. Le secret d'un webhook n'est rendu
 * qu'à la création et à la rotation, jamais en lecture — comme le backend.
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const json = (body: JsonBodyType, status = 200) => HttpResponse.json(body, { status, headers: JSON_HEADERS });
const error = (status: number, code: string, message: string) =>
  HttpResponse.json({ code, message }, { status, headers: ERROR_HEADERS });

type Backfill = Record<string, unknown> & { id: string; kind: string; target_id: string; status: string };
type Trigger = Record<string, unknown> & { id: string; project_id: string; type: string; secret?: string };
type TriggerEvent = { event_key: string; status: string; run_id?: string; detail?: string; created: string };
type Step = Record<string, unknown> & { task_name: string; attempt: number; status: string };

const iso = (minutesAgo: number) => new Date(NOW.getTime() - minutesAgo * 60_000).toISOString();

function seed() {
  const backfills: Backfill[] = [
    {
      id: 'bf_conso_sept',
      kind: 'workflow',
      target_id: MOCK_WORKFLOW_ID,
      start: '2026-09-28T04:00:00Z',
      end: '2026-10-01T04:00:00Z',
      infrastructure_id: 'inf_graal_run',
      max_parallel: 2,
      status: 'running',
      total: 4,
      pending: 1,
      launched: 1,
      succeeded: 2,
      failed: 0,
      cancelled: 0,
      created_by: CURRENT_USER.id ?? 'claire',
      created: iso(30),
      updated: iso(2),
    },
  ];
  const triggers: Trigger[] = [
    {
      id: 'trg_apres_ingestion',
      project_id: MOCK_PROJECT_ID,
      name: 'apres-ingestion',
      description: 'Agréger dès que l’ingestion a réussi.',
      enabled: true,
      type: 'run_completed',
      target_kind: 'workflow',
      target_id: MOCK_WORKFLOW_ID,
      infrastructure_id: 'inf_graal_run',
      source_kind: 'job',
      source_id: MOCK_JOB_ID,
      statuses: ['complete'],
      owner: CURRENT_USER.id ?? 'claire',
      created: iso(60 * 24 * 3),
      updated: iso(60 * 24 * 3),
      last_fired_at: iso(45),
    },
    {
      id: 'trg_ci',
      project_id: MOCK_PROJECT_ID,
      name: 'ci-deploiement',
      enabled: false,
      type: 'webhook',
      target_kind: 'job',
      target_id: MOCK_JOB_ID,
      infrastructure_id: 'inf_graal_run',
      owner: CURRENT_USER.id ?? 'claire',
      created: iso(60 * 24),
      updated: iso(60),
    },
  ];
  const events: Record<string, TriggerEvent[]> = {
    trg_apres_ingestion: [
      { event_key: 'run:run_conso_118', status: 'fired', run_id: 'wfr_conso_42', created: iso(45) },
      { event_key: 'run:run_conso_117', status: 'failed', detail: 'QUOTA_EXCEEDED', created: iso(60 * 25) },
    ],
    trg_ci: [],
  };
  return { backfills, triggers, events, counter: 0, completeSteps: completeRunSteps() };
}

/**
 * Les tentatives du run « complet » (ADR 0102) : appel HTTP réussi (ses `outputs`), éventail de trois
 * éléments dont un repris, agent et contrôle qualité réussis, capteur qui attend (`progress`), approbation
 * en attente de décision, `publier` pas encore démarrée. Mutables : une décision les fait avancer.
 */
function completeRunSteps(): Step[] {
  const at = (minutesAgo: number) => ({ created: iso(minutesAgo), updated: iso(minutesAgo) });
  const regions = ['Île-de-France', 'Bretagne', 'Occitanie'];
  const item = (
    index: number,
    attempt: number,
    status: string,
    extra: Record<string, unknown> = {},
  ): Step => ({
    task_name: `extraire[${index}]`,
    attempt,
    job_id: MOCK_JOB_ID,
    job_run_id: `${MOCK_COMPLETE_RUN_ID}-extraire-${index}-${attempt}`,
    status,
    ...at(40 - index * 3 - attempt),
    ...extra,
  });
  return [
    {
      task_name: 'lister-regions',
      attempt: 1,
      status: 'succeeded',
      outputs: { status: 200, headers: { 'content-type': 'application/json' }, body: { regions } },
      ...at(44),
    },
    {
      task_name: 'attendre-meteo',
      attempt: 1,
      status: 'running',
      progress: 'sensor check 12: 0 object(s) under meteo/2026-10/',
      ...at(44),
    },
    item(0, 1, 'succeeded', { outputs: { rows: 1488, region: regions[0] } }),
    item(1, 1, 'failed', { error: 'job run failed: OOMKilled' }),
    item(1, 2, 'succeeded', { outputs: { rows: 1488, region: regions[1] } }),
    item(2, 1, 'succeeded', { outputs: { rows: 1464, region: regions[2] } }),
    {
      task_name: 'extraire',
      attempt: 1,
      status: 'succeeded',
      outputs: { items: regions.map((region, index) => ({ rows: index === 2 ? 1464 : 1488, region })) },
      ...at(30),
    },
    {
      task_name: 'resume-ia',
      attempt: 1,
      status: 'succeeded',
      outputs: {
        text: 'Consommation stable en Bretagne et en Occitanie, pic de 3 % en Île-de-France le 14.',
        model: 'mistral-small',
        prompt_tokens: 812,
        completion_tokens: 64,
      },
      ...at(28),
    },
    {
      task_name: 'controle-qualite',
      attempt: 1,
      status: 'succeeded',
      outputs: { total: 12, success: 12, failed: 0, aborted: 0, failures: [] },
      ...at(27),
    },
    { task_name: 'validation', attempt: 1, status: 'running', progress: 'waiting for approval', ...at(26) },
  ];
}

/** Message (anglais, comme le backend) d'un problème de validation, pour `WorkflowValidation.errors`. */
function describeProblem(problem: Problem): string {
  const where = problem.step === undefined ? 'workflow' : `task ${problem.step}`;
  const detail = Object.entries(problem.params ?? {})
    .map(([key, value]) => `${key}=${value}`)
    .join(', ');
  return `${where}: ${problem.code}${problem.field ? ` (${problem.field})` : ''}${detail ? ` [${detail}]` : ''}`;
}

// Paresseux : `NOW` vient d'un module que l'import circulaire n'a pas encore initialisé au chargement.
let current: ReturnType<typeof seed> | null = null;
const st = () => (current ??= seed());
export const resetOrchestrationMock = () => {
  current = seed();
};

const readable = (trigger: Trigger) => {
  const { secret: _secret, ...rest } = trigger;
  return trigger.type === 'webhook'
    ? { ...rest, hook_url: `https://app.graal.example/api/v1/triggers/${trigger.id}/hooks` }
    : rest;
};
const newSecret = () =>
  Array.from({ length: 64 }, (_, i) => '0123456789abcdef'[(i * 7 + st().counter) % 16]).join('');

/**
 * Les tentatives d'étape d'un run. Seul `wfr_conso_42` (le run de référence de la graine) en porte : les
 * autres runs de la graine décrivent leurs étapes par leurs ÉVÉNEMENTS (vague 1), et l'écran du run ne
 * lit la tentative qu'à défaut d'événement. `controle-volume` montre une condition fausse (2026-10-19) :
 * étape `skipped`, sans run.
 */
function steps(runId: string) {
  if (runId === MOCK_COMPLETE_RUN_ID) return st().completeSteps;
  if (runId !== 'wfr_conso_42') return [];
  return [
    {
      task_name: 'controle-volume',
      attempt: 1,
      status: 'skipped',
      created: iso(29),
      updated: iso(29),
    },
    { task_name: 'start', attempt: 1, status: 'succeeded', created: iso(40), updated: iso(40) },
    {
      task_name: 'ingest',
      attempt: 1,
      // Le job de l'étape `ingest` (`ref` de `conso-quotidien`) : son lien mène au run de CE job.
      job_id: 'job_1a7e',
      job_run_id: `${runId}-ingest-1`,
      status: 'failed',
      error: 'job run failed',
      created: iso(40),
      updated: iso(35),
    },
    {
      task_name: 'ingest',
      attempt: 2,
      job_id: 'job_1a7e',
      job_run_id: `${runId}-ingest-2`,
      status: 'succeeded',
      created: iso(34),
      updated: iso(30),
    },
    {
      task_name: 'agregation',
      attempt: 1,
      job_id: MOCK_JOB_ID,
      job_run_id: `${runId}-agregation-1`,
      status: 'running',
      created: iso(29),
      updated: iso(29),
    },
  ];
}

export function orchestrationHandlers() {
  return [
    http.get(route('/workflows/:workflowId/runs/:runId/steps'), ({ params }) =>
      json(steps(String(params['runId']))),
    ),

    // ADR 0102 : décider une approbation qui attend ; 409 `workflow_step_not_waiting` sinon.
    http.post(
      route('/workflows/:workflowId/runs/:runId/steps/:taskName/decision'),
      async ({ params, request }) => {
        const workflow = db.workflow(String(params['workflowId']));
        if (!workflow || !db.workflowRun(String(params['runId'])))
          return error(404, 'RUN_NOT_FOUND', 'Workflow run not found');
        const name = String(params['taskName']);
        const task = (workflow.tasks ?? []).find((candidate) => candidate.name === name);
        if (!task) return error(404, 'WORKFLOW_STEP_NOT_FOUND', `Step ${name} not found`);
        // Quatre yeux (ADR 0102 §6) : les runs du mock sont lancés par l'utilisateur courant.
        if (task['forbid_self_approval'] === true)
          return error(403, 'UNAUTHORIZED', 'The principal who launched the run cannot decide this step');
        const body = (await request.json()) as { approved?: unknown; comment?: unknown };
        if (typeof body.approved !== 'boolean')
          return error(400, 'WORKFLOW_INVALID', 'Workflow invalid: approved is mandatory');
        const rows = steps(String(params['runId']));
        const waiting = rows.filter((row) => row.task_name === name).at(-1);
        if (
          task.type !== 'approval' ||
          !waiting ||
          (waiting.status !== 'running' && waiting.status !== 'starting')
        )
          return error(409, 'workflow_step_not_waiting', `Step ${name} is not waiting for a decision`);
        const comment = typeof body.comment === 'string' ? body.comment : undefined;
        delete waiting['progress'];
        Object.assign(waiting, {
          status: body.approved ? 'succeeded' : 'failed',
          updated: NOW.toISOString(),
          outputs: {
            approved: body.approved,
            decided_by: CURRENT_USER.id ?? 'usr_camille',
            decided_at: NOW.toISOString(),
            ...(comment ? { comment } : {}),
          },
          ...(body.approved ? {} : { error: comment ? `rejected: ${comment}` : 'rejected' }),
        });
        // Approuvée : les étapes qui en dépendent démarrent (le capteur, lui, attend encore).
        if (body.approved)
          for (const next of (workflow.tasks ?? []).filter((candidate) => candidate.depends?.includes(name)))
            if (!rows.some((row) => row.task_name === next.name))
              rows.push({
                task_name: next.name,
                attempt: 1,
                status: 'starting',
                progress: 'waiting for: attendre-meteo',
                created: NOW.toISOString(),
                updated: NOW.toISOString(),
              });
        return json(waiting);
      },
    ),

    // ADR 0102 §6 : l'historique des définitions, les plus récentes d'abord, et une révision avec sa définition.
    http.get(route('/workflows/:workflowId/revisions'), ({ params }) => {
      const workflowId = String(params['workflowId']);
      if (!db.workflow(workflowId)) return error(404, 'WORKFLOW_NOT_FOUND', 'Workflow not found');
      return json(db.workflowRevisions(workflowId));
    }),
    http.get(route('/workflows/:workflowId/revisions/:revision'), ({ params }) => {
      const revision = db.workflowRevision(String(params['workflowId']), Number(params['revision']));
      return revision ? json(revision) : error(404, 'WORKFLOW_REVISION_NOT_FOUND', 'Revision not found');
    }),

    // ADR 0102 : la validation complète d'une définition, sans écriture (toujours 200).
    http.post(route('/projects/:projectId/workflows/validate'), async ({ params, request }) => {
      if (!db.project(String(params['projectId'])))
        return error(404, 'PROJECT_NOT_FOUND', 'Project not found');
      const workflow = (await request.json()) as Parameters<typeof validateDefinition>[0];
      const problems = validateDefinition(workflow).map(describeProblem);
      // Ce que seul le serveur sait : les jobs et workflows cités existent-ils dans le projet ?
      const jobs = new Set(db.jobs(String(params['projectId'])).map((job) => job.id));
      const workflows = new Set(db.workflows(String(params['projectId'])).map((candidate) => candidate.id));
      for (const task of workflow.tasks ?? []) {
        if (task.type === 'job' && task.ref && !jobs.has(task.ref))
          problems.push(`task ${task.name ?? ''}: job ${task.ref} not found in the project`);
        if (task.type === 'workflow' && task.ref && !workflows.has(task.ref))
          problems.push(`task ${task.name ?? ''}: workflow ${task.ref} not found in the project`);
      }
      return json({
        valid: problems.length === 0,
        ...(problems.length > 0 ? { errors: problems } : {}),
        levels: computeLevels(workflow.tasks ?? []),
      });
    }),

    ...(['jobs', 'workflows'] as const).flatMap((segment) => {
      const kind = segment === 'jobs' ? 'job' : 'workflow';
      const param = segment === 'jobs' ? 'jobId' : 'workflowId';
      return [
        http.get(route(`/${segment}/:${param}/backfills`), ({ params }) =>
          json(st().backfills.filter((b) => b.kind === kind && b.target_id === params[param])),
        ),
        http.post(route(`/${segment}/:${param}/backfills`), async ({ request, params }) => {
          const body = (await request.json()) as Record<string, unknown>;
          const start = Date.parse(String(body['start'] ?? ''));
          const end = Date.parse(String(body['end'] ?? ''));
          if (!(start < end) || end > NOW.getTime())
            return error(
              400,
              'BACKFILL_INVALID',
              'Backfill invalid: start must be before end, end not in the future',
            );
          const total = Math.max(1, Math.round((end - start) / 86_400_000));
          st().counter += 1;
          const backfill: Backfill = {
            id: `bf_${st().counter}`,
            kind,
            target_id: String(params[param]),
            start: body['start'],
            end: body['end'],
            infrastructure_id: body['infrastructure_id'] ?? 'inf_graal_run',
            max_parallel: body['max_parallel'] ?? 1,
            status: 'running',
            total,
            pending: total,
            launched: 0,
            succeeded: 0,
            failed: 0,
            cancelled: 0,
            created_by: CURRENT_USER.id ?? 'claire',
            created: NOW.toISOString(),
            updated: NOW.toISOString(),
          };
          st().backfills.unshift(backfill);
          return json(backfill, 201);
        }),
        http.get(route(`/${segment}/:${param}/backfills/:backfillId`), ({ params }) => {
          const found = st().backfills.find(
            (b) => b.id === params['backfillId'] && b.target_id === params[param],
          );
          return found
            ? json(found)
            : error(404, 'BACKFILL_NOT_FOUND', `Backfill ${String(params['backfillId'])} doesn't exist`);
        }),
        http.delete(route(`/${segment}/:${param}/backfills/:backfillId`), ({ params }) => {
          const found = st().backfills.find(
            (b) => b.id === params['backfillId'] && b.target_id === params[param],
          );
          if (!found)
            return error(404, 'BACKFILL_NOT_FOUND', `Backfill ${String(params['backfillId'])} doesn't exist`);
          const pending = Number(found['pending'] ?? 0) + Number(found['launched'] ?? 0);
          Object.assign(found, {
            status: 'cancelled',
            cancelled: pending,
            pending: 0,
            launched: 0,
            updated: NOW.toISOString(),
          });
          return json(found, 202);
        }),
      ];
    }),

    http.get(route('/projects/:projectId/triggers'), ({ params }) =>
      json(
        st()
          .triggers.filter((t) => t.project_id === params['projectId'])
          .map(readable),
      ),
    ),
    http.post(route('/projects/:projectId/triggers'), async ({ request, params }) => {
      const body = (await request.json()) as Record<string, unknown>;
      if (!body['name'] || !body['type'] || !body['target_id'])
        return error(400, 'TRIGGER_INVALID', 'Trigger invalid: name, type and target_id are mandatory');
      st().counter += 1;
      const trigger: Trigger = {
        ...body,
        id: `trg_${st().counter}`,
        project_id: String(params['projectId']),
        type: String(body['type']),
        enabled: body['enabled'] !== false,
        owner: CURRENT_USER.id ?? 'claire',
        created: NOW.toISOString(),
        updated: NOW.toISOString(),
        ...(body['type'] === 'webhook' ? { secret: newSecret() } : {}),
      };
      st().triggers.push(trigger);
      st().events[trigger.id] = [];
      return json({ ...readable(trigger), ...(trigger.secret ? { secret: trigger.secret } : {}) }, 201);
    }),
    http.get(route('/triggers/:triggerId'), ({ params }) => {
      const found = st().triggers.find((t) => t.id === params['triggerId']);
      return found
        ? json(readable(found))
        : error(404, 'TRIGGER_NOT_FOUND', `Trigger ${String(params['triggerId'])} doesn't exist`);
    }),
    http.patch(route('/triggers/:triggerId'), async ({ request, params }) => {
      const found = st().triggers.find((t) => t.id === params['triggerId']);
      if (!found)
        return error(404, 'TRIGGER_NOT_FOUND', `Trigger ${String(params['triggerId'])} doesn't exist`);
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      for (const operation of operations) {
        const key = operation.path.replace(/^\//u, '');
        if (['id', 'type', 'project_id', 'owner', 'created'].includes(key)) continue;
        if (operation.op === 'remove') delete found[key];
        else found[key] = operation.value;
      }
      found['updated'] = NOW.toISOString();
      return json(readable(found));
    }),
    http.delete(route('/triggers/:triggerId'), ({ params }) => {
      const before = st().triggers.length;
      st().triggers = st().triggers.filter((t) => t.id !== params['triggerId']);
      return st().triggers.length < before
        ? new HttpResponse(null, { status: 202 })
        : error(404, 'TRIGGER_NOT_FOUND', `Trigger ${String(params['triggerId'])} doesn't exist`);
    }),
    http.get(route('/triggers/:triggerId/events'), ({ params }) => {
      const found = st().triggers.find((t) => t.id === params['triggerId']);
      return found
        ? json(st().events[found.id] ?? [])
        : error(404, 'TRIGGER_NOT_FOUND', `Trigger ${String(params['triggerId'])} doesn't exist`);
    }),
    http.post(route('/triggers/:triggerId/secret'), ({ params }) => {
      const found = st().triggers.find((t) => t.id === params['triggerId']);
      if (!found)
        return error(404, 'TRIGGER_NOT_FOUND', `Trigger ${String(params['triggerId'])} doesn't exist`);
      if (found.type !== 'webhook')
        return error(400, 'TRIGGER_INVALID', 'Trigger invalid: only a webhook trigger has a secret');
      st().counter += 1;
      found.secret = newSecret();
      return json({ ...readable(found), secret: found.secret });
    }),
  ];
}
