// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import type { FormValues } from '@/components/patterns';
import i18n from '@/i18n';
import { contract, validate, type Schema } from '@/test/openapi';
import {
  addTask,
  NO_DEPENDENCY,
  removeTask,
  subWorkflowOptions,
  taskFields,
  taskKey,
  taskKindLabel,
  taskRows,
  tasksSchema,
  toTasks,
  toWorkflowPayload,
} from './workflow-tasks';
import { stepTypeLabel } from './graph/step-types';

const t = ((key: string) => key) as never;
const schema = tasksSchema(t);

/** The act 4 workflow: the job, then a check that depends on it. */
function act4(): FormValues {
  const first = addTask({});
  const values = { name: 'conso-checked', scheduleType: 'cron', cronExpression: '0 6 * * *', ...first };
  return {
    ...values,
    ...addTask(values),
    [taskKey(1, 'Name')]: 'ingestion',
    [taskKey(1, 'Ref')]: 'job_8f2c',
    [taskKey(2, 'Name')]: 'verification',
    [taskKey(2, 'Kind')]: 'script',
    [taskKey(2, 'Script')]: ['test -n "$(ls /workspace)"', 'echo ok'],
  };
}

const issuesOf = (values: FormValues) =>
  (schema.safeParse(values).error?.issues ?? []).map((issue) => `${String(issue.path[0])}:${issue.message}`);

