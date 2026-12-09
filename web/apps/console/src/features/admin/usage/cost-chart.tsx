// SPDX-License-Identifier: Apache-2.0
import { useState, type KeyboardEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { cn } from '@/lib/utils';
import { formatMoney, type CostBucket } from './usage-model';

/**
 * Coût par jour (ou par semaine) — colonnes, UNE série (méthode de la skill `dataviz`) : magnitude
 * dans le temps, une teinte (`--color-chart-1`), pas de légende (le titre nomme la série ; la couleur
 * ne distingue rien, WCAG 1.4.1 n'a pas d'objet), colonnes
 * de 24 px au plus à bout arrondi, séparées par un vide de 2 px, grille réduite à la ligne de base.
 *
 * Survol ET clavier : la colonne survolée (ou choisie aux flèches quand le graphique a le focus) se
 * détache et l'infobulle donne sa date et son montant. L'infobulle ne garde rien : le tableau
 * (« Voir les valeurs ») porte chaque valeur sans survol.
 */
export function CostChart({
  buckets,
  unit,
  currency,
  testId = 'cost-chart',
}: {
  buckets: readonly CostBucket[];
  unit: 'day' | 'week';
  currency: string;
  testId?: string;
}) {
  const { t, i18n } = useTranslation();
  const locale = i18n.language;
  const [active, setActive] = useState<number | undefined>();
  const max = Math.max(0, ...buckets.map((bucket) => bucket.value));
  const date = new Intl.DateTimeFormat(locale, { day: 'numeric', month: 'short' });
  const label = (bucket: CostBucket) =>
    unit === 'week'
      ? t('admin.usage.chart.week', { date: date.format(new Date(bucket.start)) })
      : date.format(new Date(bucket.start));
  const current = active === undefined ? undefined : buckets[active];

  const onKeyDown = (event: KeyboardEvent<HTMLDivElement>) => {
    if (buckets.length === 0) return;
    const last = buckets.length - 1;
    const moves: Record<string, number | undefined> = {
      ArrowRight: Math.min(last, (active ?? -1) + 1),
      ArrowLeft: Math.max(0, (active ?? last + 1) - 1),
      Home: 0,
      End: last,
      Escape: undefined,
    };
    if (!(event.key in moves)) return;
    event.preventDefault();
    setActive(moves[event.key]);
  };

  if (buckets.length === 0)
    return <p className="py-6 text-center text-2xs text-muted-foreground">{t('admin.usage.chart.empty')}</p>;

  return (
    <figure className="space-y-2" data-testid={testId}>
      <figcaption className="flex items-baseline justify-between gap-3 text-2xs text-muted-foreground">
        <span>{unit === 'week' ? t('admin.usage.chart.perWeek') : t('admin.usage.chart.perDay')}</span>
        <span className="tabular-nums">
          {t('admin.usage.chart.max', { value: formatMoney(max, currency, locale) })}
        </span>
      </figcaption>
      {/* Un curseur au clavier (comme le réticule de `metric-chart.tsx`) : la valeur est la période. */}
      <div
        role="slider"
        tabIndex={0}
        aria-label={t('admin.usage.chart.label', { count: buckets.length })}
        aria-describedby={`${testId}-readout`}
        aria-valuemin={1}
        aria-valuemax={buckets.length}
        aria-valuenow={(active ?? buckets.length - 1) + 1}
        aria-valuetext={(() => {
          const bucket = buckets[active ?? buckets.length - 1]!;
          return `${label(bucket)} : ${formatMoney(bucket.value, currency, locale)}`;
        })()}
        className="relative rounded-md outline-none focus-visible:ring-2 focus-visible:ring-ring"
        onKeyDown={onKeyDown}
        onBlur={() => setActive(undefined)}
        onPointerLeave={() => setActive(undefined)}
      >
        <div className="flex h-36 items-end gap-0.5 border-b border-border">
          {buckets.map((bucket, index) => (
            <div
              key={bucket.start}
              className="flex h-full min-w-0 flex-1 items-end justify-center"
              onPointerEnter={() => setActive(index)}
              data-testid={`${testId}-bar`}
            >
              <div
                aria-hidden
                className={cn(
                  'w-full max-w-6 rounded-t bg-chart-1 transition-opacity',
                  active !== undefined && active !== index && 'opacity-45',
                )}
                style={{ height: `${max > 0 ? Math.max(2, (bucket.value / max) * 100) : 0}%` }}
              />
            </div>
          ))}
        </div>
        {current && active !== undefined && (
          <div
            role="status"
            className="pointer-events-none absolute top-0 z-10 rounded-md border bg-popover px-2 py-1 text-2xs whitespace-nowrap shadow-sm"
            style={{
              left: `${((active + 0.5) / buckets.length) * 100}%`,
              transform: active > buckets.length / 2 ? 'translateX(-100%)' : undefined,
            }}
          >
            <span className="block font-medium text-foreground tabular-nums">
              {formatMoney(current.value, currency, locale)}
            </span>
            <span className="block text-muted-foreground">{label(current)}</span>
          </div>
        )}
      </div>
      <div className="flex justify-between text-2xs text-subtle-foreground tabular-nums">
        <span>{label(buckets[0]!)}</span>
        <span>{label(buckets[buckets.length - 1]!)}</span>
      </div>
      <p id={`${testId}-readout`} className="sr-only">
        {t('admin.usage.chart.hint')}
      </p>
      <details className="text-2xs text-muted-foreground">
        <summary className="cursor-pointer select-none">{t('admin.usage.chart.table')}</summary>
        {/* Liste de définitions, pas un tableau à la main (patterns, §2) : chaque période et son coût. */}
        <dl
          className="mt-2 grid max-w-md grid-cols-[1fr_auto] gap-x-6 gap-y-1 tabular-nums"
          data-testid={`${testId}-table`}
        >
          {buckets.map((bucket) => (
            <div key={bucket.start} className="contents">
              <dt>{label(bucket)}</dt>
              <dd className="text-right text-foreground">{formatMoney(bucket.value, currency, locale)}</dd>
            </div>
          ))}
        </dl>
      </details>
    </figure>
  );
}
