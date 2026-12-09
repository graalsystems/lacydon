// SPDX-License-Identifier: Apache-2.0
import { error, type FakeRequest, type FakeResponse } from './fake-api.ts';
import { fakeExtra, type ExtraContext } from './fake-extra.ts';

/**
 * Routes du faux `graal-api` pour l'écriture des workflows (ADR 0102) : valider sans écrire
 * (`validateWorkflow`, `application/json`), créer (`createWorkflowForProject`, média `vnd` EXACT
 * comme `RestApiConfig`), appliquer par nom (`applyWorkflowByName`, PUT, 201 créé / 200 mis à jour),
 * lire les révisions (`findWorkflowRevisions`, `findWorkflowRevision`, `application/json` seulement,
 * §6) : une création écrit la révision 1, un apply qui change la définition en ajoute une.
 *
 * La validation reprend celle de `WorkflowDag.of` dans son ordre : au moins une étape, noms uniques,
 * dépendances connues, pas de cycle, un `ref` de job connu du projet ; `levels` = étapes par
 * profondeur. Chargé par `fake-extra.ts` (cycle d'import voulu) : rien n'est lu au chargement.
 */

type Route = {
  method: string;
  pattern: RegExp;
  operationId: string;
  handle: (request: FakeRequest, params: string[], context: ExtraContext) => FakeResponse;
};

type Task = { name?: string; type?: string; depends?: string[]; ref?: string };
type Body = Record<string, unknown> & { name?: string; tasks?: Task[]; identity_id?: string };

const WORKFLOW_MEDIA = 'application/vnd.graal.systems.v1.workflow+json';
const workflowResponse = (body: unknown, status = 200): FakeResponse => ({
  status,
  headers: { 'Content-Type': WORKFLOW_MEDIA },
  body,
});

/** Corps reçus par les routes d'écriture et de validation, pour les tests. */
const received: Array<{ operationId: string; body: unknown; contentType?: string | undefined }> = [];

/** Planté dans une révision de `wf_daily` (une alerte webhook) : aucun outil ne doit le rendre. */
export const REVISION_PLANTED_SECRET = 'secret-d-alerte-d-une-revision-ne-doit-pas-sortir';

type Revision = {
  workflow_id: string;
  revision: number;
  created: string;
  author: string;
  name: string;
  tasks_count: number;
  definition: Record<string, unknown>;
};

/** Trois révisions de `wf_daily` : la 2 porte un long script et une alerte à secret. */
function seedRevisions(): Map<string, Revision[]> {
  const base = { id: 'wf_daily', name: 'conso-daily-pipeline', project_id: 'prj_conso' };
  const revision = (
    number: number,
    created: string,
    author: string,
    definition: Record<string, unknown>,
  ) => ({
    workflow_id: 'wf_daily',
    revision: number,
    created,
    author,
    name: base.name,
    tasks_count: (definition['tasks'] as unknown[]).length,
    definition: { ...base, ...definition },
  });
  return new Map([
    [
      'wf_daily',
      [
        revision(1, '2026-09-20T08:00:00Z', 'usr_camille', {
          tasks: [
            { type: 'start', name: 'start' },
            { type: 'job', name: 'ingest', ref: 'job_1a7e', depends: ['start'] },
          ],
        }),
        revision(2, '2026-09-22T08:00:00Z', 'agent-mcp', {
          tasks: [
            { type: 'start', name: 'start' },
            { type: 'job', name: 'ingest', ref: 'job_1a7e', depends: ['start'] },
            { type: 'script', name: 'clean', depends: ['ingest'], script: 'echo nettoyage\n'.repeat(400) },
          ],
          notifications: [
            { type: 'webhook', url: 'https://hooks.example.com/x', secret: REVISION_PLANTED_SECRET },
          ],
        }),
        revision(3, '2026-09-23T08:00:00Z', 'usr_camille', {
          tasks: [
            { type: 'start', name: 'start' },
            { type: 'job', name: 'ingest', depends: ['start'] },
            { type: 'job', name: 'aggregate', depends: ['ingest'] },
          ],
          schedule: { type: 'cron', cron_expression: '0 5 * * *' },
        }),
      ],
    ],
  ]);
}

let revisions = seedRevisions();

