// SPDX-License-Identifier: Apache-2.0
import { useId, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { formatNumber } from '@/lib/format';
import { cn } from '@/lib/utils';
import type { RunMeasure } from './run-measures-api';
import { foldBars, groupMeasures, type MeasureChartModel } from './run-measures-model';

/**
 * Charts of the Metrics tab of a run (feedback from Vincent of 2026-11-06), above the table which remains the
 * complete view. Method of the `dataviz` skill: a measure with a dimension = magnitude per category →
 * HORIZONTAL bars (readable labels, even long ones: table names), sorted, ONE series hence one hue
 * (`chart-1`) and no legend (the title names the series); 12 px bars with a rounded end anchored on the left,
 * separated by a gap. Each bar carries its value AS TEXT (text ink, never the series hue):
 * nothing is read on hover alone, which only makes the bar stand out. Scalar measures: tiles.
 */
export function RunMeasuresCharts({
  measures,
  unitLabel,
}: {
  measures: readonly RunMeasure[];
  /** `useUnitLabel` of the tab (passed in, so as not to import the tab that imports this module). */
  unitLabel: (unit: string | undefined) => string;
}) {
  const { i18n } = useTranslation();
  const { charts, tiles } = groupMeasures(measures);
  if (charts.length === 0 && tiles.length === 0) return null;
  const value = (number: number, unit: string | undefined) =>
    `${formatNumber(number, i18n.language)} ${unit ? unitLabel(unit) : ''}`.trim();

  return (
    <div className="space-y-4 px-6 pt-4" data-testid="run-measures-charts">
      {tiles.length > 0 && (
        <dl className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4" data-testid="run-measures-tiles">
          {tiles.map((tile) => (
            <div
              key={tile.name}
              className="min-w-0 rounded-xl border bg-surface-1 px-4 py-3"
              data-testid={`run-measure-tile-${tile.name}`}
            >
              <dt className="truncate font-mono text-2xs text-muted-foreground" title={tile.name}>
                {tile.name}
              </dt>
              <dd className="font-mono text-lg text-foreground tabular-nums">
                {value(tile.value, tile.unit)}
              </dd>
              {tile.dimensions && (
                <dd className="truncate font-mono text-2xs text-muted-foreground">{tile.dimensions}</dd>
              )}
            </div>
          ))}
        </dl>
      )}
      {charts.length > 0 && (
        <div className="grid gap-4 lg:grid-cols-2">
          {charts.map((chart) => (
            <MeasureBars key={chart.name} chart={chart} format={(n) => value(n, chart.unit)} />
          ))}
        </div>
      )}
    </div>
  );
}

function MeasureBars({ chart, format }: { chart: MeasureChartModel; format: (value: number) => string }) {
  const { t } = useTranslation();
  const titleId = useId();
  const [active, setActive] = useState<string | undefined>();
  const { shown, rest } = foldBars(chart.bars);
  const max = Math.max(0, ...shown.map((bar) => bar.value));
  const title =
    chart.by.length > 0
      ? t('run.measures.charts.by', { name: chart.name, dimension: chart.by.join(', ') })
      : chart.name;

  return (
    <figure
      className="space-y-3 rounded-xl border bg-surface-1 p-4"
      aria-labelledby={titleId}
      data-testid={`run-measure-chart-${chart.name}`}
    >
      <figcaption id={titleId} className="space-y-0.5">
        <span className="block font-mono text-xs text-foreground">{title}</span>
        {chart.common && (
          <span className="block font-mono text-2xs text-muted-foreground">{chart.common}</span>
        )}
      </figcaption>
      {/* A list: each bar is a label and a value AS TEXT; the colored stroke is only a marker. */}
      <ul className="space-y-1.5" onPointerLeave={() => setActive(undefined)}>
        {shown.map((bar) => (
          <li
            key={bar.key}
            className={cn(
              'grid grid-cols-[minmax(0,9rem)_minmax(0,1fr)_auto] items-center gap-3 text-2xs transition-opacity',
              active !== undefined && active !== bar.key && 'opacity-45',
            )}
            onPointerEnter={() => setActive(bar.key)}
            data-testid="run-measure-bar"
          >
            <span className="truncate font-mono text-muted-foreground" title={bar.label}>
              {bar.label}
            </span>
            <span className="flex h-3 items-center" aria-hidden>
              <span
                className="h-3 rounded-r bg-chart-1"
                style={{ width: `${max > 0 ? Math.max(1, (Math.max(0, bar.value) / max) * 100) : 0}%` }}
              />
            </span>
            <span className="text-right font-mono text-foreground tabular-nums">{format(bar.value)}</span>
          </li>
        ))}
      </ul>
      {rest && (
        <p className="text-2xs text-muted-foreground">
          {t('run.measures.charts.rest', { count: rest.count, total: format(rest.total) })}
        </p>
      )}
    </figure>
  );
}
