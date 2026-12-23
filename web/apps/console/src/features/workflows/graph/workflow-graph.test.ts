// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import type { ContractTask, ContractWorkflow } from '@/api/contract';
import { workflowEditorFr } from '@/i18n/locales/workflow-editor.fr';
import { STEP_DEFAULTS, STEP_FIELDS, STEP_TYPES } from './step-types';
import {
  addStep,
  autoLayout,
  computeLevels,
  connectSteps,
  definitionJson,
  disconnectSteps,
  parseDefinition,
  PROBLEM_CODES,
  readValue,
  removeStep,
  renameStep,
  scanTemplate,
  stepEdges,
  stepsFromWorkflow,
  toDefinition,
  validateDefinition,
  writeValue,
  type EditorStep,
} from './workflow-graph';

const task = (name: string, depends: string[] = [], extra: Partial<ContractTask> = {}): ContractTask => ({
  name,
  type: 'job',
  ref: 'job_8f2c',
  ...(depends.length > 0 ? { depends } : {}),
  ...extra,
});
const workflow = (tasks: ContractTask[], extra: Partial<ContractWorkflow> = {}): ContractWorkflow => ({
  name: 'conso',
  tasks,
  ...extra,
});
const codes = (definition: ContractWorkflow) => validateDefinition(definition).map((problem) => problem.code);

describe('graph ↔ definition', () => {
  it('fan-out and fan-in: levels, links, layout by column', () => {
    const tasks = [task('a'), task('b', ['a']), task('c', ['a']), task('d', ['b', 'c'])];
    expect(computeLevels(tasks)).toEqual([['a'], ['b', 'c'], ['d']]);
    const steps = stepsFromWorkflow(workflow(tasks));
    expect(stepEdges(steps).map((edge) => `${edge.source}->${edge.target}`)).toEqual([
      'step-1->step-2',
      'step-1->step-3',
      'step-2->step-4',
      'step-3->step-4',
    ]);
    // No position received: automatic layout, one column per level.
    const x = steps.map((step) => step.task.position?.x);
    expect(x[1]).toBe(x[2]);
    expect(x[0]!).toBeLessThan(x[1]!);
    expect(x[3]!).toBeGreaterThan(x[1]!);
  });

  it('keeps the received positions, and any unknown field or type', () => {
    const odd = { name: 'jalon', type: 'start', position: { x: 7, y: 9 }, future_field: { a: 1 } };
    const steps = stepsFromWorkflow(workflow([odd]));
    const definition = toDefinition({ name: 'conso', labels: { team: 'data' }, extra: true }, steps);
    expect(definition).toEqual({
      name: 'conso',
      labels: { team: 'data' },
      extra: true,
      tasks: [odd],
    });
  });

  it('rounds positions and reads back its own JSON', () => {
    const steps: EditorStep[] = [{ id: 's', task: { ...task('a'), position: { x: 10.4, y: 20.6 } } }];
    const definition = toDefinition({ name: 'x' }, steps);
    expect(definition.tasks?.[0]?.position).toEqual({ x: 10, y: 21 });
    expect(parseDefinition(definitionJson(definition))).toEqual({ ok: true, workflow: definition });
    expect(parseDefinition('{')).toMatchObject({ ok: false, reason: 'syntax' });
    expect(parseDefinition('{"tasks": [1]}')).toEqual({ ok: false, reason: 'shape' });
  });

  it('link, refuse a cycle, unlink, rename, remove', () => {
    let steps = stepsFromWorkflow(workflow([task('a'), task('b'), task('c')]));
    steps = connectSteps(steps, 'step-1', 'step-2');
    steps = connectSteps(steps, 'step-2', 'step-3');
    // c → a would close a cycle, a → a is a loop: nothing changes.
    expect(connectSteps(steps, 'step-3', 'step-1')).toBe(steps);
    expect(connectSteps(steps, 'step-1', 'step-1')).toBe(steps);
    steps = renameStep(steps, 'step-2', 'milieu');
    expect(steps[2]!.task.depends).toEqual(['milieu']);
    expect(disconnectSteps(steps, 'step-2', 'step-3')[2]!.task.depends).toBeUndefined();
    const removed = removeStep(steps, 'step-1');
    expect(removed.map((step) => step.task.name)).toEqual(['milieu', 'c']);
    expect(removed[0]!.task.depends).toBeUndefined();
  });

  it('a new step has a free name and the default shape of its type', () => {
    const first = addStep([], 'http', { x: 0, y: 0 });
    const second = addStep(first.steps, 'http', { x: 1, y: 1 });
    expect(second.steps.map((step) => step.task.name)).toEqual(['http-1', 'http-2']);
    expect(second.steps[1]!.task).toMatchObject({ type: 'http', method: 'GET', position: { x: 1, y: 1 } });
    expect(new Set(second.steps.map((step) => step.id)).size).toBe(2);
  });

  it('layout: a step in a cycle is placed anyway', () => {
    const steps = autoLayout(stepsFromWorkflow(workflow([task('a', ['b']), task('b', ['a']), task('c')])));
    expect(steps.every((step) => Number.isFinite(step.task.position?.x))).toBe(true);
  });
});

