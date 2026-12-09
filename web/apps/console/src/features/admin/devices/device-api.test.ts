// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { deviceMode, devicePresence } from './device-api';

describe('mode et présence d’un appareil', () => {
  it('le mode vient du champ `mode` de l’API, qui ne publie plus `target` (preuve E6, 2026-10-23)', () => {
    expect(deviceMode({ id: 'a', name: 'a', mode: 'agent', online: false })).toBe('agent');
    expect(deviceMode({ id: 'b', name: 'b', mode: 'kubeconfig' })).toBe('kubeconfig');
  });

  it('une réponse plus ancienne, avec `target.mode` seulement, reste lue ; à défaut : kubeconfig', () => {
    expect(deviceMode({ id: 'c', name: 'c', target: { mode: 'agent' } })).toBe('agent');
    expect(deviceMode({ id: 'd', name: 'd' })).toBe('kubeconfig');
  });

  it('présence : en ligne, hors ligne, ou non suivie (mode kubeconfig)', () => {
    expect(devicePresence({ id: 'e', name: 'e', online: true })).toBe('online');
    expect(devicePresence({ id: 'f', name: 'f', online: false })).toBe('offline');
    expect(devicePresence({ id: 'g', name: 'g' })).toBe('untracked');
  });
});
