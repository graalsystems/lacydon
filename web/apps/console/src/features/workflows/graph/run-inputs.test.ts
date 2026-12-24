// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import type { ContractWorkflowInput, ContractWorkflowRunStep } from '@/api/contract';
import { groupRunSteps, parseTaskName, waitingApprovals } from './run-steps';
import { inputFields, inputInitialValues, inputKey, inputsSchema, toRunParameters } from './workflow-inputs';

const t = ((key: string) => key) as unknown as TFunction;

describe('elements of a fan-out and status per step', () => {
  const attempt = (
    task_name: string,
    attempt: number,
    status: string,
    extra: Partial<ContractWorkflowRunStep> = {},
  ) => ({
    task_name,
    attempt,
    status,
    ...extra,
  });

  it('groups the <step>[i] lines under their step, retries included', () => {
    expect(parseTaskName('extract[12]')).toEqual({ step: 'extract', index: 12 });
    expect(parseTaskName('a[b]')).toEqual({ step: 'a[b]' });
    const views = groupRunSteps(
      [
        attempt('extract[1]', 2, 'succeeded'),
        attempt('extract[0]', 1, 'succeeded'),
        attempt('extract[1]', 1, 'failed'),
        attempt('list', 1, 'succeeded', { outputs: { n: 2 } }),
      ],
      [
        { name: 'list', type: 'http' },
        { name: 'extract', type: 'job' },
        { name: 'publish', type: 'job' },
      ],
    );
    const extract = views.get('extract')!;
    expect(extract.items.map((item) => [item.index, item.status, item.attempts.length])).toEqual([
      [0, 'succeeded', 1],
      [1, 'succeeded', 2],
    ]);
    // No row of its own for the step yet: its status comes from its elements.
    expect(extract.status).toBe('succeeded');
    expect(views.get('list')!.latest?.outputs).toEqual({ n: 2 });
    expect(views.get('publish')!.status).toBe('queued');
  });

  it('a failed element fails the fan-out; the step line is authoritative when it exists', () => {
    const failing = groupRunSteps(
      [attempt('x[0]', 1, 'failed'), attempt('x[1]', 1, 'running')],
      [{ name: 'x' }],
    );
    expect(failing.get('x')!.status).toBe('failed');
    const own = groupRunSteps([attempt('x[0]', 1, 'failed'), attempt('x', 1, 'running')], [{ name: 'x' }]);
    expect(own.get('x')!.status).toBe('running');
  });

  it('a pending approval awaits a decision', () => {
    const views = groupRunSteps(
      [attempt('ok', 1, 'running', { progress: 'waiting for approval' }), attempt('job', 1, 'running')],
      [
        { name: 'ok', type: 'approval' },
        { name: 'job', type: 'job' },
      ],
    );
    expect(waitingApprovals(views).map((view) => view.name)).toEqual(['ok']);
  });
});

describe('launch form generated from the inputs', () => {
  const inputs: ContractWorkflowInput[] = [
    { name: 'mois', type: 'date', required: true },
    { name: 'mode', enum: ['complete', 'incremental'], default: 'incremental' },
    { name: 'threshold', type: 'number', default: '1000' },
    { name: 'publish', type: 'boolean', default: 'true' },
    { name: 'regions', type: 'json' },
  ];

  it('one field per type: date as text, enum as a list, boolean as a switch, JSON as a text area', () => {
    expect(inputFields(t, inputs).map((field) => [field.name, field.kind, field.required ?? false])).toEqual([
      [inputKey('mois'), 'text', true],
      [inputKey('mode'), 'select', false],
      [inputKey('threshold'), 'text', false],
      [inputKey('publish'), 'switch', false],
      [inputKey('regions'), 'textarea', false],
    ]);
    expect(inputInitialValues(inputs)).toEqual({
      [inputKey('mois')]: '',
      [inputKey('mode')]: 'incremental',
      [inputKey('threshold')]: '1000',
      [inputKey('publish')]: true,
      [inputKey('regions')]: '',
    });
  });

  it('refuses an empty required field and a value of the wrong type; returns the name=value parameters', () => {
    const schema = inputsSchema(t, inputs);
    const invalid = schema.safeParse({
      ...inputInitialValues(inputs),
      [inputKey('threshold')]: 'dix',
      [inputKey('regions')]: '[',
    });
    expect(
      invalid.success ? [] : invalid.error.issues.map((issue) => [issue.path[0], issue.message]),
    ).toEqual([
      [inputKey('mois'), 'required'],
      [inputKey('threshold'), 'workflowEditor.launch.invalid.number'],
      [inputKey('regions'), 'workflowEditor.launch.invalid.json'],
    ]);
    const values = {
      ...inputInitialValues(inputs),
      [inputKey('mois')]: '2026-10-01',
      [inputKey('publish')]: false,
    };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toRunParameters(inputs, values)).toEqual([
      'mois=2026-10-01',
      'mode=incremental',
      'threshold=1000',
      'publish=false',
    ]);
  });
});
