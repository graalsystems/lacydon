// SPDX-License-Identifier: Apache-2.0
import { useTranslation } from 'react-i18next';
import { formatNumber, formatTime } from '@/lib/format';

export type MetricPoint = { at: string; value: number };

const WIDTH = 280;
const HEIGHT = 64;
const PAD = 4;
const MAX_MARKED_POINTS = 40;

/**
 * Une série de métriques d'un run : une seule série, donc pas de légende — le titre la nomme.
 * Ligne de 2 px à la couleur de marque (token), ligne de base discrète, valeurs en encre de texte.
 * Survol : chaque point porte une cible plus large que la marque, avec son heure et sa valeur
 * (`<title>`, l'infobulle native — aucune bibliothèque de graphiques n'entre dans le bundle).
 * Lecture sans graphique : dernière valeur, minimum et maximum en clair, et un `aria-label`.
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
   * Un repère de 8 px par point (anneau de 2 px à la couleur de la surface) : un seul point ne trace sinon
   * RIEN de visible, et quelques runs se lisent mieux point par point (retour de Vincent du 2026-11-06).
   * Par défaut jusqu'à `MAX_MARKED_POINTS` points ; au-delà la ligne suffit (relevés cpu/mémoire).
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
          {/* Le SVG s'étire (`preserveAspectRatio="none"`) : un cercle deviendrait une ellipse. Un tracé de
              longueur nulle à bout rond, en trait non mis à l'échelle, reste un disque de 8 px. */}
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
