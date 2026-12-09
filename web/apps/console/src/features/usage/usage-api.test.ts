// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { lastWindow, usageUrl } from './usage-api';

describe('usage CPU et mémoire (ADR 0053)', () => {
  it('construit l’URL de chaque périmètre', () => {
    expect(usageUrl({ kind: 'workspace', workspaceId: 'w 1' })).toBe('/workspaces/w%201/metrics');
    expect(usageUrl({ kind: 'endpoint', projectId: 'p', endpointId: 'e' })).toBe(
      '/projects/p/endpoints/e/metrics',
    );
    expect(usageUrl({ kind: 'project', projectId: 'p' })).toBe('/projects/p/metrics');
  });

  it('la fenêtre par défaut couvre la dernière heure, bornée à la minute', () => {
    const window = lastWindow(new Date('2026-10-10T10:00:20Z'));
    expect(window).toEqual({ from: '2026-10-10T09:01:00.000Z', to: '2026-10-10T10:01:00.000Z' });
  });
});
