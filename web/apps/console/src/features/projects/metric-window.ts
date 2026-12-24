// SPDX-License-Identifier: Apache-2.0
/**
 * Periods of the Metrics screen of a project, in minutes. The backend caps the window at 31 days and at
 * 500 points (`ResourceMetrics`); beyond 7 days of fine-grained readings it reads the hourly rollup.
 */
export const METRIC_WINDOWS = { hour: 60, day: 24 * 60, week: 7 * 24 * 60 } as const;
export type MetricWindow = keyof typeof METRIC_WINDOWS;
export const DEFAULT_METRIC_WINDOW: MetricWindow = 'hour';

export const asMetricWindow = (value: unknown): MetricWindow =>
  typeof value === 'string' && Object.hasOwn(METRIC_WINDOWS, value)
    ? (value as MetricWindow)
    : DEFAULT_METRIC_WINDOW;
