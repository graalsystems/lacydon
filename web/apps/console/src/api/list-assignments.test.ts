// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import { listAssignments } from '@/api/contract';
import { stubFetch } from '@/test/render';

/**
 * Backend debt 13 (2026-10-02): a permission refusal comes out as 403 (it came out as 400
 * UNAUTHORIZED). Without the permission on the GLOBAL assignment list, the screen falls back to
 * per-resource reading, as when the refusal was a 400; an expired session (401) is restarted.
 */
describe('listAssignments: per-resource fallback', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('403 on the global list: fallback per project', async () => {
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

  it('401: rethrown, no fallback', async () => {
    stubFetch([{ match: /\/assignments$/, status: 401, body: {} }]);
    await expect(listAssignments()).rejects.toMatchObject({ status: 401 });
  });
});
