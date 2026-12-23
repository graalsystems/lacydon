// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { asMetricWindow, DEFAULT_METRIC_WINDOW, METRIC_WINDOWS } from './metric-window';

describe('metric periods of a project', () => {
  it('a known value is kept, the rest falls back to the last hour', () => {
    expect(asMetricWindow('week')).toBe('week');
    expect(asMetricWindow('toString')).toBe(DEFAULT_METRIC_WINDOW);
    expect(asMetricWindow(undefined)).toBe('hour');
  });

  it('no period exceeds the backend window (31 days)', () => {
    expect(Math.max(...Object.values(METRIC_WINDOWS))).toBeLessThanOrEqual(31 * 24 * 60);
  });
});
