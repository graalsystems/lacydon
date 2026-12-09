// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { asMetricWindow, DEFAULT_METRIC_WINDOW, METRIC_WINDOWS } from './metric-window';

describe('périodes des métriques d’un projet', () => {
  it('une valeur connue est gardée, le reste retombe sur la dernière heure', () => {
    expect(asMetricWindow('week')).toBe('week');
    expect(asMetricWindow('toString')).toBe(DEFAULT_METRIC_WINDOW);
    expect(asMetricWindow(undefined)).toBe('hour');
  });

  it('aucune période ne dépasse la fenêtre du backend (31 jours)', () => {
    expect(Math.max(...Object.values(METRIC_WINDOWS))).toBeLessThanOrEqual(31 * 24 * 60);
  });
});
