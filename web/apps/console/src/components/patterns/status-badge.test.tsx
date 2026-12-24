// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { renderWithProviders } from '@/test/render';
import { RUN_STATUSES, STATUS_TONES, StatusBadge } from './status-badge';

describe('StatusBadge — pill per state', () => {
  it.each(RUN_STATUSES)('%s: translated label, data-status, a non-color marker (icon or dot)', (status) => {
    const { container } = renderWithProviders(<StatusBadge status={status} />);
    const badge = container.querySelector(`[data-status="${status}"]`);
    expect(badge).not.toBeNull();
    // A single data-status: the e2e count `[data-status=…]` in a list.
    expect(container.querySelectorAll('[data-status]')).toHaveLength(1);
    // Color is never alone: an icon (svg) or, for `running`, the pulsing dot.
    const marker =
      status === 'running' ? badge?.querySelector('span[aria-hidden]') : badge?.querySelector('svg');
    expect(marker).not.toBeNull();
    expect(marker?.getAttribute('aria-hidden')).not.toBeNull();
  });

  it('hue grid: scheduled amber, running blue, failed red, canceled neutral', () => {
    expect(STATUS_TONES.queued).toBe('scheduled');
    expect(STATUS_TONES.pending).toBe('scheduled');
    expect(STATUS_TONES.running).toBe('info');
    expect(STATUS_TONES.succeeded).toBe('success');
    expect(STATUS_TONES.failed).toBe('danger');
    expect(STATUS_TONES.retrying).toBe('warning');
    expect(STATUS_TONES.cancelled).toBe('neutral');
    expect(STATUS_TONES.skipped).toBe('neutral');
  });

  it('the hue follows the status token (bg-*-subtle), never a hard-coded color', () => {
    const { container } = renderWithProviders(<StatusBadge status="queued" />);
    expect(container.querySelector('[data-status="queued"]')?.className).toContain('bg-scheduled-subtle');
  });
});
