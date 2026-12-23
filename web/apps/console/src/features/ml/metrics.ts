// SPDX-License-Identifier: Apache-2.0
import type { RunStatus } from '@/components/patterns';

/**
 * Metrics and parameters of an experiment run — pure functions, tested by `metrics.test.ts`.
 *
 * Two gaps between the contract and the backend are absorbed HERE, and nowhere else:
 *   - `RunMetric.timestamp`: the contract declares an ISO 8601 date, the backend emits a `Long`
 *     (milliseconds, `RunMetric.java`) — both are read;
 *   - `RunParam.value`: the contract declares a number, the backend a string (`RunParam.java`), and
 *     an MLflow hyperparameter is a string (`optimizer=adam`) — both are read.
 * Both gaps are declared in `mocks/handlers.contract.test.ts` (CONTRACT_DEFECTS).
 */

/** A normalized metric point: `at` in milliseconds since the epoch, or absent. */
export type MetricPoint = { key: string; value: number; step: number; at: number | undefined };

/** Received shape (`RunMetric`): each field may be missing, `timestamp` has two forms. */
export type RawMetric = { key?: string; value?: number; step?: number; timestamp?: string | number };

/** ISO date (contract) or milliseconds (backend) → milliseconds; unreadable → `undefined`. */
export function toEpochMs(value: unknown): number | undefined {
  if (typeof value === 'number') return Number.isFinite(value) ? value : undefined;
  if (typeof value !== 'string' || value.trim() === '') return undefined;
  if (/^\d+$/u.test(value.trim())) return Number(value.trim());
  const parsed = Date.parse(value);
  return Number.isNaN(parsed) ? undefined : parsed;
}

/** Usable points of a `RunMetric[]` response: without a key or a finite value, ignored. */
export function toMetricPoints(raw: readonly RawMetric[] | undefined): MetricPoint[] {
  return (raw ?? []).flatMap((metric) =>
    typeof metric.key === 'string' &&
    metric.key !== '' &&
    typeof metric.value === 'number' &&
    Number.isFinite(metric.value)
      ? [
          {
            key: metric.key,
            value: metric.value,
            step: typeof metric.step === 'number' && Number.isFinite(metric.step) ? metric.step : 0,
            at: toEpochMs(metric.timestamp),
          },
        ]
      : [],
  );
}

const byStep = (a: MetricPoint, b: MetricPoint) => a.step - b.step || (a.at ?? 0) - (b.at ?? 0);

/**
 * Grouping by key (the legacy component did the same for its curves), each series sorted
 * by `step` then by timestamp: the contract guarantees NO arrival order of the points.
 * The keys come out in alphabetical order, so that two runs present their charts in the same
 * place.
 */
export function groupByKey(points: readonly MetricPoint[]): Map<string, MetricPoint[]> {
  const groups = new Map<string, MetricPoint[]>();
  for (const point of points) groups.set(point.key, [...(groups.get(point.key) ?? []), point]);
  return new Map(
    [...groups.entries()]
      .sort(([a], [b]) => a.localeCompare(b))
      .map(([key, series]) => [key, [...series].sort(byStep)] as const),
  );
}

/** Last value of a series: the largest `step`, then the most recent. */
export function lastPoint(series: readonly MetricPoint[]): MetricPoint | undefined {
  return [...series].sort(byStep).at(-1);
}

/** Direction of a metric: `min` = smaller is better (errors), `max` = larger is better. */
export type MetricDirection = 'min' | 'max';

const LOWER_IS_BETTER = /(^|[_\-. ])(rmse|mse|mae|mape|smape|loss|error|err|log_?loss)($|[_\-. @])/iu;
const HIGHER_IS_BETTER =
  /(^|[_\-. ])(r2|r²|accuracy|acc|auc|roc_auc|f1|precision|recall|score|ndcg|map)($|[_\-. @])/iu;

/**
 * Direction of a metric deduced from its name (scikit-learn and MLflow conventions). An unknown name
 * has no direction: the comparison then designates no "best" run rather than making one up.
 */
