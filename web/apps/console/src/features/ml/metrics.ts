// SPDX-License-Identifier: Apache-2.0
import type { RunStatus } from '@/components/patterns';

/**
 * Métriques et paramètres d'un run d'expérience — fonctions pures, testées par `metrics.test.ts`.
 *
 * Deux écarts entre le contrat et le backend sont absorbés ICI, et nulle part ailleurs :
 *   - `RunMetric.timestamp` : le contrat déclare une date ISO 8601, le backend émet un `Long`
 *     (millisecondes, `RunMetric.java`) — les deux sont lus ;
 *   - `RunParam.value` : le contrat déclare un nombre, le backend une chaîne (`RunParam.java`), et
 *     un hyperparamètre MLflow est une chaîne (`optimizer=adam`) — les deux sont lus.
 * Les deux écarts sont déclarés dans `mocks/handlers.contract.test.ts` (CONTRACT_DEFECTS).
 */

/** Un point de métrique normalisé : `at` en millisecondes depuis l'époque, ou absent. */
export type MetricPoint = { key: string; value: number; step: number; at: number | undefined };

/** Forme reçue (`RunMetric`) : chaque champ peut manquer, `timestamp` a deux formes. */
export type RawMetric = { key?: string; value?: number; step?: number; timestamp?: string | number };

/** Date ISO (contrat) ou millisecondes (backend) → millisecondes ; illisible → `undefined`. */
export function toEpochMs(value: unknown): number | undefined {
  if (typeof value === 'number') return Number.isFinite(value) ? value : undefined;
  if (typeof value !== 'string' || value.trim() === '') return undefined;
  if (/^\d+$/u.test(value.trim())) return Number(value.trim());
  const parsed = Date.parse(value);
  return Number.isNaN(parsed) ? undefined : parsed;
}

/** Points exploitables d'une réponse `RunMetric[]` : sans clé ou sans valeur finie, ignorés. */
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
 * Regroupement par clé (le composant legacy faisait de même pour ses courbes), chaque série triée
 * par `step` puis par horodatage : le contrat ne garantit AUCUN ordre d'arrivée des points.
 * Les clés sortent par ordre alphabétique, pour que deux runs présentent leurs graphiques au même
 * endroit.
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

/** Dernière valeur d'une série : le plus grand `step`, puis le plus récent. */
export function lastPoint(series: readonly MetricPoint[]): MetricPoint | undefined {
  return [...series].sort(byStep).at(-1);
}

/** Sens d'une métrique : `min` = plus petit est meilleur (erreurs), `max` = plus grand est meilleur. */
export type MetricDirection = 'min' | 'max';

const LOWER_IS_BETTER = /(^|[_\-. ])(rmse|mse|mae|mape|smape|loss|error|err|log_?loss)($|[_\-. @])/iu;
const HIGHER_IS_BETTER =
  /(^|[_\-. ])(r2|r²|accuracy|acc|auc|roc_auc|f1|precision|recall|score|ndcg|map)($|[_\-. @])/iu;

/**
 * Sens d'une métrique déduit de son nom (conventions de scikit-learn et de MLflow). Un nom inconnu
 * n'a pas de sens : la comparaison ne désigne alors aucun « meilleur » run plutôt que d'inventer.
 */
export function metricDirection(key: string): MetricDirection | undefined {
  if (LOWER_IS_BETTER.test(key)) return 'min';
  if (HIGHER_IS_BETTER.test(key)) return 'max';
  return undefined;
}

/**
 * Index de la meilleure valeur, ou `undefined` : sens inconnu, moins de deux valeurs, ou égalité
 * au sommet (deux runs également bons ne se départagent pas en silence).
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
 * Graduations « rondes » (1, 2, 2,5, 5 × 10ⁿ) couvrant `[min, max]` — au plus `count + 2` valeurs.
 * Un intervalle nul s'élargit autour de sa valeur pour garder un axe lisible.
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
  // Arrondi à la précision du pas : 0.1 + 0.2 ne doit pas afficher 0.30000000000000004.
  const decimals = Math.max(0, -Math.floor(Math.log10(step)) + 1);
  for (let value = start; value <= end + step / 2; value += step) ticks.push(Number(value.toFixed(decimals)));
  return ticks;
}

/** Valeur d'un paramètre, quelle que soit sa forme reçue (chaîne au backend, nombre au contrat). */
export function paramValue(value: unknown): string {
  if (typeof value === 'string') return value;
  if (typeof value === 'number' && Number.isFinite(value)) return String(value);
  if (typeof value === 'boolean') return String(value);
  return '';
}

/**
 * Statut MLflow d'un run d'expérience (`RUNNING`, `SCHEDULED`, `FINISHED`, `FAILED`, `KILLED` —
 * `ExperimentManager#createRunForExperiment` pose `RUNNING`) → statut du `StatusBadge`, seul
 * composant autorisé pour un statut de run. Une valeur inconnue devient `pending`.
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

/** Durée d'un run en secondes ; un run sans fin se mesure jusqu'à `now`. */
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

/** Valeur de métrique lisible : 4 chiffres significatifs au plus, séparateurs de la langue. */
export function formatMetric(value: number | undefined, locale: string): string {
  if (value === undefined || !Number.isFinite(value)) return '—';
  return new Intl.NumberFormat(locale, { maximumSignificantDigits: 4 }).format(value);
}
