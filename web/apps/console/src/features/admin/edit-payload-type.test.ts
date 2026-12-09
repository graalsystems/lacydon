// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { toStreamEditPayload } from './streams/stream-forms';
import { toWorkspaceEditPayload } from './workspaces/workspace-forms';

/**
 * db2dd8fe : un PATCH qui change le TYPE d'un job, d'un espace, d'un entrepôt ou d'un stream est
 * refusé en 400 (`*_INVALID`) — avant, il passait en silence. Les formulaires de modification ne
 * doivent donc JAMAIS émettre d'opération sur `/type`, même si les valeurs du formulaire en portent un.
 */
const surType = (operations: { path: string }[]) =>
  operations.filter((op) => op.path === '/type' || op.path.startsWith('/type/'));

describe('formulaires de modification : jamais de /type', () => {
  it('espace : name/description seulement', () => {
    const original = { id: 'w1', name: 'a', description: '', type: 'jupyter', version: '1' };
    const payload = toWorkspaceEditPayload(original, { name: 'b', description: 'd', type: 'vscode' });
    expect(surType(toJsonPatch(original, payload))).toEqual([]);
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
    expect(surType(toJsonPatch(original, payload))).toEqual([]);
  });

  it('job : le payload repart de l’original, le type ne bouge pas', () => {
    const original = { id: 'j1', name: 'a', type: 'python', options: { type: 'python' } };
    const payload = { ...original, name: 'b' };
    expect(surType(toJsonPatch(original, payload))).toEqual([]);
  });
});
