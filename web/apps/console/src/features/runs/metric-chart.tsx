// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { formatNumber, formatTime } from '@/lib/format';

export type MetricPoint = { at: string; value: number };

const WIDTH = 280;
const HEIGHT = 64;
const PAD = 4;
const MAX_MARKED_POINTS = 40;

/**
 * One metric series of a run: a single series, hence no legend — the title names it.
 * 2 px line in the brand color (token), discreet baseline, values in text ink.
 * Hover: each point carries a target larger than the mark, with its time and value
 * (`<title>`, the native tooltip — no charting library enters the bundle).
 * Reading without the chart: last value, minimum and maximum in plain text, and an `aria-label`.
 */
export function MetricChart({
  label,
  points,
  locale,
  markers = points.length <= MAX_MARKED_POINTS,
}: {
  label: string;
  points: MetricPoint[];
  locale: string;
  /**
   * An 8 px marker per point (2 px ring in the surface color): otherwise a single point draws
   * NOTHING visible, and a few runs read better point by point (feedback from Vincent of 2026-11-06).
   * By default up to `MAX_MARKED_POINTS` points; beyond that the line is enough (cpu/memory readings).
   */
  markers?: boolean;
}) {
  const { t } = useTranslation();
  const values = points.map((point) => point.value);
  const last = values.at(-1);
  const min = values.length > 0 ? Math.min(...values) : undefined;
  const max = values.length > 0 ? Math.max(...values) : undefined;
  const span = min !== undefined && max !== undefined && max > min ? max - min : 1;
  const x = (index: number) =>
    points.length <= 1 ? WIDTH / 2 : PAD + (index * (WIDTH - 2 * PAD)) / (points.length - 1);
  const y = (value: number) =>
    min === undefined || max === undefined || max === min
      ? HEIGHT / 2
      : HEIGHT - PAD - ((value - min) * (HEIGHT - 2 * PAD)) / span;
  const path = points
    .map((point, index) => `${index === 0 ? 'M' : 'L'}${x(index)},${y(point.value)}`)
    .join(' ');
  const fmt = (value: number | undefined) => (value === undefined ? '—' : formatNumber(value, locale));

  return (
    <figure className="space-y-2 rounded-lg border bg-surface-1 p-4" data-testid="run-metric">
      <figcaption className="flex items-baseline justify-between gap-3">
        <span className="text-caption text-muted-foreground uppercase">{label}</span>
        <span className="font-mono text-body text-foreground tabular-nums">{fmt(last)}</span>
      </figcaption>
      {points.length === 0 ? (
        <p className="py-5 text-center text-2xs text-muted-foreground">{t('run.metrics.noPoints')}</p>
      ) : (
        <svg
          viewBox={`0 0 ${WIDTH} ${HEIGHT}`}
          className="h-16 w-full overflow-visible"
          role="img"
          aria-label={t('run.metrics.summary', {
            metric: label,
            last: fmt(last),
            min: fmt(min),
            max: fmt(max),
          })}
          preserveAspectRatio="none"
        >
          <line x1={0} x2={WIDTH} y1={HEIGHT - 1} y2={HEIGHT - 1} className="stroke-border" strokeWidth={1} />
          <path
            d={path}
            fill="none"
            className="stroke-primary"
            strokeWidth={2}
            strokeLinejoin="round"
            strokeLinecap="round"
            vectorEffect="non-scaling-stroke"
          />
          {/* The SVG stretches (`preserveAspectRatio="none"`): a circle would become an ellipse. A zero-length
              path with a round cap, with a non-scaled stroke, remains an 8 px disc. */}
          {markers &&
            points.map((point, index) => (
              <g key={`marker-${point.at}`} aria-hidden data-testid="run-metric-marker">
                <path
                  d={`M${x(index)},${y(point.value)}h0`}
                  className="stroke-surface-1"
                  strokeWidth={12}
                  strokeLinecap="round"
                  vectorEffect="non-scaling-stroke"
                />
                <path
                  d={`M${x(index)},${y(point.value)}h0`}
                  className="stroke-primary"
                  strokeWidth={8}
                  strokeLinecap="round"
                  vectorEffect="non-scaling-stroke"
                />
              </g>
            ))}
          {points.map((point, index) => (
            <circle key={point.at} cx={x(index)} cy={y(point.value)} r={8} className="fill-transparent">
              <title>{`${formatTime(new Date(point.at), locale)} · ${fmt(point.value)}`}</title>
            </circle>
          ))}
        </svg>
      )}
      <p className="flex justify-between text-2xs text-muted-foreground tabular-nums">
        <span>{t('run.metrics.min', { value: fmt(min) })}</span>
        <span>{t('run.metrics.max', { value: fmt(max) })}</span>
      </p>
    </figure>
  );
}
