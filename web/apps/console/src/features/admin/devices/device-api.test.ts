// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { deviceMode, devicePresence } from './device-api';

describe('mode and presence of a device', () => {
  it('the mode comes from the API `mode` field, which no longer publishes `target` (E6 proof, 2026-10-23)', () => {
    expect(deviceMode({ id: 'a', name: 'a', mode: 'agent', online: false })).toBe('agent');
    expect(deviceMode({ id: 'b', name: 'b', mode: 'kubeconfig' })).toBe('kubeconfig');
  });

  it('an older response, with `target.mode` only, is still read; failing that: kubeconfig', () => {
    expect(deviceMode({ id: 'c', name: 'c', target: { mode: 'agent' } })).toBe('agent');
    expect(deviceMode({ id: 'd', name: 'd' })).toBe('kubeconfig');
  });

  it('presence: online, offline, or not tracked (kubeconfig mode)', () => {
    expect(devicePresence({ id: 'e', name: 'e', online: true })).toBe('online');
    expect(devicePresence({ id: 'f', name: 'f', online: false })).toBe('offline');
    expect(devicePresence({ id: 'g', name: 'g' })).toBe('untracked');
  });
});
