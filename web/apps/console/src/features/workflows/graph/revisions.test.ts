// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import type { ContractWorkflow } from '@/api/contract';
import { latestRevision, restorePatch, restoredWorkflow } from './revisions';

const current: ContractWorkflow = {
  id: 'wf_1',
  project_id: 'prj',
  created: '2026-11-01T00:00:00Z',
  updated: '2026-11-04T00:00:00Z',
  name: 'conso',
  sla: { max_age_seconds: 3600 },
  tasks: [
    { name: 'a', type: 'job', ref: 'job_1' },
    { name: 'b', type: 'job', ref: 'job_2', depends: ['a'] },
  ],
};
const revision: ContractWorkflow = {
  id: 'wf_1',
  project_id: 'prj',
  created: '2026-11-01T00:00:00Z',
  updated: '2026-11-02T00:00:00Z',
  name: 'conso',
  tasks: [{ name: 'a', type: 'job', ref: 'job_1' }],
};

describe('restaurer une révision', () => {
  it('reprend la définition de la révision et garde ce que pose le serveur', () => {
    const restored = restoredWorkflow(current, revision);
    expect(restored).toEqual({
      id: 'wf_1',
      project_id: 'prj',
      created: '2026-11-01T00:00:00Z',
      updated: '2026-11-04T00:00:00Z',
      name: 'conso',
      tasks: [{ name: 'a', type: 'job', ref: 'job_1' }],
    });
  });

  it('un JSON Patch contre le workflow courant : ce qui manque à la révision est retiré', () => {
    expect(restorePatch(current, revision)).toEqual([
      { op: 'remove', path: '/sla' },
      { op: 'replace', path: '/tasks', value: [{ name: 'a', type: 'job', ref: 'job_1' }] },
    ]);
    expect(restorePatch(current, { ...current, updated: '2026-01-01T00:00:00Z' })).toEqual([]);
  });

  it('la plus récente, quel que soit l’ordre reçu', () => {
    expect(latestRevision([{ revision: 2 }, { revision: 5 }, { revision: 1 }])).toBe(5);
    expect(latestRevision([])).toBeUndefined();
  });
});
