// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { arrivedDevice, installHost, issuedSite } from './edge-site';

const SINCE = '2026-10-19T10:00:00Z';
const device = (id: string, created: string, online: boolean | undefined) => ({
  id,
  name: id,
  created,
  ...(online === undefined ? {} : { online }),
});

describe('add an edge site: pure logic', () => {
  it('the code is valid 24 h from reception; the command and code are used as is', () => {
    const received = new Date('2026-10-19T10:00:05Z');
    const site = issuedSite(
      { id: 'enr_1', created: SINCE, code: 'ABCD-EF23', install_command: 'curl … --code ABCD-EF23' },
      'Saumur',
      received,
    );
    expect(site).toMatchObject({ enrollmentId: 'enr_1', name: 'Saumur', since: SINCE, code: 'ABCD-EF23' });
    expect(site.expiresAt.toISOString()).toBe('2026-10-20T10:00:05.000Z');
  });

  it('the new site: online, created after enrollment, absent from the previous list; the oldest wins', () => {
    const devices = [
      device('old', '2026-10-01T00:00:00Z', true),
      device('offline', '2026-10-19T10:00:30Z', false),
      device('kubeconfig', '2026-10-19T10:00:40Z', undefined),
      device('second', '2026-10-19T10:02:00Z', true),
      device('first', '2026-10-19T10:01:00Z', true),
    ];
    expect(arrivedDevice(devices, SINCE, new Set(['old']))?.id).toBe('first');
    expect(arrivedDevice(devices, SINCE, new Set(['old', 'first']))?.id).toBe('second');
    expect(arrivedDevice(devices.slice(0, 3), SINCE, undefined)).toBeUndefined();
  });

  it('without an enrollment timestamp, only the previous list decides; without either, nothing', () => {
    const devices = [device('old', '2026-10-01T00:00:00Z', true), device('new', '', true)];
    expect(arrivedDevice(devices, undefined, new Set(['old']))?.id).toBe('new');
    expect(arrivedDevice(devices, undefined, undefined)).toBeUndefined();
  });

  it('the outbound host to open: the one in the command, otherwise that of the console', () => {
    expect(
      installHost(
        'curl -fsSL https://app.graal.systems/api/v1/edge/install.sh | sudo sh -s -- --code X',
        'http://localhost',
      ),
    ).toBe('app.graal.systems');
    expect(installHost(undefined, 'https://app.dev.graal.systems')).toBe('app.dev.graal.systems');
    expect(installHost('pas de lien', 'http://127.0.0.1:5197')).toBe('127.0.0.1:5197');
  });
});
