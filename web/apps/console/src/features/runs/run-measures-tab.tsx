// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { formatNumber } from '@/lib/format';
import { dimensionsLabel, runMeasuresQuery, type RunMeasure } from './run-measures-api';
import { RunMeasuresCharts } from './run-measures-charts';

/** Unités connues (ADR 0111) → clé i18n. Une unité inconnue s'affiche telle quelle. */
const UNIT_KEYS = {
  count: 'run.measures.units.count',
  rows: 'run.measures.units.rows',
  bytes: 'run.measures.units.bytes',
  seconds: 'run.measures.units.seconds',
  milliseconds: 'run.measures.units.milliseconds',
  percent: 'run.measures.units.percent',
  ratio: 'run.measures.units.ratio',
  core_hours: 'run.measures.units.core_hours',
  gib_hours: 'run.measures.units.gib_hours',
} as const;

export function useUnitLabel(): (unit: string | undefined) => string {
  const { t } = useTranslation();
  return (unit) => {
    if (!unit) return '—';
    const key = (UNIT_KEYS as Record<string, (typeof UNIT_KEYS)[keyof typeof UNIT_KEYS]>)[unit];
    return key ? t(key) : unit;
  };
}

const rowKeyOf = (measure: RunMeasure) => `${measure.name ?? ''}|${dimensionsLabel(measure.dimensions)}`;

/**
 * Section « Métriques déclarées » du run (ADR 0111) : `GET …/runs/{id}/measures`. Les mesures posées par la
 * plateforme (`run.*`) et celles que le run a déclarées (une ligne `GRAAL_RUN_METRICS`) : nom, dimensions,
 * valeur, unité. Un run sans mesure répond 200 avec une liste vide : état vide, pas une erreur.
 */
export function RunMeasuresTab({
  tenantId,
  jobId,
  runId,
}: {
  tenantId: string;
  jobId: string;
  runId: string;
}) {
  const { t, i18n } = useTranslation();
  const unitLabel = useUnitLabel();
  const measures = useQuery(runMeasuresQuery(tenantId, jobId, runId));

  const columns: ListColumn<RunMeasure>[] = [
    {
      id: 'name',
      header: t('run.measures.columns.name'),
      sortValue: (item) => item.name ?? '',
      cell: (item) => <span className="font-mono text-xs break-all">{item.name ?? '—'}</span>,
    },
    {
      id: 'dimensions',
      header: t('run.measures.columns.dimensions'),
      sortValue: (item) => dimensionsLabel(item.dimensions),
      cell: (item) => (
        <span className="font-mono text-xs text-muted-foreground">
          {dimensionsLabel(item.dimensions) || '—'}
        </span>
      ),
    },
    {
      id: 'value',
      header: t('run.measures.columns.value'),
      align: 'end',
      sortValue: (item) => item.value ?? 0,
      cell: (item) => (
        <span className="font-mono text-xs tabular-nums">
          {typeof item.value === 'number' ? formatNumber(item.value, i18n.language) : '—'}
        </span>
      ),
    },
    {
      id: 'unit',
      header: t('run.measures.columns.unit'),
      sortValue: (item) => item.unit ?? '',
      cell: (item) => <span className="text-muted-foreground">{unitLabel(item.unit)}</span>,
    },
  ];

  const list = measures.data?.measures ?? [];
  return (
    <div className="space-y-2">
      {/* Graphes au-dessus du tableau (retour de Vincent, 2026-11-06) ; le tableau reste la vue complète. */}
      {list.length > 0 && <RunMeasuresCharts measures={list} unitLabel={unitLabel} />}
      <ResourceListPage<RunMeasure>
        title={t('run.measures.title')}
        description={t('run.measures.description')}
        state={{
          isPending: measures.isPending,
          error: measures.error,
          data: asPage(measures.data?.measures ?? (measures.isSuccess ? [] : undefined)),
        }}
        columns={columns}
        rowKey={rowKeyOf}
        search={{
          placeholder: t('run.measures.search'),
          text: (item) => `${item.name ?? ''} ${dimensionsLabel(item.dimensions)}`,
        }}
        defaultSort={{ columnId: 'name', direction: 'asc' }}
        pagination={{ mode: 'client', size: 25 }}
        empty={{ title: t('run.measures.empty'), description: t('run.measures.emptyHelp') }}
        testId="run-measures"
      />
    </div>
  );
}
