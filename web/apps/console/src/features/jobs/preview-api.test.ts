// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import act3 from '@/features/editor/fixtures/acte3.dag.json';
import { previewSchema, PREVIEW_RUN_STATUS, toPreviewInput } from './job-preview-tab';
import { dagTasks, isPreviewDone } from './preview-api';

describe('per-step preview — DAG and request', () => {
  it('the steps of a low-code job’s DAG, object or JSON string', () => {
    expect(dagTasks({ definition: act3 }).map((task) => task.id)).toEqual([
      'conso',
      'temperature',
      'filter',
      'join',
      'agregat',
      'curated',
    ]);
    expect(dagTasks({ definition: JSON.stringify({ tasks: [{ id: 'a', type: 'read' }] }) })).toEqual([
      { id: 'a', type: 'read' },
    ]);
    expect(dagTasks({ definition: 'not json' })).toEqual([]);
    expect(dagTasks(undefined)).toEqual([]);
  });

  it('known step and limit from 1 to 500, before the network', () => {
    const schema = previewSchema(['agregat']);
    expect(schema.safeParse({ task: 'agregat', limit: 100 }).success).toBe(true);
    expect(schema.safeParse({ task: 'other', limit: 100 }).success).toBe(false);
    expect(schema.safeParse({ task: 'agregat', limit: 501 }).success).toBe(false);
    expect(toPreviewInput({ task: 'agregat', limit: 20 })).toEqual({ task: 'agregat', limit: 20 });
  });

  it('follow until complete or failed; a preview is a run (StatusBadge)', () => {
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
