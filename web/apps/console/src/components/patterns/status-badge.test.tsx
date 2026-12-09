// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { renderWithProviders } from '@/test/render';
import { RUN_STATUSES, STATUS_TONES, StatusBadge } from './status-badge';

describe('StatusBadge — pastille par état', () => {
  it.each(RUN_STATUSES)(
    '%s : libellé traduit, data-status, un repère non coloré (icône ou point)',
    (status) => {
      const { container } = renderWithProviders(<StatusBadge status={status} />);
      const badge = container.querySelector(`[data-status="${status}"]`);
      expect(badge).not.toBeNull();
      // Un seul data-status : les e2e comptent `[data-status=…]` dans une liste.
      expect(container.querySelectorAll('[data-status]')).toHaveLength(1);
      // La couleur n'est jamais seule : une icône (svg) ou, pour `running`, le point pulsé.
      const marker =
        status === 'running' ? badge?.querySelector('span[aria-hidden]') : badge?.querySelector('svg');
      expect(marker).not.toBeNull();
      expect(marker?.getAttribute('aria-hidden')).not.toBeNull();
    },
  );

  it('grille des teintes : planifié ambre, en cours bleu, échec rouge, annulé neutre', () => {
    expect(STATUS_TONES.queued).toBe('scheduled');
    expect(STATUS_TONES.pending).toBe('scheduled');
    expect(STATUS_TONES.running).toBe('info');
    expect(STATUS_TONES.succeeded).toBe('success');
    expect(STATUS_TONES.failed).toBe('danger');
    expect(STATUS_TONES.retrying).toBe('warning');
    expect(STATUS_TONES.cancelled).toBe('neutral');
    expect(STATUS_TONES.skipped).toBe('neutral');
  });

  it('la teinte suit le jeton du statut (bg-*-subtle), jamais une couleur en dur', () => {
    const { container } = renderWithProviders(<StatusBadge status="queued" />);
    expect(container.querySelector('[data-status="queued"]')?.className).toContain('bg-scheduled-subtle');
  });
});
