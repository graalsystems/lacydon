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

/** Points d'une série, au format du graphique, du plus ancien au plus récent. */
export function toChartPoints(points: RunMeasurePoint[] | undefined): MetricPoint[] {
  return (points ?? [])
    .filter(
      (point): point is { at: string; value: number; run_id?: string } =>
        typeof point.at === 'string' && typeof point.value === 'number',
    )
    .sort((a, b) => a.at.localeCompare(b.at));
}

/**
 * Les noms connus, ceux que le RUN déclare d'abord (`dlt.rows_loaded`, `dbt.nodes`…), ceux de la plateforme
 * (`run.*`) ensuite (retour de Vincent du 2026-11-06 : la courbe s'ouvrait sur `run.cpu_core_hours`).
 */
const orderedMeasureNames = (names: RunMeasureName[] | undefined): RunMeasureName[] =>
  (names ?? [])
    .filter((item): item is RunMeasureName & { name: string } => Boolean(item.name))
    .sort((a, b) => byDeclaredFirst(a.name, b.name));

/**
 * La mesure tracée d'office : une mesure DÉCLARÉE en lignes (`dlt.rows_loaded`, `dbt.rows_affected`…) d'abord — c'est
 * l'évolution que l'on vient chercher —, puis toute mesure déclarée, puis celles de la plateforme (`run.*`). Les noms
 * arrivent triés : sans cette règle, `dlt.failed_jobs` passait devant `dlt.rows_loaded`.
 */
export function defaultMeasure(list: { name?: string; unit?: string }[]): string | undefined {
  const named = list.filter(
    (item): item is { name: string; unit?: string } => typeof item.name === 'string' && item.name !== '',
  );
  const declared = named.filter((item) => !item.name.startsWith('run.'));
  return (declared.find((item) => item.unit === 'rows') ?? declared[0] ?? named[0])?.name;
}

/** Sélecteur de mesure d'un job (noms connus, `GET /jobs/{id}/measures`). `undefined` = aucune. */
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
 * Courbe sur 30 jours d'une mesure choisie d'un job (ADR 0111) : un point par run, du plus ancien au plus
 * récent, chaque point marqué (un seul run ne trace sinon qu'une ligne plate sans repère). Une mesure à
 * dimension (`dlt.rows_loaded` par table) arrive déjà agrégée par graal-api, un point par run : SOMME des
 * dimensions pour une unité additive (`rows`, `count`, `bytes`, `seconds`…), moyenne sinon
 * (`R2dbcRunRetentionRepositoryAdapterImpl#findMeasureSeries`). Aucune mesure connue : la section n'existe pas (un job qui n'émet rien n'a rien à montrer).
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
