// SPDX-License-Identifier: Apache-2.0
import { useEffect, useMemo, useRef, useState, type KeyboardEvent, type PointerEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { formatNumber } from '@/lib/format';
import { cn } from '@/lib/utils';
import { formatMetric, niceTicks, type MetricPoint } from './metrics';

/**
 * Graphique d'une métrique, pour un run ou pour les runs comparés (trois au plus). Aucune
 * bibliothèque de graphiques n'entre dans le bundle : du SVG, des tokens, et deux formes choisies
 * par les données (méthode de la skill `dataviz`) :
 *   - **courbes** (valeur en fonction du pas) dès qu'un run a plusieurs points : tendance ;
 *   - **barres horizontales** quand chaque run n'a qu'un point (un modèle linéaire n'itère pas,
 *     la graine de la démo consigne au pas 0) : comparaison de grandeurs, depuis une ligne de base 0.
 *
 * Identité d'un run : sa teinte (`--color-chart-1..3`) ET deux repères non chromatiques — la forme
 * du repère (rond, carré, losange) et le motif du trait (plein, tirets, pointillés) —, plus la
 * légende et les libellés directs (WCAG 1.4.1). La palette est tenue distincte sous deutéranopie,
 * protanopie et tritanopie par `@graalsystems/tokens` (ΔE ≥ 10, CONTRAST.md), mais une simulation n'est
 * pas un lecteur : la couleur n'est jamais seule. Les textes portent les tokens de texte, jamais la
 * couleur d'une série.
 *
 * Survol : un réticule vertical se cale sur le pas le plus proche et une infobulle donne la valeur de
 * CHAQUE run à ce pas ; mêmes détails au clavier (flèches, Début, Fin, Échap) quand le graphique a le
 * focus. L'infobulle ne garde rien : les valeurs sont aussi dans les listes de l'écran.
 */
export type ChartSeries = { id: string; name: string; slot: number; points: readonly MetricPoint[] };

/**
 * Classes statiques (Tailwind ne voit que des littéraux) : teinte d'une série selon son emplacement,
 * et motif du trait (`dash`, pour `stroke-dasharray` ; `undefined` = plein) qui double la teinte.
 * Les pointillés `0 4` à bouts ronds dessinent des points de 2 px espacés de 4.
 */
const SLOT = [
  { stroke: 'stroke-chart-1', fill: 'fill-chart-1', bg: 'bg-chart-1', dash: undefined },
  { stroke: 'stroke-chart-2', fill: 'fill-chart-2', bg: 'bg-chart-2', dash: '6 4' },
  { stroke: 'stroke-chart-3', fill: 'fill-chart-3', bg: 'bg-chart-3', dash: '0 4' },
] as const;
const slotStyle = (slot: number) => SLOT[slot % SLOT.length]!;

const HEIGHT = 200;
const BAR_ROW = 34;
const BAR_THICKNESS = 16;
const FALLBACK_WIDTH = 480;

/** Largeur réelle du conteneur : le texte et les repères restent nets, sans étirement du SVG. */
function useWidth() {
  const ref = useRef<HTMLDivElement>(null);
  const [width, setWidth] = useState(FALLBACK_WIDTH);
  useEffect(() => {
    const element = ref.current;
    if (!element || typeof ResizeObserver === 'undefined') return;
    const observer = new ResizeObserver(([entry]) => {
      const next = Math.round(entry?.contentRect.width ?? 0);
      if (next > 0) setWidth(next);
    });
    observer.observe(element);
    return () => observer.disconnect();
  }, []);
  return { ref, width };
}

/** Repère d'un run : rond, carré ou losange de 8 px, cerclé de 2 px de la couleur de surface. */
export function SlotMarker({ slot, x, y, size = 8 }: { slot: number; x: number; y: number; size?: number }) {
  const style = slotStyle(slot);
  const half = size / 2;
  const common = {
    className: cn(style.fill, 'stroke-surface-1'),
    strokeWidth: 2,
    paintOrder: 'stroke' as const,
  };
  if (slot % 3 === 1) return <rect x={x - half} y={y - half} width={size} height={size} rx={1} {...common} />;
  if (slot % 3 === 2) {
    const d = half * 1.3;
    return <polygon points={`${x},${y - d} ${x + d},${y} ${x},${y + d} ${x - d},${y}`} {...common} />;
  }
  return <circle cx={x} cy={y} r={half} {...common} />;
}

/** Clé de légende : le trait (courbes) et le repère du run, comme sur le graphique. */
export function SeriesKey({ slot, line = true }: { slot: number; line?: boolean }) {
  return (
    <svg width={line ? 22 : 12} height={12} aria-hidden className="shrink-0 overflow-visible">
      {line && (
        <line
          x1={1}
          x2={21}
          y1={6}
          y2={6}
          className={slotStyle(slot).stroke}
          strokeWidth={2}
          strokeLinecap="round"
          strokeDasharray={slotStyle(slot).dash}
          data-dash={slotStyle(slot).dash ?? 'solid'}
        />
      )}
      <SlotMarker slot={slot} x={line ? 11 : 6} y={6} />
    </svg>
  );
}

export function MetricChart({
  metric,
  series,
  locale,
  testId = 'metric-chart',
}: {
  metric: string;
  series: readonly ChartSeries[];
  locale: string;
  testId?: string;
}) {
  const { t } = useTranslation();
  const withPoints = series.filter((entry) => entry.points.length > 0);
  const bars = withPoints.length > 0 && withPoints.every((entry) => entry.points.length <= 1);
  const single = series.length === 1 ? series[0] : undefined;
  const last = single?.points.at(-1)?.value;

  return (
    <figure
      className="min-w-0 space-y-3 rounded-xl border bg-surface-1 p-4"
      data-testid={testId}
      data-metric={metric}
    >
      <figcaption className="flex items-baseline justify-between gap-3">
        <span className="min-w-0 space-x-2">
          <span className="font-mono text-control text-foreground">{metric}</span>
          <span className="text-2xs text-subtle-foreground">
            {bars ? t('ml.charts.barsCaption') : t('ml.charts.linesCaption')}
          </span>
        </span>
        {single && (
          <span className="font-mono text-body text-foreground tabular-nums">
            {formatMetric(last, locale)}
          </span>
        )}
      </figcaption>
      {series.length >= 2 && (
        <ul className="flex flex-wrap gap-x-4 gap-y-1" aria-label={t('ml.charts.legend')}>
          {series.map((entry) => (
            <li key={entry.id} className="flex items-center gap-1.5 text-2xs text-muted-foreground">
              <SeriesKey slot={entry.slot} line={!bars} />
              <span className="truncate">{entry.name}</span>
            </li>
          ))}
        </ul>
      )}
      {withPoints.length === 0 ? (
        <p className="py-6 text-center text-2xs text-muted-foreground">{t('ml.charts.noPoints')}</p>
      ) : bars ? (
        <BarForm metric={metric} series={series} locale={locale} />
      ) : (
        <LineForm metric={metric} series={series} locale={locale} />
      )}
    </figure>
  );
}

/** Dernière valeur de chaque run, en clair : le résumé lu par un lecteur d'écran. */
const lastValues = (series: readonly ChartSeries[], locale: string) =>
  series.map((entry) => `${entry.name} ${formatMetric(entry.points.at(-1)?.value, locale)}`).join(' ; ');

function LineForm({
  metric,
  series,
  locale,
}: {
  metric: string;
  series: readonly ChartSeries[];
  locale: string;
}) {
  const { t } = useTranslation();
  const { ref, width } = useWidth();
  const [hover, setHover] = useState<number | undefined>(undefined);

  const steps = useMemo(
    () =>
      [...new Set(series.flatMap((entry) => entry.points.map((point) => point.step)))].sort((a, b) => a - b),
    [series],
  );
  const values = series.flatMap((entry) => entry.points.map((point) => point.value));
  const ticks = niceTicks(Math.min(...values), Math.max(...values), 4);
  const yMin = ticks[0] ?? 0;
  const yMax = ticks.at(-1) ?? 1;

  const labelled = series.length >= 2;
  const margin = { top: 8, right: labelled ? 112 : 16, bottom: 24, left: 56 };
  const plotWidth = Math.max(40, width - margin.left - margin.right);
  const plotHeight = HEIGHT - margin.top - margin.bottom;
  const xMin = steps[0] ?? 0;
  const xMax = steps.at(-1) ?? 0;
  const x = (step: number) =>
    margin.left + (xMax === xMin ? plotWidth / 2 : ((step - xMin) / (xMax - xMin)) * plotWidth);
  const y = (value: number) =>
    margin.top +
    plotHeight -
    (yMax === yMin ? plotHeight / 2 : ((value - yMin) / (yMax - yMin)) * plotHeight);

  // Libellés directs en bout de courbe : seulement s'ils ne se chevauchent pas (sinon la légende suffit).
  const ends = series
    .map((entry) => ({ entry, point: entry.points.at(-1) }))
    .filter((end): end is { entry: ChartSeries; point: MetricPoint } => end.point !== undefined);
  const endYs = ends.map((end) => y(end.point.value)).sort((a, b) => a - b);
  const directLabels =
    labelled && endYs.every((value, index) => index === 0 || value - endYs[index - 1]! >= 13);

  const hoveredStep = hover === undefined ? undefined : steps[hover];
  const nearest = (clientX: number, rect: DOMRect) => {
    const localX = ((clientX - rect.left) / rect.width) * width;
    let best = 0;
    steps.forEach((step, index) => {
      if (Math.abs(x(step) - localX) < Math.abs(x(steps[best]!) - localX)) best = index;
    });
    return best;
  };
  const onPointerMove = (event: PointerEvent<SVGRectElement>) => {
    const svg = event.currentTarget.ownerSVGElement;
    if (svg) setHover(nearest(event.clientX, svg.getBoundingClientRect()));
  };
  const onKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    const lastIndex = steps.length - 1;
    const current = hover ?? lastIndex;
    const next =
      event.key === 'ArrowLeft'
        ? Math.max(0, current - 1)
        : event.key === 'ArrowRight'
          ? Math.min(lastIndex, current + 1)
          : event.key === 'Home'
            ? 0
            : event.key === 'End'
              ? lastIndex
              : undefined;
    if (event.key === 'Escape') setHover(undefined);
    if (next === undefined) return;
    event.preventDefault();
    setHover(next);
  };

  const tooltipLeft = hoveredStep === undefined ? 0 : x(hoveredStep);
  const flip = tooltipLeft > width / 2;
  // Au clavier, le réticule est un curseur (`slider`) : sa valeur est le pas, son texte les valeurs
  // de chaque run à ce pas — ce que l'infobulle montre à la souris.
  const cursorStep = hoveredStep ?? xMax;
  const cursorText = [
    t('ml.charts.step', { step: formatNumber(cursorStep, locale) }),
    ...series.map((entry) => {
      const point = entry.points.find((candidate) => candidate.step === cursorStep);
      return `${entry.name} ${point ? formatMetric(point.value, locale) : '—'}`;
    }),
  ].join(' ; ');

  return (
    <div
      ref={ref}
      role="slider"
      tabIndex={0}
      aria-label={t('ml.charts.summary', { metric, values: lastValues(series, locale) })}
      aria-orientation="horizontal"
      aria-valuemin={xMin}
      aria-valuemax={xMax}
      aria-valuenow={cursorStep}
      aria-valuetext={cursorText}
      className="relative rounded-lg outline-none focus-visible:ring-[3px] focus-visible:ring-ring/50"
      onKeyDown={onKeyDown}
      onFocus={() => setHover((current) => current ?? steps.length - 1)}
      onBlur={() => setHover(undefined)}
      data-testid="metric-chart-plot"
    >
      <svg width={width} height={HEIGHT} className="block overflow-visible" aria-hidden>
        {ticks.map((tick) => (
          <g key={tick}>
            <line
              x1={margin.left}
              x2={margin.left + plotWidth}
              y1={y(tick)}
              y2={y(tick)}
              className="stroke-border"
              strokeWidth={1}
              shapeRendering="crispEdges"
            />
            <text
              x={margin.left - 8}
              y={y(tick)}
              dy="0.32em"
              textAnchor="end"
              className="fill-muted-foreground text-2xs tabular-nums"
            >
              {formatMetric(tick, locale)}
            </text>
          </g>
        ))}
        {[xMin, xMax]
          .filter((step, index, all) => all.indexOf(step) === index)
          .map((step) => (
            <text
              key={step}
              x={x(step)}
              y={HEIGHT - 6}
              textAnchor={
                step === xMin && xMin !== xMax ? 'start' : step === xMax && xMin !== xMax ? 'end' : 'middle'
              }
              className="fill-muted-foreground text-2xs tabular-nums"
            >
              {t('ml.charts.step', { step: formatNumber(step, locale) })}
            </text>
          ))}
        {series.map((entry) =>
          entry.points.length > 1 ? (
            <path
              key={entry.id}
              d={entry.points
                .map(
                  (point, index) =>
                    `${index === 0 ? 'M' : 'L'}${x(point.step).toFixed(1)},${y(point.value).toFixed(1)}`,
                )
                .join(' ')}
              fill="none"
              className={slotStyle(entry.slot).stroke}
              strokeWidth={2}
              strokeLinejoin="round"
              strokeLinecap="round"
              strokeDasharray={slotStyle(entry.slot).dash}
              data-dash={slotStyle(entry.slot).dash ?? 'solid'}
              data-testid="metric-chart-line"
            />
          ) : null,
        )}
        {ends.map(({ entry, point }) => (
          <SlotMarker key={entry.id} slot={entry.slot} x={x(point.step)} y={y(point.value)} />
        ))}
        {directLabels &&
          ends.map(({ entry, point }) => (
            <text
              key={entry.id}
              x={x(point.step) + 10}
              y={y(point.value)}
              dy="0.32em"
              className="fill-muted-foreground text-2xs"
            >
              {entry.name.length > 16 ? `${entry.name.slice(0, 15)}…` : entry.name}
            </text>
          ))}
        {hoveredStep !== undefined && (
          <g>
            <line
              x1={x(hoveredStep)}
              x2={x(hoveredStep)}
              y1={margin.top}
              y2={margin.top + plotHeight}
              className="stroke-muted-foreground"
              strokeOpacity={0.6}
              strokeWidth={1}
              shapeRendering="crispEdges"
            />
            {series.map((entry) => {
              const point = entry.points.find((candidate) => candidate.step === hoveredStep);
              return point ? (
                <SlotMarker key={entry.id} slot={entry.slot} x={x(point.step)} y={y(point.value)} size={10} />
              ) : null;
            })}
          </g>
        )}
        <rect
          x={margin.left}
          y={margin.top}
          width={plotWidth}
          height={plotHeight}
          fill="transparent"
          onPointerMove={onPointerMove}
          onPointerLeave={() => setHover(undefined)}
        />
      </svg>
      {hoveredStep !== undefined && (
        <div
          className="pointer-events-none absolute z-10 min-w-36 space-y-1 rounded-lg border bg-popover px-2.5 py-2 shadow-md"
          style={{
            top: margin.top,
            ...(flip ? { right: width - tooltipLeft + 10 } : { left: tooltipLeft + 10 }),
          }}
          data-testid="metric-chart-tooltip"
        >
          <p className="text-2xs text-subtle-foreground">
            {t('ml.charts.step', { step: formatNumber(hoveredStep, locale) })}
          </p>
          {series.map((entry) => {
            const point = entry.points.find((candidate) => candidate.step === hoveredStep);
            return (
              <p key={entry.id} className="flex items-center gap-2 text-2xs">
                <SeriesKey slot={entry.slot} />
                <span className="font-mono font-medium text-foreground tabular-nums">
                  {point ? formatMetric(point.value, locale) : '—'}
                </span>
                <span className="truncate text-muted-foreground">{entry.name}</span>
              </p>
            );
          })}
        </div>
      )}
    </div>
  );
}

