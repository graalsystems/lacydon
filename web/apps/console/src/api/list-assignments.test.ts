// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import { listAssignments } from '@/api/contract';
import { stubFetch } from '@/test/render';

/**
 * Dette 13 du backend (2026-10-02) : un refus de droit sort en 403 (il sortait en 400
 * UNAUTHORIZED). Sans le droit sur la liste GLOBALE des affectations, l'écran se replie sur la
 * lecture par ressource, comme quand le refus était un 400 ; une session échue (401) est relancée.
 */
describe('listAssignments : repli par ressource', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('403 sur la liste globale : repli par projet', async () => {
    stubFetch([
      {
        match: /\/assignments\?resource_type=project&resource_id=p1/,
        body: [{ assignment: { id: 'a1', role_id: 'r', resource_type: 'project', resource_id: 'p1' } }],
      },
      { match: /\/assignments$/, status: 403, body: { code: 'UNAUTHORIZED' } },
      { match: /\/projects/, body: [{ id: 'p1', name: 'previsions' }] },
    ]);
    const rows = await listAssignments();
    expect(rows.map((row) => row.assignment?.id)).toEqual(['a1']);
  });

  it('401 : relancé, pas de repli', async () => {
    stubFetch([{ match: /\/assignments$/, status: 401, body: {} }]);
    await expect(listAssignments()).rejects.toMatchObject({ status: 401 });
  });
});