describe('field encoding', () => {
  it('an empty value removes the key; lists, integers and key=value pairs', () => {
    const base: ContractTask = { name: 'a', type: 'http', path: '/x' };
    expect(writeValue(base, 'path', '', 'text')).toEqual({ name: 'a', type: 'http' });
    expect(writeValue(base, 'headers', ['X-Trace=1', '', 'Accept=a=b'], 'mapList').headers).toEqual({
      'X-Trace': '1',
      Accept: 'a=b',
    });
    expect(writeValue(base, 'expected_status', ['200', ' 204 ', ''], 'intList').expected_status).toEqual([
      200, 204,
    ]);
    expect(writeValue(base, 'script', ['echo 1', 'echo 2'], 'lines').script).toBe('echo 1\necho 2');
    expect(writeValue(base, 'retries', undefined, 'int')).toEqual(base);
    expect(readValue({ a: 'b' }, 'mapList')).toEqual(['a=b']);
    expect(readValue([200], 'intList')).toEqual(['200']);
  });
});

describe('templates', () => {
  it('reads the quoted steps, item, and an unclosed template', () => {
    expect(scanTemplate('{{ steps.a.outputs.x }}-{{ steps["b c"].status | json }} {{ item }}')).toEqual({
      steps: ['a', 'b c'],
      usesItem: true,
      unclosed: false,
    });
    expect(scanTemplate('x {{ params.y').unclosed).toBe(true);
  });
});

