// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import acte3 from '@/features/editor/fixtures/acte3.dag.json';
import { previewSchema, PREVIEW_RUN_STATUS, toPreviewInput } from './job-preview-tab';
import { dagTasks, isPreviewDone } from './preview-api';

describe('aperçu par étape — DAG et requête', () => {
  it('les étapes du DAG d’un job low-code, objet ou chaîne JSON', () => {
    expect(dagTasks({ definition: acte3 }).map((task) => task.id)).toEqual([
      'conso',
      'temperature',
      'filtre',
      'jointure',
      'agregat',
      'curated',
    ]);
    expect(dagTasks({ definition: JSON.stringify({ tasks: [{ id: 'a', type: 'read' }] }) })).toEqual([
      { id: 'a', type: 'read' },
    ]);
    expect(dagTasks({ definition: 'pas du json' })).toEqual([]);
    expect(dagTasks(undefined)).toEqual([]);
  });

  it('étape connue et limite de 1 à 500, avant le réseau', () => {
    const schema = previewSchema(['agregat']);
    expect(schema.safeParse({ task: 'agregat', limit: 100 }).success).toBe(true);
    expect(schema.safeParse({ task: 'autre', limit: 100 }).success).toBe(false);
    expect(schema.safeParse({ task: 'agregat', limit: 501 }).success).toBe(false);
    expect(toPreviewInput({ task: 'agregat', limit: 20 })).toEqual({ task: 'agregat', limit: 20 });
  });

  it('suivi jusqu’à complete ou failed ; un aperçu est un run (StatusBadge)', () => {
    expect(isPreviewDone('running')).toBe(false);
    expect(isPreviewDone('complete')).toBe(true);
    expect(isPreviewDone('failed')).toBe(true);
    expect(PREVIEW_RUN_STATUS).toEqual({
      pending: 'queued',
      running: 'running',
      complete: 'succeeded',
      failed: 'failed',
    });
  });
});
