// SPDX-License-Identifier: Apache-2.0
import { dimensionsLabel, type RunMeasure } from './run-measures-api';

/**
 * The measures of a run, arranged for the Metrics tab (feedback from Vincent of 2026-11-06: "a table"):
 *   - a measure WITH A DIMENSION (several rows of one name, e.g. `dlt.rows_loaded` by `table`) becomes a
 *     horizontal bar chart, one bar per dimension value, sorted from the largest to the smallest;
 *   - a SCALAR measure (a single row of that name) becomes a tile.
 * The dimensions common to all rows of a name (`command=run` of dbt measures) distinguish nothing:
 * only the part that varies names a bar.
 */
export type MeasureBar = { key: string; label: string; value: number };
export type MeasureChartModel = {
  name: string;
  unit: string | undefined;
  /** Dimension keys that vary from one bar to another (title "by table"). */
  by: string[];
  /** Dimensions shared by all bars (`command=run`), read under the title. */
  common: string;
  bars: MeasureBar[];
};
export type MeasureTileModel = {
  name: string;
  unit: string | undefined;
  value: number;
  dimensions: string;
};

/** Beyond that, the smallest bars are grouped ("n others", read in the table). */
export const MAX_BARS = 12;

/** The measures declared by the run first, those of the platform (`run.*`) next, then by name. */
export const byDeclaredFirst = (a: string, b: string): number => {
  const platform = (name: string) => (name.startsWith('run.') ? 1 : 0);
  return platform(a) - platform(b) || a.localeCompare(b);
};

export function groupMeasures(measures: readonly RunMeasure[]): {
  charts: MeasureChartModel[];
  tiles: MeasureTileModel[];
} {
  const byName = new Map<string, RunMeasure[]>();
  for (const measure of measures) {
    if (!measure.name || typeof measure.value !== 'number' || !Number.isFinite(measure.value)) continue;
    byName.set(measure.name, [...(byName.get(measure.name) ?? []), measure]);
  }
  const charts: MeasureChartModel[] = [];
  const tiles: MeasureTileModel[] = [];
  for (const name of [...byName.keys()].sort(byDeclaredFirst)) {
    const rows = byName.get(name)!;
    const unit = rows.find((row) => row.unit)?.unit;
    if (rows.length === 1) {
      const [row] = rows;
      tiles.push({ name, unit, value: row!.value!, dimensions: dimensionsLabel(row!.dimensions) });
      continue;
    }
    const keys = [...new Set(rows.flatMap((row) => Object.keys(row.dimensions ?? {})))].sort();
    const varying = keys.filter((key) => new Set(rows.map((row) => row.dimensions?.[key] ?? '')).size > 1);
    const common = Object.fromEntries(
      keys.filter((key) => !varying.includes(key)).map((key) => [key, rows[0]!.dimensions?.[key] ?? '']),
    );
    const bars = rows
      .map((row, index) => {
        const own = Object.fromEntries(varying.map((key) => [key, row.dimensions?.[key] ?? '']));
        const label =
          varying.length === 1 ? (own[varying[0]!] ?? '') : dimensionsLabel(own as Record<string, string>);
        return { key: `${dimensionsLabel(row.dimensions)}|${index}`, label: label || '—', value: row.value! };
      })
      .sort((a, b) => b.value - a.value || a.label.localeCompare(b.label));
    charts.push({ name, unit, by: varying, common: dimensionsLabel(common), bars });
  }
  return { charts, tiles };
}

/** The first `MAX_BARS` bars, and what remains (number and total), read in the table. */
export function foldBars(bars: readonly MeasureBar[]): {
  shown: MeasureBar[];
  rest: { count: number; total: number } | undefined;
} {
  if (bars.length <= MAX_BARS) return { shown: [...bars], rest: undefined };
  const rest = bars.slice(MAX_BARS);
  return {
    shown: bars.slice(0, MAX_BARS),
    rest: { count: rest.length, total: rest.reduce((sum, bar) => sum + bar.value, 0) },
  };
}
