// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { toStreamEditPayload } from './streams/stream-forms';
import { toWorkspaceEditPayload } from './workspaces/workspace-forms';

/**
 * db2dd8fe: a PATCH that changes the TYPE of a job, a workspace, a warehouse or a stream is
 * refused with 400 (`*_INVALID`) — before, it passed silently. So the edit forms
 * must NEVER emit an operation on `/type`, even if the form values carry one.
 */
const onType = (operations: { path: string }[]) =>
  operations.filter((op) => op.path === '/type' || op.path.startsWith('/type/'));

describe('edit forms: never /type', () => {
  it('workspace: name/description only', () => {
    const original = { id: 'w1', name: 'a', description: '', type: 'jupyter', version: '1' };
    const payload = toWorkspaceEditPayload(original, { name: 'b', description: 'd', type: 'vscode' });
    expect(onType(toJsonPatch(original, payload))).toEqual([]);
    expect(toJsonPatch(original, payload).length).toBeGreaterThan(0);
  });

  it('stream : name/description seulement', () => {
    const original = { id: 's1', name: 'a', description: '', scope: 'project', type: 'managed' };
    const payload = toStreamEditPayload(original, {
      name: 'b',
      description: 'd',
      scope: 'project',
      type: 'external',
    });
    expect(onType(toJsonPatch(original, payload))).toEqual([]);
  });

  it('job: the payload starts from the original, the type does not move', () => {
    const original = { id: 'j1', name: 'a', type: 'python', options: { type: 'python' } };
    const payload = { ...original, name: 'b' };
    expect(onType(toJsonPatch(original, payload))).toEqual([]);
  });
});
