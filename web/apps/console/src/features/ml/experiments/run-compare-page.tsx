// SPDX-License-Identifier: Apache-2.0
import { useQueries, useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { ArrowLeftIcon } from 'lucide-react';
import { useMemo } from 'react';
import { useTranslation } from 'react-i18next';
import {
  asPage,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceListPage,
  ResourceState,
  StatusBadge,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { ToggleGroup, ToggleGroupItem } from '@/components/ui/toggle-group';
import { MetricChart, SeriesKey, type ChartSeries } from '../metric-chart';
import {
  bestIndex,
  experimentRunStatus,
  formatMetric,
  groupByKey,
  lastPoint,
  metricDirection,
  paramValue,
  toMetricPoints,
  type MetricPoint,
} from '../metrics';
import {
  applyToggle,
  defaultSelection,
  MAX_COMPARED,
  parseSelection,
  selectedIds,
  serializeSelection,
  slotOf,
  type RunSelection,
} from './compare-selection';
import {
  experimentQuery,
  experimentRunsQuery,
  runMetricsQuery,
  runParamsQuery,
  type ContractExperimentRun,
} from './experiment-api';

/**
 * Comparaison de runs d'une expérience — le « moment wow » de l'acte 6 (`scenario-demo-v0.md` :
 * « deux runs, les métriques comparées côte à côte, sans rien installer »). Écart volontaire au
 * legacy, qui n'avait pas d'écran de comparaison (brief `experience-run-detail.md`).
 *
 * Trois runs au plus, choisis dans l'URL (`?runs=`, voir `compare-selection.ts`). De haut en bas :
 * la dernière valeur de chaque métrique, le meilleur run marqué quand le sens de la métrique est
 * connu ; les courbes, une par métrique ; les paramètres, filtrables sur leurs différences. Chaque
 * run coûte deux requêtes (`getExperimentRunMetrics`, `getExperimentRunParams`) : le contrat n'a pas
 * de recherche de runs (`runs/search` de MLflow — revue DM-09), et `getExperimentById` ne dit pas de
 * quel run vient un point.
 */
type RunData = {
  run: ContractExperimentRun & { id: string };
  slot: number;
  metrics: Map<string, MetricPoint[]>;
  params: Map<string, string>;
};

type MetricRow = { key: string; values: (number | undefined)[]; best: number | undefined };
type ParamRow = { key: string; values: string[]; differs: boolean };

export function RunComparePage({
  tenantId,
  projectId,
  experimentId,
  runsParam,
  onSelectionChange,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
  /** `?runs=` de l'URL ; absent = les runs les plus récents (au plus trois), `''` = aucun. */
  runsParam: string | undefined;
  onSelectionChange: (runs: string) => void;
}) {
  const { t, i18n } = useTranslation();
  const experiment = useQuery(experimentQuery(tenantId, projectId, experimentId));
  const runs = useQuery(experimentRunsQuery(tenantId, projectId, experimentId));
  const known = useMemo(
    () =>
      (runs.data?.items ?? []).filter((run): run is ContractExperimentRun & { id: string } =>
        Boolean(run.id),
      ),
    [runs.data],
  );
  const selection: RunSelection = useMemo(
    () => (runsParam === undefined ? defaultSelection(known) : parseSelection(runsParam)),
    [runsParam, known],
  );
  const ids = selectedIds(selection).filter((id) => known.some((run) => run.id === id));

  const metrics = useQueries({
    queries: ids.map((id) => ({ ...runMetricsQuery(tenantId, projectId, experimentId, id) })),
  });
  const params = useQueries({
    queries: ids.map((id) => ({ ...runParamsQuery(tenantId, projectId, experimentId, id) })),
  });
  const pending = metrics.some((query) => query.isPending) || params.some((query) => query.isPending);
  const failure = [...metrics, ...params].find((query) => query.error)?.error;

  const compared: RunData[] = ids.map((id, index) => ({
    run: known.find((run) => run.id === id)!,
    slot: slotOf(selection, id) ?? index,
    metrics: groupByKey(toMetricPoints(metrics[index]?.data)),
    params: new Map((params[index]?.data ?? []).map((param) => [param.key ?? '', paramValue(param.value)])),
  }));

  const metricKeys = [...new Set(compared.flatMap((entry) => [...entry.metrics.keys()]))].sort((a, b) =>
    a.localeCompare(b),
  );
  const metricRows: MetricRow[] = metricKeys.map((key) => {
    const values = compared.map((entry) => lastPoint(entry.metrics.get(key) ?? [])?.value);
    return { key, values, best: bestIndex(values, metricDirection(key)) };
  });
  const paramKeys = [...new Set(compared.flatMap((entry) => [...entry.params.keys()]))]
    .filter((key) => key !== '')
    .sort((a, b) => a.localeCompare(b));
  const paramRows: ParamRow[] = paramKeys.map((key) => {
    const values = compared.map((entry) => entry.params.get(key) ?? '');
    return { key, values, differs: new Set(values).size > 1 };
  });

  const back = (
    <Button variant="ghost" size="sm" asChild>
      <Link
        to="/$tenant/projects/$projectId/experiments/$experimentId"
        params={{ tenant: tenantId, projectId, experimentId }}
        search={{ tab: 'runs' }}
      >
        <ArrowLeftIcon />
        {experiment.data?.name ?? experimentId}
      </Link>
    </Button>
  );

  if (experiment.error) {
    return (
      <div className="px-6 py-5">
        <ResourceState
          kind={classifyError(experiment.error)}
          detail={errorDetail(experiment.error)}
          error={experiment.error}
          action={back}
        />
      </div>
    );
  }

  const metricColumns: ListColumn<MetricRow>[] = [
    {
      id: 'key',
      header: t('ml.compare.metrics.columns.key'),
      sortValue: (row) => row.key,
      cell: (row) => {
        const direction = metricDirection(row.key);
        return (
          <span className="space-x-2">
            <span className="font-mono text-xs">{row.key}</span>
            {direction && (
              <span className="text-2xs text-subtle-foreground">
                {t(`ml.compare.direction.${direction}`)}
              </span>
            )}
          </span>
        );
      },
    },
    ...compared.map((entry, index): ListColumn<MetricRow> => ({
      id: `run-${entry.run.id}`,
      header: entry.run.name ?? entry.run.id,
      align: 'end',
      sortValue: (row) => row.values[index] ?? null,
      cell: (row) => (
        <span
          className="inline-flex items-center justify-end gap-2"
          data-best={row.best === index || undefined}
        >
          {row.best === index && (
            <Badge variant="success" data-testid="compare-best">
              {t('ml.compare.best')}
            </Badge>
          )}
          <span
            className={
              row.best === index
                ? 'font-mono text-xs font-semibold text-foreground tabular-nums'
                : 'font-mono text-xs text-muted-foreground tabular-nums'
            }
          >
            {formatMetric(row.values[index], i18n.language)}
          </span>
        </span>
      ),
    })),
  ];

  const paramColumns: ListColumn<ParamRow>[] = [
    {
      id: 'key',
      header: t('ml.compare.params.columns.key'),
      sortValue: (row) => row.key,
      cell: (row) => <span className="font-mono text-xs">{row.key}</span>,
    },
    ...compared.map((entry, index): ListColumn<ParamRow> => ({
      id: `run-${entry.run.id}`,
      header: entry.run.name ?? entry.run.id,
      cell: (row) => (
        <span
          className={
            row.differs
              ? 'font-mono text-xs break-all text-foreground'
              : 'font-mono text-xs break-all text-muted-foreground'
          }
        >
          {row.values[index] || '—'}
        </span>
      ),
    })),
  ];

  const full = ids.length >= MAX_COMPARED;

  return (
    <div className="space-y-6 px-6 py-5" data-testid="run-compare">
      <div className="space-y-3">
        {back}
        <PageHeader
          title={t('ml.compare.title')}
          description={t('ml.compare.subtitle', {
            experiment: experiment.data?.name ?? experimentId,
            max: MAX_COMPARED,
          })}
        />
      </div>

      <section className="space-y-2" aria-labelledby="compare-picker">
        <h2 id="compare-picker" className="text-control font-medium text-foreground">
          {t('ml.compare.picker')}
        </h2>
        <p className="text-2xs text-muted-foreground">{t('ml.compare.pickerHint', { max: MAX_COMPARED })}</p>
        {runs.isPending ? (
          <ResourceState kind="loading" rows={1} />
        ) : runs.error ? (
          <ResourceState
            kind={classifyError(runs.error)}
            detail={errorDetail(runs.error)}
            error={runs.error}
          />
        ) : known.length === 0 ? (
          <ResourceState
            kind="empty"
            title={t('ml.runs.empty.title')}
            description={t('ml.runs.empty.description')}
          />
        ) : (
          <ToggleGroup
            type="multiple"
            variant="outline"
            size="sm"
            spacing={2}
            className="flex-wrap"
            value={ids}
            onValueChange={(checked: string[]) =>
              onSelectionChange(serializeSelection(applyToggle(selection, checked)) ?? '')
            }
            aria-label={t('ml.compare.picker')}
            data-testid="compare-picker"
          >
            {[...known]
              .sort((a, b) => (b.start ?? '').localeCompare(a.start ?? ''))
              .map((run) => {
                const slot = ids.includes(run.id) ? slotOf(selection, run.id) : undefined;
                return (
                  <ToggleGroupItem
                    key={run.id}
                    value={run.id}
                    disabled={slot === undefined && full}
                    className="gap-2"
                    data-testid={`compare-run-${run.id}`}
                  >
                    {slot === undefined ? (
                      <span className="size-2 rounded-full bg-muted-foreground/40" aria-hidden />
                    ) : (
                      <SeriesKey slot={slot} line={false} />
                    )}
                    <span className="font-mono text-xs">{run.name ?? run.id}</span>
                    <StatusBadge status={experimentRunStatus(run.status)} />
                  </ToggleGroupItem>
                );
              })}
          </ToggleGroup>
        )}
      </section>

      {runs.isSuccess && known.length > 0 && ids.length === 0 ? (
        <ResourceState
          kind="empty"
          title={t('ml.compare.none.title')}
          description={t('ml.compare.none.description')}
        />
      ) : failure ? (
        <ResourceState kind={classifyError(failure)} detail={errorDetail(failure)} error={failure} />
      ) : pending || runs.isPending ? (
        <ResourceState kind="loading" rows={4} />
      ) : (
        <>
          <ResourceListPage<MetricRow>
            key={`metrics-${ids.join(',')}`}
            title={t('ml.compare.metrics.title')}
            description={t('ml.compare.metrics.description')}
            state={{ isPending: false, data: asPage(metricRows) }}
            columns={metricColumns}
            rowKey={(row) => row.key}
            search={{ placeholder: t('ml.compare.metrics.searchPlaceholder'), text: (row) => row.key }}
            defaultSort={{ columnId: 'key', direction: 'asc' }}
            pagination={{ mode: 'client', size: 25 }}
            empty={{
              title: t('ml.compare.metrics.empty.title'),
              description: t('ml.compare.metrics.empty.description'),
            }}
            testId="compare-metrics"
          />

          {metricKeys.length > 0 && (
            <section className="space-y-3" aria-labelledby="compare-charts">
              <div className="space-y-1">
                <h2 id="compare-charts" className="text-control font-medium text-foreground">
                  {t('ml.compare.charts.title')}
                </h2>
                <p className="text-2xs text-muted-foreground">{t('ml.compare.charts.description')}</p>
              </div>
              <div className="grid gap-4 lg:grid-cols-2" data-testid="compare-charts">
                {metricKeys.map((key) => (
                  <MetricChart
                    key={key}
                    metric={key}
                    locale={i18n.language}
                    series={compared.map((entry): ChartSeries => ({
                      id: entry.run.id,
                      name: entry.run.name ?? entry.run.id,
                      slot: entry.slot,
                      points: entry.metrics.get(key) ?? [],
                    }))}
                  />
                ))}
              </div>
            </section>
          )}

          <ResourceListPage<ParamRow>
            key={`params-${ids.join(',')}`}
            title={t('ml.compare.params.title')}
            description={t('ml.compare.params.description')}
            state={{ isPending: false, data: asPage(paramRows) }}
            columns={paramColumns}
            rowKey={(row) => row.key}
            search={{
              placeholder: t('ml.compare.params.searchPlaceholder'),
              text: (row) => `${row.key} ${row.values.join(' ')}`,
            }}
            filters={[
              {
                id: 'differs',
                label: t('ml.compare.params.filter'),
                options: [
                  { value: 'different', label: t('ml.compare.params.different') },
                  { value: 'same', label: t('ml.compare.params.same') },
                ],
                match: (row, value) => (value === 'different' ? row.differs : !row.differs),
              },
            ]}
            defaultSort={{ columnId: 'key', direction: 'asc' }}
            pagination={{ mode: 'client', size: 25 }}
            empty={{
              title: t('ml.compare.params.empty.title'),
              description: t('ml.compare.params.empty.description'),
            }}
            testId="compare-params"
          />
        </>
      )}
    </div>
  );
}
