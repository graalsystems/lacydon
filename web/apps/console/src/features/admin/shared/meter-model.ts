// SPDX-License-Identifier: Apache-2.0
/** Thresholds of the "consumed / limit" gauge (see `usage-meter.tsx`). */
export const WARNING_RATIO = 0.75;
export const DANGER_RATIO = 0.9;

export type MeterLevel = 'normal' | 'warning' | 'danger';

export function meterLevel(current: number, limit: number): MeterLevel {
  if (limit <= 0) return current > 0 ? 'danger' : 'normal';
  const ratio = current / limit;
  if (ratio >= DANGER_RATIO) return 'danger';
  if (ratio >= WARNING_RATIO) return 'warning';
  return 'normal';
}
