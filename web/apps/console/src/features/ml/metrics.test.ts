// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  bestIndex,
  experimentRunStatus,
  formatMetric,
  groupByKey,
  lastPoint,
  metricDirection,
  niceTicks,
  paramValue,
  runDurationSeconds,
  toEpochMs,
  toMetricPoints,
} from './metrics';

describe('metrics — the two forms received', () => {
  it('`timestamp`: ISO date (contract) or milliseconds (backend), both give the same instant', () => {
    expect(toEpochMs('2026-09-24T12:32:00Z')).toBe(Date.UTC(2026, 8, 24, 12, 32));
    expect(toEpochMs(Date.UTC(2026, 8, 24, 12, 32))).toBe(Date.UTC(2026, 8, 24, 12, 32));
    expect(toEpochMs('1790000000000')).toBe(1_790_000_000_000);
    expect(toEpochMs('hier')).toBeUndefined();
    expect(toEpochMs(undefined)).toBeUndefined();
    expect(toEpochMs(Number.NaN)).toBeUndefined();
  });

  it('a point without a key or finite value is ignored; a missing step is 0', () => {
    expect(
      toMetricPoints([
        { key: 'rmse', value: 412.7, timestamp: 1_000 },
        { key: '', value: 1 },
        { key: 'r2' },
        { key: 'mae', value: Number.POSITIVE_INFINITY },
      ]),
    ).toEqual([{ key: 'rmse', value: 412.7, step: 0, at: 1_000 }]);
    expect(toMetricPoints(undefined)).toEqual([]);
  });

  it('grouping by key, sorted keys, points sorted by step then timestamp (no order in the contract)', () => {
    const groups = groupByKey(
      toMetricPoints([
        { key: 'rmse', value: 3, step: 20, timestamp: 3 },
        { key: 'r2', value: 0.8, step: 10, timestamp: 1 },
        { key: 'rmse', value: 1, step: 10, timestamp: 2 },
        { key: 'rmse', value: 2, step: 10, timestamp: 1 },
      ]),
    );
    expect([...groups.keys()]).toEqual(['r2', 'rmse']);
    expect(groups.get('rmse')?.map((point) => point.value)).toEqual([2, 1, 3]);
    expect(lastPoint(groups.get('rmse') ?? [])?.value).toBe(3);
    expect(lastPoint([])).toBeUndefined();
  });

  it('a parameter is a string in the backend, a number in the contract: both are displayed', () => {
    expect(paramValue('adam')).toBe('adam');
    expect(paramValue(0.05)).toBe('0.05');
    expect(paramValue(true)).toBe('true');
    expect(paramValue(undefined)).toBe('');
    expect(paramValue({ nested: 1 })).toBe('');
  });
});

describe('metrics — comparison', () => {
  it('direction is deduced from the name: errors downward, scores upward, otherwise none', () => {
    expect(metricDirection('rmse')).toBe('min');
    expect(metricDirection('val_loss')).toBe('min');
    expect(metricDirection('mean_absolute_error')).toBe('min');
    expect(metricDirection('mae')).toBe('min');
    expect(metricDirection('r2')).toBe('max');
    expect(metricDirection('test_accuracy')).toBe('max');
    expect(metricDirection('roc_auc')).toBe('max');
    expect(metricDirection('duree_entrainement')).toBeUndefined();
    // A word that CONTAINS a known key is not that key.
    expect(metricDirection('maestro')).toBeUndefined();
  });

  it('the best run: according to the direction; none if direction unknown, single value or tie at the top', () => {
    expect(bestIndex([412.7, 358.2, 392], 'min')).toBe(1);
    expect(bestIndex([0.81, 0.86, 0.84], 'max')).toBe(1);
    expect(bestIndex([0.81, undefined, 0.84], 'max')).toBe(2);
    expect(bestIndex([0.81, 0.86], undefined)).toBeUndefined();
    expect(bestIndex([0.81, undefined], 'max')).toBeUndefined();
    expect(bestIndex([0.86, 0.86, 0.5], 'max')).toBeUndefined();
  });

  it('round tick marks covering the interval, without floating-point rounding error', () => {
    expect(niceTicks(358.2, 521.4, 4)).toEqual([350, 400, 450, 500, 550]);
    expect(niceTicks(0.62, 0.86, 4)).toEqual([0.6, 0.7, 0.8, 0.9]);
    expect(niceTicks(0, 1, 4)).toEqual([0, 0.25, 0.5, 0.75, 1]);
    // Zero interval: widened around the value rather than a flat axis.
    const flat = niceTicks(412.7, 412.7, 4);
    expect(flat[0]).toBeLessThan(412.7);
    expect(flat.at(-1)).toBeGreaterThan(412.7);
    expect(niceTicks(Number.NaN, 1)).toEqual([]);
  });

  it('readable value: 4 significant digits, the language’s separators', () => {
    expect(formatMetric(358.2, 'fr-FR')).toBe('358,2');
    expect(formatMetric(0.857142, 'en')).toBe('0.8571');
    expect(formatMetric(undefined, 'fr-FR')).toBe('—');
  });
});

describe('experiment runs', () => {
  it('MLflow status → StatusBadge status; unknown → pending', () => {
    expect(experimentRunStatus('RUNNING')).toBe('running');
    expect(experimentRunStatus('SCHEDULED')).toBe('queued');
    expect(experimentRunStatus('FINISHED')).toBe('succeeded');
    expect(experimentRunStatus('finished')).toBe('succeeded');
    expect(experimentRunStatus('FAILED')).toBe('failed');
    expect(experimentRunStatus('KILLED')).toBe('cancelled');
    expect(experimentRunStatus('PAUSED')).toBe('pending');
    expect(experimentRunStatus(undefined)).toBe('pending');
  });

  it('duration: up to the end, or up to now for a running run', () => {
    const now = new Date('2026-09-28T10:00:00Z');
    expect(runDurationSeconds('2026-09-28T09:59:00Z', '2026-09-28T09:59:44Z', now)).toBe(44);
    expect(runDurationSeconds('2026-09-28T09:56:00Z', undefined, now)).toBe(240);
    expect(runDurationSeconds(undefined, undefined, now)).toBeUndefined();
    expect(runDurationSeconds('2026-09-28T11:00:00Z', undefined, now)).toBeUndefined();
  });
});