/** Chemin d'une barre : 4 px arrondis au bout des données, carrée sur la ligne de base. */
function barPath(x0: number, x1: number, top: number, height: number): string {
  const direction = x1 >= x0 ? 1 : -1;
  const length = Math.abs(x1 - x0);
  const r = Math.min(4, length / 2, height / 2);
  const tip = x1 - direction * r;
  return [
    `M${x0},${top}`,
    `H${tip}`,
    `Q${x1},${top} ${x1},${top + r}`,
    `V${top + height - r}`,
    `Q${x1},${top + height} ${tip},${top + height}`,
    `H${x0}`,
    'Z',
  ].join(' ');
}

function BarForm({
  metric,
  series,
  locale,
}: {
  metric: string;
  series: readonly ChartSeries[];
  locale: string;
}) {
  const { t } = useTranslation();
  const { ref, width } = useWidth();
  const rows = series.map((entry) => ({ entry, value: entry.points.at(-1)?.value }));
  const values = rows.flatMap((row) => (row.value === undefined ? [] : [row.value]));
  const ticks = niceTicks(Math.min(0, ...values), Math.max(0, ...values), 4);
  const low = ticks[0] ?? 0;
  const high = ticks.at(-1) ?? 1;
  const margin = { top: 4, right: 64, bottom: 22, left: 132 };
  const plotWidth = Math.max(40, width - margin.left - margin.right);
  const height = margin.top + rows.length * BAR_ROW + margin.bottom;
  const x = (value: number) => margin.left + ((value - low) / (high - low || 1)) * plotWidth;

  return (
    <div ref={ref} data-testid="metric-chart-bars">
      <svg
        width={width}
        height={height}
        className="block overflow-visible"
        role="img"
        aria-label={t('ml.charts.summary', { metric, values: lastValues(series, locale) })}
      >
        {ticks.map((tick) => (
          <g key={tick}>
            <line
              x1={x(tick)}
              x2={x(tick)}
              y1={margin.top}
              y2={height - margin.bottom}
              className="stroke-border"
              strokeWidth={1}
              shapeRendering="crispEdges"
            />
            <text
              x={x(tick)}
              y={height - 6}
              textAnchor="middle"
              className="fill-muted-foreground text-2xs tabular-nums"
            >
              {formatMetric(tick, locale)}
            </text>
          </g>
        ))}
        {rows.map(({ entry, value }, index) => {
          const top = margin.top + index * BAR_ROW + (BAR_ROW - BAR_THICKNESS) / 2;
          const middle = top + BAR_THICKNESS / 2;
          return (
            <g key={entry.id}>
              <SlotMarker slot={entry.slot} x={8} y={middle} />
              <text x={20} y={middle} dy="0.32em" className="fill-muted-foreground text-2xs">
                {entry.name.length > 17 ? `${entry.name.slice(0, 16)}…` : entry.name}
              </text>
              {value !== undefined && (
                <>
                  <path
                    d={barPath(x(0), x(value), top, BAR_THICKNESS)}
                    className={slotStyle(entry.slot).fill}
                  >
                    <title>{`${entry.name} · ${formatMetric(value, locale)}`}</title>
                  </path>
                  <text
                    x={x(value) + (value >= 0 ? 6 : -6)}
                    y={middle}
                    dy="0.32em"
                    textAnchor={value >= 0 ? 'start' : 'end'}
                    className="fill-foreground font-mono text-2xs tabular-nums"
                  >
                    {formatMetric(value, locale)}
                  </text>
                </>
              )}
            </g>
          );
        })}
      </svg>
    </div>
  );
}