export function metricDirection(key: string): MetricDirection | undefined {
  if (LOWER_IS_BETTER.test(key)) return 'min';
  if (HIGHER_IS_BETTER.test(key)) return 'max';
  return undefined;
}

/**
 * Index of the best value, or `undefined`: unknown direction, fewer than two values, or a tie
 * at the top (two equally good runs are not silently separated).
 */
export function bestIndex(
  values: readonly (number | undefined)[],
  direction: MetricDirection | undefined,
): number | undefined {
  if (!direction) return undefined;
  const defined = values.flatMap((value, index) => (value === undefined ? [] : [{ value, index }]));
  if (defined.length < 2) return undefined;
  const target =
    direction === 'min'
      ? Math.min(...defined.map((entry) => entry.value))
      : Math.max(...defined.map((entry) => entry.value));
  const winners = defined.filter((entry) => entry.value === target);
  return winners.length === 1 ? winners[0]!.index : undefined;
}

/**
 * "Round" ticks (1, 2, 2.5, 5 × 10ⁿ) covering `[min, max]` — at most `count + 2` values.
 * A zero interval is widened around its value to keep a readable axis.
 */
export function niceTicks(min: number, max: number, count = 4): number[] {
  if (!Number.isFinite(min) || !Number.isFinite(max)) return [];
  let low = Math.min(min, max);
  let high = Math.max(min, max);
  if (low === high) {
    const pad = low === 0 ? 1 : Math.abs(low) * 0.1;
    low -= pad;
    high += pad;
  }
  const raw = (high - low) / Math.max(1, count);
  const magnitude = 10 ** Math.floor(Math.log10(raw));
  const step = ([1, 2, 2.5, 5, 10].find((factor) => factor * magnitude >= raw) ?? 10) * magnitude;
  const start = Math.floor(low / step) * step;
  const end = Math.ceil(high / step) * step;
  const ticks: number[] = [];
  // Rounded to the precision of the step: 0.1 + 0.2 must not display 0.30000000000000004.
  const decimals = Math.max(0, -Math.floor(Math.log10(step)) + 1);
  for (let value = start; value <= end + step / 2; value += step) ticks.push(Number(value.toFixed(decimals)));
  return ticks;
}

/** Value of a parameter, whatever its received shape (string in the backend, number in the contract). */
export function paramValue(value: unknown): string {
  if (typeof value === 'string') return value;
  if (typeof value === 'number' && Number.isFinite(value)) return String(value);
  if (typeof value === 'boolean') return String(value);
  return '';
}

/**
 * MLflow status of an experiment run (`RUNNING`, `SCHEDULED`, `FINISHED`, `FAILED`, `KILLED` —
 * `ExperimentManager#createRunForExperiment` sets `RUNNING`) → status of the `StatusBadge`, the only
 * component allowed for a run status. An unknown value becomes `pending`.
 */
export function experimentRunStatus(status: string | undefined): RunStatus {
  switch ((status ?? '').toUpperCase()) {
    case 'RUNNING':
      return 'running';
    case 'SCHEDULED':
      return 'queued';
    case 'FINISHED':
      return 'succeeded';
    case 'FAILED':
      return 'failed';
    case 'KILLED':
      return 'cancelled';
    default:
      return 'pending';
  }
}

/** Duration of a run in seconds; a run without an end is measured up to `now`. */
export function runDurationSeconds(
  start: string | undefined,
  end: string | undefined,
  now: Date,
): number | undefined {
  const from = toEpochMs(start);
  if (from === undefined) return undefined;
  const to = toEpochMs(end) ?? now.getTime();
  return to >= from ? (to - from) / 1000 : undefined;
}

/** Readable metric value: 4 significant digits at most, separators of the language. */
export function formatMetric(value: number | undefined, locale: string): string {
  if (value === undefined || !Number.isFinite(value)) return '—';
  return new Intl.NumberFormat(locale, { maximumSignificantDigits: 4 }).format(value);
}
