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

describe('ajouter un site edge — logique pure', () => {
  it('le code vaut 24 h depuis la réception ; la commande et le code sont repris tels quels', () => {
    const received = new Date('2026-10-19T10:00:05Z');
    const site = issuedSite(
      { id: 'enr_1', created: SINCE, code: 'ABCD-EF23', install_command: 'curl … --code ABCD-EF23' },
      'Saumur',
      received,
    );
    expect(site).toMatchObject({ enrollmentId: 'enr_1', name: 'Saumur', since: SINCE, code: 'ABCD-EF23' });
    expect(site.expiresAt.toISOString()).toBe('2026-10-20T10:00:05.000Z');
  });

  it('le nouveau site : en ligne, créé après l’enrôlement, absent de la liste d’avant ; le plus ancien gagne', () => {
    const devices = [
      device('ancien', '2026-10-01T00:00:00Z', true),
      device('hors-ligne', '2026-10-19T10:00:30Z', false),
      device('kubeconfig', '2026-10-19T10:00:40Z', undefined),
      device('second', '2026-10-19T10:02:00Z', true),
      device('premier', '2026-10-19T10:01:00Z', true),
    ];
    expect(arrivedDevice(devices, SINCE, new Set(['ancien']))?.id).toBe('premier');
    expect(arrivedDevice(devices, SINCE, new Set(['ancien', 'premier']))?.id).toBe('second');
    expect(arrivedDevice(devices.slice(0, 3), SINCE, undefined)).toBeUndefined();
  });

  it('sans horodatage d’enrôlement, seule la liste d’avant tranche ; sans aucune des deux, rien', () => {
    const devices = [device('ancien', '2026-10-01T00:00:00Z', true), device('neuf', '', true)];
    expect(arrivedDevice(devices, undefined, new Set(['ancien']))?.id).toBe('neuf');
    expect(arrivedDevice(devices, undefined, undefined)).toBeUndefined();
  });

  it('l’hôte à ouvrir en sortie : celui de la commande, sinon celui de la console', () => {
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
