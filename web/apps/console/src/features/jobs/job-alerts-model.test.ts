// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import type { ContractAlertNotifications } from '@/api/contract';
import {
  alertRows,
  alertTarget,
  cleanNotifications,
  revealedSecrets,
  toAlert,
  withAdded,
  withRemoved,
} from './job-alerts-model';

const existing: ContractAlertNotifications = {
  on_failure: [
    {
      type: 'webhook',
      id: 'ntf_1',
      url: 'https://hooks.example.com/a?token=jeton-factice',
      secret: 'ne-repart-jamais',
    },
    { type: 'mail', to: 'ops@example.com' },
  ],
  on_start: [],
};

describe('alertes d’un job : modèle', () => {
  it('aplatit les trois listes, dans l’ordre des événements', () => {
    const rows = alertRows(existing);
    expect(rows.map((row) => [row.event, row.index])).toEqual([
      ['on_failure', 0],
      ['on_failure', 1],
    ]);
  });

  it('n’écrit jamais un secret : nettoyé à l’ajout comme au retrait, listes vides retirées', () => {
    const added = withAdded(existing, 'on_success', {
      type: 'webhook',
      url: 'https://x.example.com',
      secret: 'forgé',
    });
    expect(JSON.stringify(added)).not.toContain('ne-repart-jamais');
    expect(JSON.stringify(added)).not.toContain('forgé');
    expect(added.on_start).toBeUndefined();
    expect(added.on_success).toHaveLength(1);
    expect((added.on_failure?.[0] as { id?: string }).id).toBe('ntf_1');

    const removed = withRemoved(existing, 'on_failure', 0);
    expect(removed.on_failure).toEqual([{ type: 'mail', to: 'ops@example.com' }]);
    expect(withRemoved({ on_start: [{ type: 'mail', to: 'a@b.fr' }] }, 'on_start', 0)).toEqual({});
    expect(JSON.stringify(cleanNotifications(existing))).not.toContain('secret');
  });

  it('repère les secrets rendus une fois (webhooks avec id ET secret seulement)', () => {
    expect(revealedSecrets(existing)).toEqual([
      {
        id: 'ntf_1',
        event: 'on_failure',
        url: 'https://hooks.example.com/a?token=jeton-factice',
        secret: 'ne-repart-jamais',
      },
    ]);
    expect(revealedSecrets(cleanNotifications(existing))).toEqual([]);
  });

  it('affiche l’URL sans sa requête (souvent un jeton)', () => {
    expect(alertTarget(existing.on_failure![0]!)).toBe('https://hooks.example.com/a');
    expect(alertTarget(existing.on_failure![1]!)).toBe('ops@example.com');
  });

  it('formulaire → alerte : la fin du journal seulement pour l’échec d’un webhook', () => {
    expect(
      toAlert({
        event: 'on_failure',
        type: 'webhook',
        url: ' https://h.example.com ',
        method: 'POST',
        includeLogTail: true,
      }),
    ).toEqual({
      event: 'on_failure',
      notification: { type: 'webhook', url: 'https://h.example.com', method: 'POST', include_log_tail: true },
    });
    expect(
      toAlert({ event: 'on_success', type: 'webhook', url: 'https://h.example.com', includeLogTail: true })
        .notification,
    ).not.toHaveProperty('include_log_tail');
    expect(toAlert({ event: 'on_start', type: 'mail', to: 'ops@example.com', subject: '' })).toEqual({
      event: 'on_start',
      notification: { type: 'mail', to: 'ops@example.com' },
    });
  });
});