describe('validation locale', () => {
  it('a sound definition raises nothing', () => {
    expect(
      codes(
        workflow([
          task('a'),
          task('b', ['a'], {
            for_each: '{{ steps.a.outputs.files }}',
            parameters: ['f={{ item }}'],
            max_parallel: 2,
          }),
          { name: 'c', type: 'approval', depends: ['b'], message: '{{ steps.b.outputs.items | json }}' },
        ]),
      ),
    ).toEqual([]);
  });

  it('graph: names, dependencies, cycles', () => {
    expect(codes(workflow([]))).toEqual(['noSteps']);
    expect(codes(workflow([task('a'), task('a')]))).toEqual(['nameDuplicate', 'nameDuplicate']);
    expect(codes(workflow([task('bad name')]))).toEqual(['nameInvalid']);
    expect(codes(workflow([task('a', ['zz'])]))).toEqual(['dependencyUnknown']);
    expect(codes(workflow([task('a', ['b']), task('b', ['a'])]))).toEqual(['cycle', 'cycle']);
    expect(codes(workflow([task('a')], { name: '' }))).toEqual(['workflowNameRequired']);
  });

  it('fields of each type: mandatory, exclusive, bounds, headers', () => {
    expect(codes(workflow([{ name: 'a', type: 'job' }]))).toEqual(['fieldRequired']);
    expect(codes(workflow([{ name: 'a', type: 'time' }]))).toEqual(['exactlyOne']);
    expect(codes(workflow([{ name: 'a', type: 'time', until: 'demain' }]))).toEqual(['invalidInstant']);
    expect(codes(workflow([{ name: 'a', type: 'http', url: 'https://x', connection_id: 'c' }]))).toEqual([
      'exactlyOne',
    ]);
    expect(
      codes(
        workflow([
          {
            name: 'a',
            type: 'http',
            url: 'https://x',
            headers: { Authorization: 'x' },
            expected_status: [99],
          },
        ]),
      ),
    ).toEqual(['forbiddenHeader', 'invalidStatus']);
    expect(codes(workflow([task('a', [], { retries: 11, lock: 'pas un verrou' })]))).toEqual([
      'range',
      'invalidLock',
    ]);
    expect(codes(workflow([{ name: 'a', type: 'agent', prompt: 'p', provider: 'a2a' }]))).toEqual([
      'fieldRequired',
    ]);
    expect(
      codes(workflow([{ name: 'a', type: 'catalog', connection_id: 'c', action: 'run_ingestion' }])),
    ).toEqual(['fieldRequired']);
    expect(codes(workflow([{ name: 'a', type: 'approval', for_each: '[1]' }]))).toEqual([
      'forEachNotAllowed',
    ]);
    expect(codes(workflow([task('a', [], { infrastructure_id: 'i', device_id: 'd' })]))).toEqual([
      'atMostOne',
    ]);
  });

  it('a template only quotes an upstream step, and item only under for_each', () => {
    const problems = validateDefinition(
      workflow([
        task('a'),
        task('b', [], { parameters: ['x={{ steps.a.outputs.n }}', 'y={{ item }}'] }),
        { name: 'c', type: 'condition', expression: 'steps.b.status == "succeeded"', depends: ['a'] },
      ]),
    );
    expect(problems.map((problem) => [problem.step, problem.code, problem.params?.['step']])).toEqual([
      ['b', 'templateNotUpstream', 'a'],
      ['b', 'templateItemOutsideForEach', undefined],
      ['c', 'templateNotUpstream', 'b'],
    ]);
  });

  it('declared parameters: name, duplicate, default of wrong type or outside allowed values', () => {
    const problems = validateDefinition(
      workflow([task('a')], {
        inputs: [
          { name: '1x' },
          { name: 'n', type: 'number', default: 'dix' },
          { name: 'n' },
          { name: 'mode', enum: ['a', 'b'], default: 'c' },
        ],
      }),
    );
    expect(problems.map((problem) => [problem.code, problem.field])).toEqual([
      ['inputNameInvalid', 'inputs.0.name'],
      ['inputDefaultType', 'inputs.1.default'],
      ['inputDuplicate', 'inputs.2.name'],
      ['inputDefaultNotAllowed', 'inputs.3.default'],
    ]);
  });

  it('schedule and SLA: valid cron with infrastructure, thresholds within the server bounds', () => {
    const cron = (extra: Record<string, unknown>) =>
      workflow([task('a')], { schedule: { type: 'cron', ...extra } });
    expect(codes(cron({ cron_expression: '0 6 * * *', infrastructure_id: 'inf' }))).toEqual([]);
    expect(
      validateDefinition(cron({ cron_expression: '0 25 * * *' })).map((problem) => [
        problem.code,
        problem.field,
      ]),
    ).toEqual([
      ['cronInvalid', 'schedule.cron_expression'],
      ['cronNeedsInfrastructure', 'schedule.infrastructure_id'],
    ]);
    expect(codes(cron({ infrastructure_id: 'inf', catch_up: 'never' }))).toEqual([
      'fieldRequired',
      'invalidEnum',
    ]);
    expect(codes(workflow([task('a')], { sla: { max_age_seconds: 3600, slow_factor: 2 } }))).toEqual([]);
    expect(
      validateDefinition(
        workflow([task('a')], { sla: { max_age_seconds: 0, slow_factor: 101, timeout_fraction: 0 } }),
      ).map((problem) => [problem.code, problem.field]),
    ).toEqual([
      ['range', 'sla.max_age_seconds'],
      ['range', 'sla.slow_factor'],
      ['slaFraction', 'sla.timeout_fraction'],
    ]);
  });

  it('each problem code and each step type has its text', () => {
    for (const code of PROBLEM_CODES) expect(workflowEditorFr.problems[code]).toBeTruthy();
    for (const type of STEP_TYPES) {
      expect(workflowEditorFr.types[type]).toBeTruthy();
      expect(STEP_DEFAULTS[type]).toBeDefined();
      for (const field of STEP_FIELDS[type]) expect(workflowEditorFr.fields[field.key]).toBeTruthy();
    }
  });
});
