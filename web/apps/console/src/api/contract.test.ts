// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { asJobType, asRunStatus, toUiJob, toUiRun } from './contract';

describe('contract → screen adapters', () => {
  it('folds an unknown type or status back to a safe value', () => {
    expect(asJobType('spark')).toBe('spark');
    // The 26 types of the registry are recognized; only a type outside the registry falls back to python.
    expect(asJobType('tensorflow')).toBe('tensorflow');
    expect(asJobType('cobol')).toBe('python');
    expect(asRunStatus('running')).toBe('running');
    expect(asRunStatus(undefined)).toBe('pending');
  });

  it('translates the statuses the API really returns (a “complete” run is finished, not pending)', () => {
    expect(asRunStatus('complete')).toBe('succeeded');
    expect(asRunStatus('completed')).toBe('succeeded');
    expect(asRunStatus('started')).toBe('running');
    expect(asRunStatus('killed')).toBe('cancelled');
    expect(asRunStatus('error')).toBe('failed');
    expect(asRunStatus('COMPLETE')).toBe('succeeded');
  });

  it('takes the status and number from the last run, not from the job', () => {
    const job = toUiJob(
      {
        id: 'job_1',
        name: 'eco2mix-ingest',
        options: { type: 'python' },
        schedule: { type: 'cron', cron_expression: '*/15 * * * *' },
        owner: 'Camille Martin',
      },
      {
        id: 'run_9',
        status: 'failed',
        created: '2026-09-24T12:00:00Z',
        metadata: { number: 3310, duration_seconds: 94, triggered_by: 'Camille Martin' },
      },
    );
    expect(job).toMatchObject({
      type: 'python',
      status: 'failed',
      lastRunNumber: 3310,
      durationSec: 94,
      schedule: '*/15 * * * *',
      owner: { kind: 'user', name: 'Camille Martin', initials: 'CM' },
    });
  });

  it('marks a run triggered by an MCP agent', () => {
    const run = toUiRun(
      {
        id: 'run_1',
        status: 'running',
        created: '2026-09-24T12:00:00Z',
        metadata: { number: 1284, triggered_by: 'Claude Code', triggered_by_kind: 'agent' },
      },
      'conso-regionale-daily',
      'conso-energie',
    );
    expect(run.triggeredBy).toEqual({
      kind: 'agent',
      name: 'Claude Code',
      client: 'mcp-client',
      onBehalfOf: '—',
    });
    expect(run.number).toBe(1284);
  });

  it('survives a job without a run: the contract makes everything optional', () => {
    const job = toUiJob({ id: 'job_2', name: 'no-run' }, undefined);
    expect(job).toMatchObject({ status: 'pending', lastRunNumber: 0, durationSec: null, schedule: null });
  });
});
