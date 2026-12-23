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
      url: 'https://hooks.example.com/a?token=dummy-token',
      secret: 'never-restarts',
    },
    { type: 'mail', to: 'ops@example.com' },
  ],
  on_start: [],
};

describe('job alerts: model', () => {
  it('flattens the three lists, in event order', () => {
    const rows = alertRows(existing);
    expect(rows.map((row) => [row.event, row.index])).toEqual([
      ['on_failure', 0],
      ['on_failure', 1],
    ]);
  });

  it('never writes a secret: cleaned on add as on removal, empty lists removed', () => {
    const added = withAdded(existing, 'on_success', {
      type: 'webhook',
      url: 'https://x.example.com',
      secret: 'forgé',
    });
    expect(JSON.stringify(added)).not.toContain('never-restarts');
    expect(JSON.stringify(added)).not.toContain('forgé');
    expect(added.on_start).toBeUndefined();
    expect(added.on_success).toHaveLength(1);
    expect((added.on_failure?.[0] as { id?: string }).id).toBe('ntf_1');

    const removed = withRemoved(existing, 'on_failure', 0);
    expect(removed.on_failure).toEqual([{ type: 'mail', to: 'ops@example.com' }]);
    expect(withRemoved({ on_start: [{ type: 'mail', to: 'a@b.fr' }] }, 'on_start', 0)).toEqual({});
    expect(JSON.stringify(cleanNotifications(existing))).not.toContain('secret');
  });

  it('spots the secrets returned once (webhooks with id AND secret only)', () => {
    expect(revealedSecrets(existing)).toEqual([
      {
        id: 'ntf_1',
        event: 'on_failure',
        url: 'https://hooks.example.com/a?token=dummy-token',
        secret: 'never-restarts',
      },
    ]);
    expect(revealedSecrets(cleanNotifications(existing))).toEqual([]);
  });

  it('shows the URL without its query (often a token)', () => {
    expect(alertTarget(existing.on_failure![0]!)).toBe('https://hooks.example.com/a');
    expect(alertTarget(existing.on_failure![1]!)).toBe('ops@example.com');
  });

  it('form → alert: the end of the log only for the failure of a webhook', () => {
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
