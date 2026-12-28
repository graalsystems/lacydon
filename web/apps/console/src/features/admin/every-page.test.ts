// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import { stubFetch } from '@/test/render';
import { listEnrollments } from './devices/device-api';
import { listWorkspaces } from './workspaces/workspace-api';

afterEach(() => vi.unstubAllGlobals());

describe('a list that its screen searches and filters in memory', () => {
  it.each([
    ['workspaces', '/workspaces', listWorkspaces],
    ['enrollments', '/enrollments', listEnrollments],
  ] as const)('holds all the %s, not the first hundred', async (_name, path, list) => {
    const rows = Array.from({ length: 130 }, (_, n) => ({ id: `r${n}`, name: `row-${n}` }));
    const page = (number: number) => ({
      match: new RegExp(`${path}\\?page=${number}&size=100$`, 'u'),
      body: {
        content: rows.slice(number * 100, (number + 1) * 100),
        number,
        size: 100,
        total: rows.length,
        pages: 2,
      },
    });
    stubFetch([page(0), page(1)]);
    const { items, total } = await list();
    expect(items.map((item) => item.id)).toEqual(rows.map((row) => row.id));
    expect(total).toBe(130);
  });
});