describe('“Tâches” step of the workflow', () => {
  it('a new line starts a job and depends on the previous one', () => {
    const one = addTask({});
    expect(taskRows(one)).toEqual([1]);
    expect(one[taskKey(1, 'After')]).toBe(NO_DEPENDENCY);
    const two = { ...one, ...addTask(one) };
    expect(taskRows(two)).toEqual([1, 2]);
    expect(two[taskKey(2, 'Kind')]).toBe('job');
    expect(two[taskKey(2, 'After')]).toBe('1');
  });

  it('produces the contract `Task`s: JobTask with ref, ScriptTask with script, depends by name', () => {
    expect(toTasks(act4())).toEqual([
      { type: 'job', name: 'ingestion', ref: 'job_8f2c' },
      {
        type: 'script',
        name: 'verification',
        script: 'test -n "$(ls /workspace)"\necho ok',
        depends: ['ingestion'],
      },
    ]);
    expect(issuesOf(act4())).toEqual([]);
  });

  it('the produced workflow conforms to the `Workflow` schema of the contract', () => {
    const workflow = contract.components?.schemas?.['Workflow'] as Schema;
    expect(validate(toWorkflowPayload(act4()), workflow).join('\n')).toBe('');
  });

  it('refuses a workflow without a step', () => {
    expect(issuesOf({ taskRows: [] })).toEqual(['taskRows:workflows.tasks.atLeastOne']);
  });

  it('refuses a step without a name, an invalid or duplicate name, an absent job, an empty script', () => {
    const values = act4();
    expect(issuesOf({ ...values, [taskKey(1, 'Name')]: '' })).toContain('task1Name:required');
    expect(issuesOf({ ...values, [taskKey(1, 'Name')]: 'Mon Étape' })).toContain('task1Name:invalidName');
    expect(issuesOf({ ...values, [taskKey(2, 'Name')]: 'ingestion' })).toContain(
      'task2Name:workflows.tasks.duplicateName',
    );
    expect(issuesOf({ ...values, [taskKey(1, 'Ref')]: '' })).toContain('task1Ref:required');
    expect(issuesOf({ ...values, [taskKey(2, 'Script')]: ['', ' '] })).toContain('task2Script:required');
  });

  it('a dependency can only designate an earlier step (no cycle)', () => {
    const values = act4();
    expect(issuesOf({ ...values, [taskKey(1, 'After')]: '2' })).toContain('task1After:invalid');
    expect(issuesOf({ ...values, [taskKey(2, 'After')]: '2' })).toContain('task2After:invalid');
  });

  it('removing a step frees those that depended on it, without renumbering', () => {
    const values = act4();
    const patch = removeTask(values, 1);
    expect(patch).toEqual({ taskRows: [2], [taskKey(2, 'After')]: NO_DEPENDENCY });
    const after = { ...values, ...patch };
    expect(toTasks(after)).toEqual([
      { type: 'script', name: 'verification', script: 'test -n "$(ls /workspace)"\necho ok' },
    ]);
    // The next row takes number 3, not 2: the existing dependencies stay correct.
    expect(taskRows({ ...after, ...addTask(after) })).toEqual([2, 3]);
  });

  it('only offers earlier steps as dependencies, and the job only for a job', () => {
    const values = act4();
    const second = taskFields(t, values, 2, [{ value: 'job_8f2c', label: 'eco2mix-ingest' }]);
    const after = second.find((field) => field.name === taskKey(2, 'After'));
    expect(after?.options?.map((option) => option.value)).toEqual([NO_DEPENDENCY, '1']);
    const ref = second.find((field) => field.name === taskKey(2, 'Ref'));
    expect(ref?.visibleWhen?.(values)).toBe(false);
    const script = second.find((field) => field.name === taskKey(2, 'Script'));
    expect(script?.visibleWhen?.(values)).toBe(true);
  });

  /** One step of each kind (2026-10-19), each after the previous one. */
  function everyType(): FormValues {
    let values: FormValues = { name: 'all-types', scheduleType: 'once' };
    for (let i = 0; i < 6; i++) values = { ...values, ...addTask(values) };
    return {
      ...values,
      [taskKey(1, 'Name')]: 'ingestion',
      [taskKey(1, 'Ref')]: 'job_8f2c',
      [taskKey(2, 'Name')]: 'verification',
      [taskKey(2, 'Kind')]: 'script',
      [taskKey(2, 'Script')]: ['echo ok'],
      [taskKey(3, 'Name')]: 'si-volume',
      [taskKey(3, 'Kind')]: 'condition',
      [taskKey(3, 'Expression')]: 'steps.ingestion.results.rows > 0',
      [taskKey(4, 'Name')]: 'pause',
      [taskKey(4, 'Kind')]: 'time',
      [taskKey(4, 'Duration')]: 300,
      [taskKey(5, 'Name')]: 'consolidation',
      [taskKey(5, 'Kind')]: 'workflow',
      [taskKey(5, 'Workflow')]: 'wf_conso_weekly',
      [taskKey(5, 'Retries')]: 2,
      [taskKey(5, 'RetryDelay')]: 30,
      [taskKey(6, 'Name')]: 'stop',
      [taskKey(6, 'Kind')]: 'error',
      [taskKey(6, 'Message')]: 'volume nul',
    };
  }

  it('creates a step of each kind: job, script, condition, wait, sub-workflow, error', () => {
    const values = everyType();
    expect(issuesOf(values)).toEqual([]);
    expect(toTasks(values)).toEqual([
      { type: 'job', name: 'ingestion', ref: 'job_8f2c' },
      { type: 'script', name: 'verification', script: 'echo ok', depends: ['ingestion'] },
      {
        type: 'condition',
        name: 'si-volume',
        expression: 'steps.ingestion.results.rows > 0',
        depends: ['verification'],
      },
      { type: 'time', name: 'pause', duration_seconds: 300, depends: ['si-volume'] },
      {
        type: 'workflow',
        name: 'consolidation',
        ref: 'wf_conso_weekly',
        depends: ['pause'],
        retries: 2,
        retry_delay_seconds: 30,
      },
      { type: 'error', name: 'stop', message: 'volume nul', depends: ['consolidation'] },
    ]);
    const workflow = contract.components?.schemas?.['Workflow'] as Schema;
    expect(validate(toWorkflowPayload(values), workflow).join('\n')).toBe('');
  });

  it('wait: duration OR date, exclusive; the date is an ISO 8601 instant with time zone', () => {
    const values = everyType();
    const untilValues = {
      ...values,
      [taskKey(4, 'WaitMode')]: 'until',
      [taskKey(4, 'Until')]: '2026-10-20T06:00:00Z',
    };
    expect(toTasks(untilValues)[3]).toEqual({
      type: 'time',
      name: 'pause',
      until: '2026-10-20T06:00:00Z',
      depends: ['si-volume'],
    });
    expect(issuesOf({ ...untilValues, [taskKey(4, 'Until')]: '20/10/2026' })).toContain(
      'task4Until:workflows.tasks.invalidUntil',
    );
    expect(issuesOf({ ...untilValues, [taskKey(4, 'Until')]: '2026-10-20T06:00:00' })).toContain(
      'task4Until:workflows.tasks.invalidUntil',
    );
    expect(issuesOf({ ...values, [taskKey(4, 'Duration')]: -1 })).toContain(
      'task4Duration:workflows.tasks.invalidDuration',
    );
    expect(issuesOf({ ...values, [taskKey(4, 'Duration')]: 604_801 })).toContain(
      'task4Duration:workflows.tasks.invalidDuration',
    );
    const fields = taskFields(t, untilValues, 4, []);
    expect(fields.find((f) => f.name === taskKey(4, 'Until'))?.visibleWhen?.(untilValues)).toBe(true);
    expect(fields.find((f) => f.name === taskKey(4, 'Duration'))?.visibleWhen?.(untilValues)).toBe(false);
  });

  it('refuses an empty condition, an unchosen sub-workflow; no retry for a condition or an error', () => {
    const values = everyType();
    expect(issuesOf({ ...values, [taskKey(3, 'Expression')]: ' ' })).toContain('task3Expression:required');
    expect(issuesOf({ ...values, [taskKey(5, 'Workflow')]: '' })).toContain('task5Workflow:required');
    const conditionWithRetries = { ...values, [taskKey(3, 'Retries')]: 3 };
    expect(toTasks(conditionWithRetries)[2]).not.toHaveProperty('retries');
    const retries = taskFields(t, values, 6, []).find((f) => f.name === taskKey(6, 'Retries'));
    expect(retries?.visibleWhen?.(values)).toBe(false);
  });

  it('the condition quotes the upstream steps in its help', () => {
    const values = everyType();
    const expression = taskFields(t, values, 3, []).find((f) => f.name === taskKey(3, 'Expression'));
    expect(expression?.visibleWhen?.(values)).toBe(true);
    expect(expression?.placeholder).toBe('steps.verification.results.rows > 0');
  });

  it('a sub-workflow is chosen among the project workflows, never the edited workflow', () => {
    const options = subWorkflowOptions(
      [{ id: 'wf_a', name: 'a' }, { id: 'wf_b', name: 'b' }, { name: 'no-id' }],
      'wf_a',
    );
    expect(options).toEqual([{ value: 'wf_b', label: 'b' }]);
  });
});

describe('label of a step type', () => {
  const t = i18n.getFixedT('fr');

  it('names the start / end milestones of old workflows, and leaves an unknown type as is', () => {
    expect(taskKindLabel(t, 'start')).toBe('Début');
    expect(taskKindLabel(t, 'end')).toBe('Fin');
    expect(taskKindLabel(t, 'job')).toBe('Job');
    expect(taskKindLabel(t, 'cobol')).toBe('cobol');
    expect(stepTypeLabel(t, 'cobol')).toBe('Type « cobol »');
  });
});
