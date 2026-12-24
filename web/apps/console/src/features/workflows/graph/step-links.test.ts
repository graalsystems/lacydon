// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { latestAttempts, stepLink, stepTarget } from './step-links';

const T = 'graal-admin';
const P = 'prj_conso';

describe('stepLink — where a step leads (rule 21, 2026-11-05)', () => {
  it('a job step leads to its job, a workflow step to its sub-workflow', () => {
    expect(stepLink(T, P, { name: 'ingest', type: 'job', ref: 'job_1a7e' })).toEqual({
      href: '/graal-admin/projects/prj_conso/jobs/job_1a7e',
      via: 'definition',
      kind: 'job',
    });
    expect(stepLink(T, P, { name: 'sub', type: 'workflow', ref: 'wf_b' })?.href).toBe(
      '/graal-admin/projects/prj_conso/workflows/wf_b',
    );
  });

  it('in a run, to the run started by the latest attempt when it exists', () => {
    const job = stepLink(
      T,
      P,
      { name: 'ingest', type: 'job', ref: 'job_1a7e' },
      { task_name: 'ingest', attempt: 2, job_id: 'job_1a7e', job_run_id: 'run_2' },
    );
    expect(job).toEqual({
      href: '/graal-admin/projects/prj_conso/jobs/job_1a7e/runs/run_2',
      via: 'run',
      kind: 'job',
    });
    // Sub-workflow: `job_id` is the child workflow, `job_run_id` its run.
    expect(
      stepLink(
        T,
        P,
        { name: 'sub', type: 'workflow', ref: 'wf_b' },
        { task_name: 'sub', job_id: 'wf_b', job_run_id: 'wfr_9' },
      )?.href,
    ).toBe('/graal-admin/projects/prj_conso/workflows/wf_b/runs/wfr_9');
    // An attempt without a run (step not started, fan-out): back to the definition.
    expect(
      stepLink(T, P, { name: 'ingest', type: 'job', ref: 'job_1a7e' }, { task_name: 'ingest' })?.via,
    ).toBe('definition');
  });

  it('steps that start nothing, or without ref, have no link', () => {
    expect(stepLink(T, P, { name: 'si', type: 'condition', expression: 'true' })).toBeUndefined();
    expect(stepLink(T, P, { name: 'call', type: 'http', url: 'https://x' })).toBeUndefined();
    expect(stepLink(T, P, { name: 'empty', type: 'job', ref: ' ' })).toBeUndefined();
    expect(stepTarget({ name: 'empty', type: 'job' })).toBeUndefined();
  });

  it('encodes the address segments', () => {
    expect(stepLink(T, 'prj a', { name: 'x', type: 'job', ref: 'j/1' })?.href).toBe(
      '/graal-admin/projects/prj%20a/jobs/j%2F1',
    );
  });

  it('latestAttempts keeps the highest attempt of each step', () => {
    const latest = latestAttempts([
      { task_name: 'ingest', attempt: 1, job_run_id: 'r1' },
      { task_name: 'ingest', attempt: 2, job_run_id: 'r2' },
      { task_name: 'extract[0]', attempt: 1, job_run_id: 'r3' },
    ]);
    expect(latest.get('ingest')?.job_run_id).toBe('r2');
    expect(latest.has('extract')).toBe(false);
  });
});
