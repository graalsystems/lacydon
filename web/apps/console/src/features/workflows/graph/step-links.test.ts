// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { latestAttempts, stepLink, stepTarget } from './step-links';

const T = 'graal-admin';
const P = 'prj_conso';

describe('stepLink — où mène une étape (règle 21, 2026-11-05)', () => {
  it('une étape job mène à son job, une étape workflow à son sous-workflow', () => {
    expect(stepLink(T, P, { name: 'ingest', type: 'job', ref: 'job_1a7e' })).toEqual({
      href: '/graal-admin/projects/prj_conso/jobs/job_1a7e',
      via: 'definition',
      kind: 'job',
    });
    expect(stepLink(T, P, { name: 'sous', type: 'workflow', ref: 'wf_b' })?.href).toBe(
      '/graal-admin/projects/prj_conso/workflows/wf_b',
    );
  });

  it('dans un run, au run lancé par la dernière tentative quand il existe', () => {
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
    // Sous-workflow : `job_id` est le workflow enfant, `job_run_id` son run.
    expect(
      stepLink(
        T,
        P,
        { name: 'sous', type: 'workflow', ref: 'wf_b' },
        { task_name: 'sous', job_id: 'wf_b', job_run_id: 'wfr_9' },
      )?.href,
    ).toBe('/graal-admin/projects/prj_conso/workflows/wf_b/runs/wfr_9');
    // Une tentative sans run (étape pas démarrée, éventail) : retour à la définition.
    expect(
      stepLink(T, P, { name: 'ingest', type: 'job', ref: 'job_1a7e' }, { task_name: 'ingest' })?.via,
    ).toBe('definition');
  });

  it('les étapes qui ne lancent rien, ou sans ref, n’ont pas de lien', () => {
    expect(stepLink(T, P, { name: 'si', type: 'condition', expression: 'true' })).toBeUndefined();
    expect(stepLink(T, P, { name: 'appel', type: 'http', url: 'https://x' })).toBeUndefined();
    expect(stepLink(T, P, { name: 'vide', type: 'job', ref: ' ' })).toBeUndefined();
    expect(stepTarget({ name: 'vide', type: 'job' })).toBeUndefined();
  });

  it('encode les segments d’adresse', () => {
    expect(stepLink(T, 'prj a', { name: 'x', type: 'job', ref: 'j/1' })?.href).toBe(
      '/graal-admin/projects/prj%20a/jobs/j%2F1',
    );
  });

  it('latestAttempts garde la tentative la plus haute de chaque étape', () => {
    const latest = latestAttempts([
      { task_name: 'ingest', attempt: 1, job_run_id: 'r1' },
      { task_name: 'ingest', attempt: 2, job_run_id: 'r2' },
      { task_name: 'extraire[0]', attempt: 1, job_run_id: 'r3' },
    ]);
    expect(latest.get('ingest')?.job_run_id).toBe('r2');
    expect(latest.has('extraire')).toBe(false);
  });
});
