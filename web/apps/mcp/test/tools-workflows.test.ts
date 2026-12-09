// SPDX-License-Identifier: Apache-2.0
import { readFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { fake } from '../src/testing/fake-api.ts';
import { fakeExtra } from '../src/testing/fake-extra.ts';
import { fakeWorkflows, REVISION_PLANTED_SECRET } from '../src/testing/fake-workflows.ts';
import {
  definitionProblems,
  TASK_TYPES,
  taskShape,
  toContractTask,
  WORKFLOW_TOOL_NAMES,
} from '../src/tools/workflows.ts';
import {
  connect,
  FAKE_CLIENT_ID,
  FAKE_CLIENT_SECRET,
  FAKE_PROJECT,
  FAKE_REALM,
  FAKE_TENANT,
  msw,
  testConfig,
  type Harness,
} from './harness.ts';

/** Écrire, valider et piloter un workflow (ADR 0102), contre le faux (`src/testing/fake-workflows.ts`). */

const here = dirname(fileURLToPath(import.meta.url));
const repoRoot = resolve(here, '../../../..');

let harness: Harness;
const exercised = new Set<string>();

async function call(session: Harness, name: string, args: Record<string, unknown> = {}) {
  exercised.add(name);
  return session.call(name, args);
}

beforeAll(() => msw.listen({ onUnhandledRequest: 'error' }));
afterEach(() => msw.resetHandlers());
afterAll(() => msw.close());

beforeEach(async () => {
  fake.reset();
  harness = await connect();
});
afterEach(async () => {
  await harness.close();
});

/** Une étape de chaque type du contrat, avec ses champs propres. */
const ONE_OF_EACH = [
  { name: 'start', type: 'start' },
  {
    name: 'extract',
    type: 'job',
    ref: 'job_1a7e',
    depends: ['start'],
    parameters: { region: '{{ params.region }}', full: true },
    infrastructure_id: 'inf_k3d',
    retries: 2,
    timeout_seconds: 600,
  },
  {
    name: 'files',
    type: 'http',
    depends: ['extract'],
    method: 'POST',
    connection_id: 'cnx_api',
    path: '/v1/files/{{ steps.extract.outputs.batch | urlencode }}',
    headers: { 'X-Run': '{{ run.id }}' },
    body: '{"rows": {{ steps.extract.outputs.rows }}}',
    expected_status: [200, 201],
  },
  {
    name: 'load',
    type: 'script',
    depends: ['files'],
    script: 'echo "$GRAAL_WORKFLOW_PARAMETERS"',
    parameters: ['file={{ item }}'],
    for_each: '{{ steps.files.outputs.body.items }}',
    max_parallel: 8,
    lock: 'dlt-state',
  },
  {
    name: 'sub',
    type: 'workflow',
    ref: 'wf_daily',
    depends: ['load'],
    parameters: ['day={{ run.logical_date }}'],
  },
  { name: 'pause', type: 'time', depends: ['sub'], duration_seconds: 60 },
  { name: 'gate', type: 'condition', depends: ['pause'], expression: 'steps.extract.outputs.rows > 0' },
  {
    name: 'summary',
    type: 'agent',
    depends: ['gate'],
    prompt: 'Summarise {{ steps.extract.outputs | json }}',
    output_format: 'json',
  },
  {
    name: 'score',
    type: 'inference',
    depends: ['summary'],
    provider: 'endpoint',
    endpoint_id: 'ept_prevision',
    input: '{{ steps.extract.outputs.sample }}',
  },
  {
    name: 'quality',
    type: 'catalog',
    depends: ['score'],
    action: 'check_quality',
    connection_id: 'cnx_om',
    entity: 'svc.db.schema.table',
    max_failures: 1,
  },
  {
    name: 'arrived',
    type: 'wait',
    depends: ['quality'],
    sensor: 'object',
    bucket_id: 'bkt_conso',
    prefix: 'raw/{{ run.logical_date }}/',
    timeout_seconds: 172_800,
    soft_fail: true,
  },
  {
    name: 'publish',
    type: 'approval',
    depends: ['arrived'],
    approvers: ['usr_camille'],
    message: 'Publier ?',
    on_timeout: 'fail',
    forbid_self_approval: true,
  },
  { name: 'failed', type: 'error', depends: ['publish'], trigger_rule: 'one_failed', message: 'refusé' },
  { name: 'end', type: 'end', depends: ['publish'], position: { x: 10, y: 20 } },
];

describe('types d’étape et sérialisation', () => {
  it('les types d’étape sont exactement ceux du discriminant `Task` du contrat', () => {
    const contract = parse(
      readFileSync(join(repoRoot, 'backend/protocol/src/main/resources/merged.yaml'), 'utf8'),
    ) as { components: { schemas: { Task: { discriminator: { mapping: Record<string, string> } } } } };
    expect([...TASK_TYPES].sort()).toEqual(
      Object.keys(contract.components.schemas.Task.discriminator.mapping).sort(),
    );
    expect(new Set(ONE_OF_EACH.map((task) => task.type))).toEqual(new Set(TASK_TYPES));
  });

  it('chaque type se lit et s’écrit tel que le contrat le lit : paramètres en "name=value", rien d’absent', () => {
    const serialized = ONE_OF_EACH.map((task) => toContractTask(taskShape.parse(task)));
    expect(serialized[1]).toEqual({
      name: 'extract',
      type: 'job',
      ref: 'job_1a7e',
      depends: ['start'],
      parameters: ['region={{ params.region }}', 'full=true'],
      infrastructure_id: 'inf_k3d',
      retries: 2,
      timeout_seconds: 600,
    });
    expect(serialized[3]).toMatchObject({
      parameters: ['file={{ item }}'],
      for_each: '{{ steps.files.outputs.body.items }}',
    });
    for (const [index, task] of ONE_OF_EACH.entries()) {
      const { parameters: _ignored, ...rest } = task as Record<string, unknown>;
      expect(serialized[index]).toMatchObject(rest);
      expect(Object.values(serialized[index]!)).not.toContain(undefined);
    }
    expect(definitionProblems({ tasks: ONE_OF_EACH.map((task) => taskShape.parse(task)) })).toEqual([]);
  });

  it('un champ inconnu ou d’un autre type est refusé, pas retiré en silence', () => {
    expect(taskShape.safeParse({ name: 'a', type: 'job', ref: 'j', command: 'x' }).success).toBe(false);
    expect(taskShape.safeParse({ name: 'a', type: 'approval', prompt: 'x' }).success).toBe(false);
    expect(taskShape.safeParse({ name: 'a', type: 'approval', forbid_self_approval: 'yes' }).success).toBe(
      false,
    );
    expect(taskShape.safeParse({ name: 'a', type: 'nope' }).success).toBe(false);
    expect(
      taskShape.safeParse({ name: 'a', type: 'wait', sensor: 'run', timeout_seconds: 604_801 }).success,
    ).toBe(false);
    expect(taskShape.safeParse({ name: 'a', type: 'job', ref: 'j', timeout_seconds: 86_401 }).success).toBe(
      false,
    );
  });

  it('les contrôles croisés bon marché nomment chaque faute', () => {
    const tasks = [
      { name: 'a', type: 'job', ref: 'j', depends: ['b'], infrastructure_id: 'i', device_id: 'd' },
      { name: 'b', type: 'job', ref: 'j', depends: ['a', 'ghost'], parameters: { db_password: 'x' } },
      { name: 'b', type: 'time' },
      {
        name: 'h',
        type: 'http',
        url: 'https://api.example.com',
        connection_id: 'c',
        headers: { Authorization: 'x', 'X-Api-Key': 'y' },
      },
      { name: 'p', type: 'approval', for_each: '[1]' },
      { name: 'm', type: 'script', script: 'x', max_parallel: 2 },
      { name: 'ag', type: 'agent', provider: 'a2a', prompt: 'x' },
      { name: 'in', type: 'inference', provider: 'kserve_v2' },
      { name: 'cat', type: 'catalog', action: 'add_lineage', connection_id: 'c' },
      { name: 'w1', type: 'wait', sensor: 'run', job_id: 'j', workflow_id: 'w' },
      { name: 'w2', type: 'wait', sensor: 'object', bucket_id: 'b' },
    ].map((task) => taskShape.parse(task));
    const problems = definitionProblems({
      tasks,
      inputs: [{ name: 'region', enum: ['11', '44'], default: '75' }, { name: 'region' }],
      schedule: { cron_expression: '0 5 * *' },
    });
    for (const expected of [
      'step name "b" is used twice',
      'step "b" depends on unknown step "ghost"',
      'step "a": at most one of infrastructure_id and device_id',
      'names a secret',
      'step "b": exactly one of duration_seconds and until',
      'step "h": exactly one of connection_id and url',
      'header "Authorization" refused',
      'header "X-Api-Key" refused',
      'for_each is not allowed on approval',
      'max_parallel needs for_each',
      'provider a2a needs connection_id',
      'provider kserve_v2 needs connection_id',
      'provider kserve_v2 needs model',
      'add_lineage needs entity',
      'add_lineage needs upstream',
      'sensor run needs exactly one of job_id and workflow_id',
      'sensor object needs bucket_id and prefix',
      'cycle: a → b → a',
      'input "region": default is not one of enum',
      'input "region" declared twice',
      'is not a 5-field cron',
    ]) {
      expect(
        problems.some((problem) => problem.includes(expected)),
        expected,
      ).toBe(true);
    }
  });
});

const DEFINITION = {
  project_id: FAKE_PROJECT,
  tasks: [
    { name: 'ingest', type: 'job', ref: 'job_1a7e', parameters: { region: '{{ params.region }}' } },
    { name: 'aggregate', type: 'job', ref: 'job_8f2c', depends: ['ingest'] },
    { name: 'notify', type: 'http', url: 'https://hooks.example.com/x', method: 'POST', depends: ['ingest'] },
    { name: 'publish', type: 'approval', depends: ['aggregate', 'notify'] },
  ],
  inputs: [{ name: 'region', type: 'string', required: true, enum: ['11', '44'] }],
  max_parallel_tasks: 2,
};

describe('validate_workflow', () => {
  it('rend le verdict de graal-api (valid, errors, levels) sans rien écrire', async () => {
    const before = fakeExtra.workflows().length;
    const { payload, isError } = await call(harness, 'validate_workflow', DEFINITION);
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({
      valid: true,
      errors: [],
      levels: [['ingest'], ['aggregate', 'notify'], ['publish']],
      checked_by: 'graal-api',
    });
    const sent = fakeWorkflows.received().at(-1)!;
    expect(sent).toMatchObject({ operationId: 'validateWorkflow', contentType: 'application/json' });
    expect((sent.body as { tasks: Array<{ parameters?: string[] }> }).tasks[0]!.parameters).toEqual([
      'region={{ params.region }}',
    ]);
    expect(fakeExtra.workflows()).toHaveLength(before);
    expect(fake.notifications()).toHaveLength(0);

    const unknownJob = await call(harness, 'validate_workflow', {
      project_id: FAKE_PROJECT,
      tasks: [{ name: 'x', type: 'job', ref: 'job_absent' }],
    });
    expect(unknownJob.payload).toMatchObject({ valid: false, checked_by: 'graal-api' });
    expect(unknownJob.payload.errors[0]).toContain('job_absent');
  });

  it('une faute bon marché répond sans réseau, sous la même forme', async () => {
    const { payload } = await call(harness, 'validate_workflow', {
      project_id: FAKE_PROJECT,
      tasks: [{ name: 'a', type: 'job', ref: 'j', depends: ['a'] }],
    });
    expect(payload).toMatchObject({ valid: false, checked_by: 'mcp', levels: [] });
    expect(payload.errors).toEqual(['step "a" depends on itself']);
    expect(fakeWorkflows.received()).toHaveLength(0);
  });

  it('forbid_self_approval (quatre yeux, §6) est le booléen du contrat et part tel quel', async () => {
    const contract = parse(
      readFileSync(join(repoRoot, 'backend/protocol/src/main/resources/merged.yaml'), 'utf8'),
    ) as {
      components: {
        schemas: { ApprovalTask: { allOf: Array<{ properties?: Record<string, { type?: string }> }> } };
      };
    };
    const declared = contract.components.schemas.ApprovalTask.allOf.find((part) => part.properties);
    expect(declared?.properties?.['forbid_self_approval']?.type).toBe('boolean');
    const tasks = DEFINITION.tasks.map((task) =>
      task.type === 'approval' ? { ...task, forbid_self_approval: true } : task,
    );
    const { payload } = await call(harness, 'validate_workflow', { ...DEFINITION, tasks });
    expect(payload).toMatchObject({ valid: true, checked_by: 'graal-api' });
    const sent = fakeWorkflows.received().at(-1)!.body as { tasks: Array<Record<string, unknown>> };
    expect(sent.tasks.find((task) => task['type'] === 'approval')).toMatchObject({
      forbid_self_approval: true,
    });
  });
});

describe('create_workflow', () => {
  it('crée le workflow en média vnd, identité résolue, étapes sérialisées, planification ciblée, et notifie', async () => {
    const { payload, isError } = await call(harness, 'create_workflow', {
      ...DEFINITION,
      name: 'chaine-agent',
      description: 'Chaîne écrite par un agent',
      schedule: { cron_expression: '0 6 * * *', timezone: 'Europe/Paris' },
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ identity_id: 'idn_conso', notified: true });
    expect(payload.workflow.steps).toEqual([
      { name: 'ingest', type: 'job' },
      { name: 'aggregate', type: 'job', depends: ['ingest'] },
      { name: 'notify', type: 'http', depends: ['ingest'] },
      { name: 'publish', type: 'approval', depends: ['aggregate', 'notify'] },
    ]);
    const sent = fakeWorkflows.received().at(-1)!;
    expect(sent.contentType).toBe('application/vnd.graal.systems.v1.workflow+json');
    expect(sent.body).toMatchObject({
      name: 'chaine-agent',
      project_id: FAKE_PROJECT,
      identity_id: 'idn_conso',
      max_parallel_tasks: 2,
      inputs: [{ name: 'region', type: 'string', required: true, enum: ['11', '44'] }],
      schedule: {
        type: 'cron',
        cron_expression: '0 6 * * *',
        infrastructure_id: 'inf_k3d',
        timezone: 'Europe/Paris',
      },
      labels: { 'graal.systems/created-by': 'agent', 'graal.systems/agent': 'agent-mcp' },
    });
    expect(fakeExtra.workflows().find((workflow) => workflow.id === payload.workflow_id)?.name).toBe(
      'chaine-agent',
    );
    expect(fake.notifications().at(-1)?.['vars']).toMatchObject({
      action: 'create_workflow',
      actor: 'agent-mcp',
    });
  });

  it('refuse avant le réseau une définition fautive, et laisse au serveur ce qu’il est seul à savoir', async () => {
    const local = await call(harness, 'create_workflow', {
      project_id: FAKE_PROJECT,
      name: 'x',
      tasks: [{ name: 'w', type: 'wait', sensor: 'http' }],
    });
    expect(local.payload.kind).toBe('precondition_failed');
    expect(local.payload.message).toContain('sensor http needs exactly one of connection_id and url');
    expect(fakeWorkflows.received()).toHaveLength(0);

    const server = await call(harness, 'create_workflow', {
      project_id: FAKE_PROJECT,
      name: 'x',
      tasks: [{ name: 'j', type: 'job', ref: 'job_absent' }],
    });
    expect(server.payload).toMatchObject({ kind: 'api_error', status: 400, code: 'WORKFLOW_INVALID' });
    expect(fake.notifications()).toHaveLength(0);
  });

  it('un schéma faux (champ inconnu dans une étape) est refusé par le protocole', async () => {
    const result = await harness.client.callTool({
      name: 'create_workflow',
      arguments: {
        project_id: FAKE_PROJECT,
        name: 'x',
        tasks: [{ name: 'j', type: 'job', ref: 'j', cmd: 'ls' }],
      },
    });
    expect(result.isError).toBe(true);
    expect((result.content as Array<{ text: string }>)[0]!.text).toContain('Input validation error');
  });
});

describe('update_workflow', () => {
  it('met à jour par nom en PUT application/json, garde planification, alertes et identité, et le dit', async () => {
    const before = fakeExtra.workflows().find((workflow) => workflow.id === 'wf_daily')!;
    before['notifications'] = { on_failure: [{ id: 'ntf_1', type: 'email', to: ['ops@example.com'] }] };
    const { payload, isError } = await call(harness, 'update_workflow', {
      project_id: FAKE_PROJECT,
      name: 'conso-daily-pipeline',
      tasks: [
        { name: 'ingest', type: 'job', ref: 'job_1a7e' },
        { name: 'aggregate', type: 'job', ref: 'job_8f2c', depends: ['ingest'] },
      ],
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({
      workflow_id: 'wf_daily',
      created: false,
      kept_from_current: ['schedule'],
      notified: true,
    });
    const sent = fakeWorkflows.received().at(-1)!;
    expect(sent).toMatchObject({ operationId: 'applyWorkflowByName', contentType: 'application/json' });
    expect(sent.body).toMatchObject({
      schedule: { type: 'cron', cron_expression: '0 5 * * *' },
      notifications: { on_failure: [{ id: 'ntf_1' }] },
    });
    expect(sent.body).not.toHaveProperty('labels');
    const after = fakeExtra.workflows().find((workflow) => workflow.id === 'wf_daily')!;
    expect(after.tasks).toHaveLength(2);
    expect(after.schedule).toMatchObject({ cron_expression: '0 5 * * *' });
    expect(fake.notifications().at(-1)?.['vars']).toMatchObject({
      action: 'update_workflow',
      created: 'false',
    });

    // Rejouer les mêmes arguments n'a pas d'effet de plus (idempotent) : même corps envoyé.
    await call(harness, 'update_workflow', {
      project_id: FAKE_PROJECT,
      name: 'conso-daily-pipeline',
      tasks: [
        { name: 'ingest', type: 'job', ref: 'job_1a7e' },
        { name: 'aggregate', type: 'job', ref: 'job_8f2c', depends: ['ingest'] },
      ],
    });
    const [first, second] = fakeWorkflows.received().slice(-2);
    expect(second!.body).toEqual(first!.body);
  });

  it('crée quand le nom est libre (201) ; [] vide les entrées, null retire un plafond', async () => {
    const created = await call(harness, 'update_workflow', {
      ...DEFINITION,
      name: 'nouvelle-chaine',
    });
    expect(created.payload).toMatchObject({ created: true, kept_from_current: [] });
    expect(fakeWorkflows.received().at(-1)!.body).toMatchObject({
      identity_id: 'idn_conso',
      labels: expect.any(Object),
    });

    const cleared = await call(harness, 'update_workflow', {
      project_id: FAKE_PROJECT,
      name: 'nouvelle-chaine',
      tasks: DEFINITION.tasks,
      inputs: [],
      max_parallel_tasks: null,
    });
    expect(cleared.payload).toMatchObject({ created: false, kept_from_current: [] });
    const body = fakeWorkflows.received().at(-1)!.body as Record<string, unknown>;
    expect(body['inputs']).toEqual([]);
    expect(body).not.toHaveProperty('max_parallel_tasks');
  });

  it('un nom ambigu est refusé avant l’écriture', async () => {
    fakeExtra
      .workflows()
      .push({ id: 'wf_dup', name: 'conso-daily-pipeline', project_id: FAKE_PROJECT, tasks: [] });
    const { payload } = await call(harness, 'update_workflow', {
      project_id: FAKE_PROJECT,
      name: 'conso-daily-pipeline',
      tasks: [{ name: 'ingest', type: 'job', ref: 'job_1a7e' }],
    });
    expect(payload.kind).toBe('precondition_failed');
    expect(fakeWorkflows.received()).toHaveLength(0);
  });
});

describe('decide_workflow_step', () => {
  it('approuve une étape en attente, notifie, et un second avis répond 409 workflow_step_not_waiting', async () => {
    const { payload, isError } = await call(harness, 'decide_workflow_step', {
      workflow_id: 'wf_daily',
      run_id: 'wfr_0002',
      task_name: 'publish',
      approved: true,
      comment: 'Chiffres relus',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({
      approved: true,
      notified: true,
      step: {
        task_name: 'publish',
        status: 'succeeded',
        outputs: { approved: true, comment: 'Chiffres relus' },
      },
    });
    expect(fake.notifications().at(-1)?.['vars']).toMatchObject({
      action: 'decide_workflow_step',
      task_name: 'publish',
      approved: 'true',
    });
    const again = await call(harness, 'decide_workflow_step', {
      workflow_id: 'wf_daily',
      run_id: 'wfr_0002',
      task_name: 'publish',
      approved: false,
    });
    expect(again.payload).toMatchObject({ status: 409, code: 'workflow_step_not_waiting' });
  });

  it('un rejet fait échouer l’étape avec le commentaire pour raison', async () => {
    const { payload } = await call(harness, 'decide_workflow_step', {
      workflow_id: 'wf_daily',
      run_id: 'wfr_0002',
      task_name: 'publish',
      approved: false,
      comment: 'Écart de 12 %',
    });
    expect(payload.step).toMatchObject({ status: 'failed', error: 'Écart de 12 %' });
    const steps = await call(harness, 'get_workflow_run_steps', {
      workflow_id: 'wf_daily',
      run_id: 'wfr_0002',
    });
    expect(
      steps.payload.tasks.find((task: { task_name: string }) => task.task_name === 'publish'),
    ).toMatchObject({
      status: 'failed',
    });
  });
});

describe('get_workflow_revisions', () => {
  it('sans revision : la liste, les plus récentes d’abord, sans définition, bornée par limit', async () => {
    const { payload, isError } = await call(harness, 'get_workflow_revisions', { workflow_id: 'wf_daily' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ workflow_id: 'wf_daily', total: 3 });
    expect(payload.revisions.map((item: { revision: number }) => item.revision)).toEqual([3, 2, 1]);
    expect(payload.revisions[1]).toEqual({
      workflow_id: 'wf_daily',
      revision: 2,
      created: '2026-09-22T08:00:00Z',
      author: 'agent-mcp',
      name: 'conso-daily-pipeline',
      tasks_count: 3,
    });
    expect(payload.truncated).toBeUndefined();

    const short = await call(harness, 'get_workflow_revisions', { workflow_id: 'wf_daily', limit: 1 });
    expect(short.payload).toMatchObject({ total: 3, truncated: true });
    expect(short.payload.revisions).toHaveLength(1);
    expect(short.payload.revisions[0].revision).toBe(3);
  });

  it('avec revision : la définition, passée par le filet anti-secrets et bornée par max_definition_chars', async () => {
    const { payload, isError } = await call(harness, 'get_workflow_revisions', {
      workflow_id: 'wf_daily',
      revision: 2,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.revision).toMatchObject({ revision: 2, author: 'agent-mcp' });
    expect(payload.definition.tasks.map((task: { name: string }) => task.name)).toEqual([
      'start',
      'ingest',
      'clean',
    ]);
    expect(payload.definition_truncated).toBeUndefined();
    expect(JSON.stringify(payload)).not.toContain(REVISION_PLANTED_SECRET);

    const bounded = await call(harness, 'get_workflow_revisions', {
      workflow_id: 'wf_daily',
      revision: 2,
      max_definition_chars: 1000,
    });
    expect(bounded.payload.definition_truncated).toBe(true);
    expect(JSON.stringify(bounded.payload.definition).length).toBeLessThanOrEqual(1000);
    expect(bounded.payload.definition.tasks[2].script).toMatch(/… \(\+\d+ chars\)$/);
    expect(JSON.stringify(bounded.payload)).not.toContain(REVISION_PLANTED_SECRET);

    const missing = await call(harness, 'get_workflow_revisions', { workflow_id: 'wf_daily', revision: 9 });
    expect(missing.payload).toMatchObject({ kind: 'not_found', status: 404 });
  });

  it('une création écrit la révision 1, un update_workflow qui change la définition en ajoute une', async () => {
    const created = await call(harness, 'create_workflow', { ...DEFINITION, name: 'versionne' });
    const workflowId = created.payload.workflow_id as string;
    await call(harness, 'update_workflow', {
      ...DEFINITION,
      name: 'versionne',
      tasks: DEFINITION.tasks.slice(0, 2),
    });
    const { payload } = await call(harness, 'get_workflow_revisions', { workflow_id: workflowId });
    expect(
      payload.revisions.map((item: { revision: number; tasks_count: number }) => [
        item.revision,
        item.tasks_count,
      ]),
    ).toEqual([
      [2, 2],
      [1, 4],
    ]);
  });
});

describe('garde de projet', () => {
  it('un agent limité à un autre projet ne valide, ne crée, n’applique, ne décide ni ne lit de révision', async () => {
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: 'prj_meteo',
          },
        ]),
      }),
    );
    for (const [name, args] of [
      ['validate_workflow', DEFINITION],
      ['create_workflow', { ...DEFINITION, name: 'x' }],
      ['update_workflow', { ...DEFINITION, name: 'x' }],
      [
        'decide_workflow_step',
        { workflow_id: 'wf_daily', run_id: 'wfr_0002', task_name: 'publish', approved: true },
      ],
      ['get_workflow_revisions', { workflow_id: 'wf_daily' }],
      ['get_workflow_revisions', { workflow_id: 'wf_daily', revision: 3 }],
    ] as const) {
      const { payload } = await restricted.call(name, args);
      expect(payload.kind, name).toBe('out_of_scope');
    }
    expect(fakeWorkflows.received()).toHaveLength(0);
    await restricted.close();
  });
});

describe('couverture', () => {
  it('chaque outil de l’ADR 0102 a été appelé par ce fichier', () => {
    expect(WORKFLOW_TOOL_NAMES.filter((name) => !exercised.has(name))).toEqual([]);
  });
});
