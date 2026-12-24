// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useTranslation } from 'react-i18next';
import { asPage, ResourceListPage, type ListColumn } from '@/components/patterns';
import { formatNumber } from '@/lib/format';
import { dimensionsLabel, runMeasuresQuery, type RunMeasure } from './run-measures-api';
import { RunMeasuresCharts } from './run-measures-charts';

/** Known units (ADR 0111) → i18n key. An unknown unit is shown as is. */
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
 * "Declared metrics" section of the run (ADR 0111): `GET …/runs/{id}/measures`. The measures set by the
 * platform (`run.*`) and those the run declared (a `GRAAL_RUN_METRICS` line): name, dimensions,
 * value, unit. A run without measures answers 200 with an empty list: empty state, not an error.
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
      {/* Charts above the table (feedback from Vincent, 2026-11-06); the table remains the complete view. */}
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
