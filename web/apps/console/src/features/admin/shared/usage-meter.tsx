// SPDX-License-Identifier: Apache-2.0
import { AlertTriangleIcon } from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { formatNumber } from '@/lib/format';
import { cn } from '@/lib/utils';
import { meterLevel, type MeterLevel } from './meter-model';

/**
 * Jauge « consommé / limite » (quota, capacité). Méthode de la skill `dataviz` : un **meter**, le
 * remplissage porte la gravité (information → alerte → danger) sur une piste d'un pas plus clair
 * de la MÊME teinte ; la gravité n'est jamais portée par la couleur seule — valeur, pourcentage et,
 * au-delà du seuil, une icône et un libellé.
 */
const TRACK: Record<MeterLevel, string> = {
  normal: 'bg-info-subtle',
  warning: 'bg-warning-subtle',
  danger: 'bg-danger-subtle',
};
const FILL: Record<MeterLevel, string> = { normal: 'bg-info', warning: 'bg-warning', danger: 'bg-danger' };

export function UsageMeter({
  current,
  limit,
  label,
  unit,
  testId,
}: {
  current: number;
  limit: number;
  /** Nom accessible de la jauge, déjà traduit. */
  label: string;
  unit?: string;
  testId?: string;
}) {
  const { t, i18n } = useTranslation();
  const level = meterLevel(current, limit);
  const percent = limit > 0 ? Math.min(100, Math.round((current / limit) * 100)) : 0;
  const suffix = unit ? ` ${unit}` : '';
  return (
    <div className="min-w-40 space-y-1" data-testid={testId} data-level={level}>
      <div className="flex items-baseline justify-between gap-3 text-2xs">
        <span className="font-mono text-foreground tabular-nums">
          {formatNumber(current, i18n.language)}
          {suffix} / {formatNumber(limit, i18n.language)}
          {suffix}
        </span>
        <span className="inline-flex items-center gap-1 text-muted-foreground tabular-nums">
          {level !== 'normal' && <AlertTriangleIcon className="size-3" aria-hidden />}
          {level === 'normal' ? `${percent} %` : t(`admin.meter.${level}`, { percent })}
        </span>
      </div>
      <div
        role="meter"
        aria-label={label}
        aria-valuemin={0}
        aria-valuemax={limit}
        aria-valuenow={current}
        aria-valuetext={t('admin.meter.valueText', { current, limit, percent })}
        className={cn('h-1.5 w-full overflow-hidden rounded-full', TRACK[level])}
      >
        <div className={cn('h-full rounded-full', FILL[level])} style={{ width: `${percent}%` }} />
      </div>
    </div>
  );
}