export const fakeWorkflows = {
  received: () => received,
  revisions: (workflowId: string) => revisions.get(workflowId) ?? [],
  reset: () => {
    received.length = 0;
    revisions = seedRevisions();
  },
};

/** Écrit une révision si la définition a changé depuis la dernière (`WorkflowManager`, §6). */
function recordRevision(workflow: Record<string, unknown>, author: string): void {
  const workflowId = String(workflow['id']);
  const list = revisions.get(workflowId) ?? [];
  const { updated: _updated, ...definition } = structuredClone(workflow);
  const last = list.at(-1);
  if (last && JSON.stringify(last.definition) === JSON.stringify(definition)) return;
  list.push({
    workflow_id: workflowId,
    revision: (last?.revision ?? 0) + 1,
    created: new Date().toISOString(),
    author,
    name: String(workflow['name'] ?? ''),
    tasks_count: Array.isArray(workflow['tasks']) ? workflow['tasks'].length : 0,
    definition,
  });
  revisions.set(workflowId, list);
}

const jsonResponse = (body: unknown): FakeResponse => ({
  status: 200,
  headers: { 'Content-Type': 'application/json' },
  body,
});

const notAcceptable = (request: FakeRequest) =>
  request.headers['accept'] === 'application/json'
    ? undefined
    : error(406, 'NOT_ACCEPTABLE', 'Accept: application/json');

export function validate(body: Body, context: ExtraContext, projectId: string) {
  const tasks = Array.isArray(body.tasks) ? body.tasks : [];
  const errors: string[] = [];
  if (tasks.length === 0) errors.push('aucune étape');
  const names = new Set<string>();
  for (const task of tasks) {
    if (!task.name || names.has(task.name)) errors.push(`nom d'étape vide ou en double : ${task.name}`);
    if (task.name) names.add(task.name);
    if (
      task.type === 'job' &&
      !context.jobs.some((job) => job.id === task.ref && job.project_id === projectId)
    ) {
      errors.push(`étape « ${task.name} » : job ${task.ref} inconnu du projet`);
    }
  }
  for (const task of tasks) {
    for (const dependency of task.depends ?? []) {
      if (!names.has(dependency)) errors.push(`« ${task.name} » dépend de « ${dependency} », inconnue`);
    }
  }
  const levels: string[][] = [];
  const placed = new Set<string>();
  while (errors.length === 0 && placed.size < tasks.length) {
    const level = tasks
      .filter((task) => !placed.has(task.name!) && (task.depends ?? []).every((name) => placed.has(name)))
      .map((task) => task.name!);
    if (level.length === 0) {
      errors.push('cycle');
      break;
    }
    level.forEach((name) => placed.add(name));
    levels.push(level);
  }
  return { valid: errors.length === 0, errors, levels: errors.length === 0 ? levels : [] };
}

function invalid(errors: string[]): FakeResponse {
  return error(400, 'WORKFLOW_INVALID', errors.join(' ; '));
}

function store(body: Body, projectId: string, existing?: Record<string, unknown>): Record<string, unknown> {
  const now = new Date().toISOString();
  if (existing) {
    // `WorkflowManager.updateWorkflow` : identité, projet, propriétaire, création restent ceux de l'ancien.
    const kept = pick(existing, ['id', 'project_id', 'owner', 'identity_id', 'created']);
    for (const key of Object.keys(existing)) delete existing[key];
    Object.assign(existing, body, kept, { updated: now });
    recordRevision(existing, 'agent-mcp');
    return existing;
  }
  const workflow = {
    ...body,
    id: `wf_${Math.random().toString(36).slice(2, 8)}`,
    project_id: projectId,
    owner: body['owner'] ?? 'agent-mcp',
    created: now,
    updated: now,
  } as Record<string, unknown> & { id: string; name: string; project_id: string; tasks: unknown[] };
  fakeExtra.workflows().push(workflow);
  recordRevision(workflow, String(workflow['owner']));
  return workflow;
}

function pick(source: Record<string, unknown>, keys: string[]): Record<string, unknown> {
  return Object.fromEntries(keys.filter((key) => source[key] !== undefined).map((key) => [key, source[key]]));
}

const projectMissing = (context: ExtraContext, projectId: string) =>
  context.projects.some((project) => project['id'] === projectId)
    ? undefined
    : error(404, 'PROJECT_NOT_FOUND', `Projet ${projectId} inconnu.`);

