// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { lastWindow, usageUrl } from './usage-api';

describe('CPU and memory usage (ADR 0053)', () => {
  it('builds the URL of each scope', () => {
    expect(usageUrl({ kind: 'workspace', workspaceId: 'w 1' })).toBe('/workspaces/w%201/metrics');
    expect(usageUrl({ kind: 'endpoint', projectId: 'p', endpointId: 'e' })).toBe(
      '/projects/p/endpoints/e/metrics',
    );
    expect(usageUrl({ kind: 'project', projectId: 'p' })).toBe('/projects/p/metrics');
  });

  it('the default window covers the last hour, bounded to the minute', () => {
    const window = lastWindow(new Date('2026-10-10T10:00:20Z'));
    expect(window).toEqual({ from: '2026-10-10T09:01:00.000Z', to: '2026-10-10T10:01:00.000Z' });
  });
});
