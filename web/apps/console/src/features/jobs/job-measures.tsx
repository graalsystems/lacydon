// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Select, SelectContent, SelectItem, SelectTrigger, SelectValue } from '@/components/ui/select';
import { MetricChart, type MetricPoint } from '@/features/runs/metric-chart';
import {
  jobMeasureNamesQuery,
  jobMeasureSeriesQuery,
  thirtyDaysAgo,
  type RunMeasureName,
  type RunMeasurePoint,
} from '@/features/runs/run-measures-api';
import { byDeclaredFirst } from '@/features/runs/run-measures-model';
import { useUnitLabel } from '@/features/runs/run-measures-tab';

/** Points of a series, in the chart format, oldest to newest. */
export function toChartPoints(points: RunMeasurePoint[] | undefined): MetricPoint[] {
  return (points ?? [])
    .filter(
      (point): point is { at: string; value: number; run_id?: string } =>
        typeof point.at === 'string' && typeof point.value === 'number',
    )
    .sort((a, b) => a.at.localeCompare(b.at));
}

/**
 * The known names, those the RUN declares first (`dlt.rows_loaded`, `dbt.nodes`…), the platform's
 * (`run.*`) next (Vincent's feedback of 2026-11-06: the curve opened on `run.cpu_core_hours`).
 */
const orderedMeasureNames = (names: RunMeasureName[] | undefined): RunMeasureName[] =>
  (names ?? [])
    .filter((item): item is RunMeasureName & { name: string } => Boolean(item.name))
    .sort((a, b) => byDeclaredFirst(a.name, b.name));

/**
 * The measure plotted by default: a DECLARED measure in rows (`dlt.rows_loaded`, `dbt.rows_affected`…) first — it is
 * the trend one comes looking for —, then any declared measure, then the platform's (`run.*`). The names
 * arrive sorted: without this rule, `dlt.failed_jobs` came before `dlt.rows_loaded`.
 */
export function defaultMeasure(list: { name?: string; unit?: string }[]): string | undefined {
  const named = list.filter(
    (item): item is { name: string; unit?: string } => typeof item.name === 'string' && item.name !== '',
  );
  const declared = named.filter((item) => !item.name.startsWith('run.'));
  return (declared.find((item) => item.unit === 'rows') ?? declared[0] ?? named[0])?.name;
}

/** Measure selector of a job (known names, `GET /jobs/{id}/measures`). `undefined` = none. */
export function MeasureSelect({
  tenantId,
  jobId,
  value,
  onChange,
  none,
  label,
  testId,
}: {
  tenantId: string;
  jobId: string;
  value: string | undefined;
  onChange: (name: string | undefined) => void;
  none?: string;
  label: string;
  testId: string;
}) {
  const names = useQuery(jobMeasureNamesQuery(tenantId, jobId));
  const NONE = '__none__';
  const list = orderedMeasureNames(names.data?.names);
  return (
    <Select value={value ?? NONE} onValueChange={(next) => onChange(next === NONE ? undefined : next)}>
      <SelectTrigger size="sm" className="h-8 min-w-48" aria-label={label} data-testid={testId}>
        <SelectValue />
      </SelectTrigger>
      <SelectContent>
        {none !== undefined && <SelectItem value={NONE}>{none}</SelectItem>}
        {list.map((item) =>
          item.name ? (
            <SelectItem key={item.name} value={item.name}>
              {item.name}
            </SelectItem>
          ) : null,
        )}
      </SelectContent>
    </Select>
  );
}

/**
 * 30-day curve of a chosen measure of a job (ADR 0111): one point per run, oldest to
 * newest, each point marked (a single run otherwise only draws a flat line without a reference). A measure with
 * a dimension (`dlt.rows_loaded` per table) arrives already aggregated by graal-api, one point per run: SUM of the
 * dimensions for an additive unit (`rows`, `count`, `bytes`, `seconds`…), average otherwise
 * (`R2dbcRunRetentionRepositoryAdapterImpl#findMeasureSeries`). No known measure: the section does not exist
 * (a job that emits nothing has nothing to show).
 */
export function JobMeasureCurve({ tenantId, jobId }: { tenantId: string; jobId: string }) {
  const { t, i18n } = useTranslation();
  const unitLabel = useUnitLabel();
  const names = useQuery(jobMeasureNamesQuery(tenantId, jobId));
  const [chosen, setChosen] = useState<string | undefined>(undefined);
  const list = orderedMeasureNames(names.data?.names);
  const name = chosen ?? defaultMeasure(list);
  const from = thirtyDaysAgo(new Date());
  const series = useQuery(jobMeasureSeriesQuery(tenantId, jobId, name, from));
  if (list.length === 0) return null;
  const unit = series.data?.unit ?? list.find((item) => item.name === name)?.unit;

  return (
    <section className="space-y-3" data-testid="job-measure-curve">
      <div className="flex flex-wrap items-center justify-between gap-3">
        <h3 className="text-caption text-muted-foreground uppercase">{t('jobs.measures.title')}</h3>
        <MeasureSelect
          tenantId={tenantId}
          jobId={jobId}
          value={name}
          onChange={setChosen}
          label={t('jobs.measures.choose')}
          testId="job-measure-select"
        />
      </div>
      <MetricChart
        label={`${name ?? ''} · ${unitLabel(unit)} · ${t('jobs.measures.window')}`}
        points={toChartPoints(series.data?.points)}
        locale={i18n.language}
      />
    </section>
  );
}