export const WORKFLOW_ROUTES: Route[] = [
  {
    method: 'POST',
    pattern: /^\/projects\/([^/]+)\/workflows\/validate$/,
    operationId: 'validateWorkflow',
    handle: (request, [projectId], context) => {
      received.push({
        operationId: 'validateWorkflow',
        body: request.body,
        contentType: request.headers['content-type'],
      });
      if (request.headers['accept'] !== 'application/json')
        return error(406, 'NOT_ACCEPTABLE', 'Accept: application/json');
      const missing = projectMissing(context, projectId!);
      if (missing) return missing;
      return {
        status: 200,
        headers: { 'Content-Type': 'application/json' },
        body: validate((request.body ?? {}) as Body, context, projectId!),
      };
    },
  },
  {
    method: 'POST',
    pattern: /^\/projects\/([^/]+)\/workflows$/,
    operationId: 'createWorkflowForProject',
    handle: (request, [projectId], context) => {
      const contentType = request.headers['content-type'];
      received.push({ operationId: 'createWorkflowForProject', body: request.body, contentType });
      // `RequestPredicates.contentType(DATA_WORKFLOW)` : un autre média ne trouve aucune route.
      if (!contentType?.startsWith(WORKFLOW_MEDIA)) return error(404, 'NOT_FOUND', 'Aucune route.');
      const missing = projectMissing(context, projectId!);
      if (missing) return missing;
      const body = (request.body ?? {}) as Body;
      if (!body.identity_id) return error(400, 'MISSING_PARAMETER', 'Parameter identity_id is mandatory');
      const verdict = validate(body, context, projectId!);
      if (!verdict.valid) return invalid(verdict.errors);
      return workflowResponse(store(body, projectId!), 201);
    },
  },
  {
    method: 'PUT',
    pattern: /^\/projects\/([^/]+)\/apply\/workflows\/([^/]+)$/,
    operationId: 'applyWorkflowByName',
    handle: (request, [projectId, name], context) => {
      received.push({
        operationId: 'applyWorkflowByName',
        body: request.body,
        contentType: request.headers['content-type'],
      });
      const missing = projectMissing(context, projectId!);
      if (missing) return missing;
      const body = (request.body ?? {}) as Body;
      if (body.name !== undefined && body.name !== name) {
        return error(400, 'APPLY_NAME_MISMATCH', `Le corps nomme « ${body.name} », le chemin « ${name} ».`);
      }
      const same = fakeExtra
        .workflows()
        .filter((item) => item.project_id === projectId && item.name === name);
      if (same.length > 1) return error(400, 'APPLY_AMBIGUOUS_NAME', `${same.length} workflows « ${name} ».`);
      const verdict = validate(body, context, projectId!);
      if (!verdict.valid) return invalid(verdict.errors);
      if (same.length === 0 && !body.identity_id) {
        return error(400, 'MISSING_PARAMETER', 'Parameter identity_id is mandatory');
      }
      const existing = same[0] as Record<string, unknown> | undefined;
      return workflowResponse(store({ ...body, name: name! }, projectId!, existing), existing ? 200 : 201);
    },
  },
  {
    method: 'GET',
    pattern: /^\/workflows\/([^/]+)\/revisions$/,
    operationId: 'findWorkflowRevisions',
    handle: (request, [workflowId]) => {
      const refused = notAcceptable(request);
      if (refused) return refused;
      if (!fakeExtra.workflows().some((workflow) => workflow.id === workflowId)) {
        return error(404, 'WORKFLOW_NOT_FOUND', `Workflow ${workflowId} inconnu.`);
      }
      return jsonResponse(
        fakeWorkflows
          .revisions(workflowId!)
          .map(({ definition: _definition, ...summary }) => summary)
          .reverse(),
      );
    },
  },
  {
    method: 'GET',
    pattern: /^\/workflows\/([^/]+)\/revisions\/([^/]+)$/,
    operationId: 'findWorkflowRevision',
    handle: (request, [workflowId, number]) => {
      const refused = notAcceptable(request);
      if (refused) return refused;
      const found = fakeWorkflows.revisions(workflowId!).find((item) => String(item.revision) === number);
      return found
        ? jsonResponse(found)
        : error(404, 'WORKFLOW_REVISION_NOT_FOUND', `Révision ${number} du workflow ${workflowId} inconnue.`);
    },
  },
];
