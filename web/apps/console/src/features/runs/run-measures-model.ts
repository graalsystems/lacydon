// SPDX-License-Identifier: Apache-2.0
import { dimensionsLabel, type RunMeasure } from './run-measures-api';

/**
 * Les mesures d'un run, rangées pour l'onglet Métriques (retour de Vincent du 2026-11-06 : « un tableau ») :
 *   - une mesure À DIMENSION (plusieurs lignes d'un même nom, ex. `dlt.rows_loaded` par `table`) devient un
 *     graphe en barres horizontales, une barre par valeur de dimension, triées de la plus grande à la plus petite ;
 *   - une mesure SCALAIRE (une seule ligne de ce nom) devient une tuile.
 * Les dimensions communes à toutes les lignes d'un nom (`command=run` des mesures dbt) ne distinguent rien :
 * seule la partie qui varie nomme une barre.
 */
export type MeasureBar = { key: string; label: string; value: number };
export type MeasureChartModel = {
  name: string;
  unit: string | undefined;
  /** Clés de dimension qui varient d'une barre à l'autre (titre « par table »). */
  by: string[];
  /** Dimensions partagées par toutes les barres (`command=run`), lues sous le titre. */
  common: string;
  bars: MeasureBar[];
};
export type MeasureTileModel = {
  name: string;
  unit: string | undefined;
  value: number;
  dimensions: string;
};

/** Au-delà, les barres les plus petites sont regroupées (« n autres », lues dans le tableau). */
export const MAX_BARS = 12;

/** Les mesures déclarées par le run d'abord, celles de la plateforme (`run.*`) ensuite, puis par nom. */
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

/** Les `MAX_BARS` premières barres, et ce qui reste (nombre et total), lu dans le tableau. */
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
