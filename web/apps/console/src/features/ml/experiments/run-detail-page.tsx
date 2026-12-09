// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import { BoxIcon, ChevronDownIcon, GitCompareArrowsIcon, PlusIcon, Trash2Icon } from 'lucide-react';
import { useMemo, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import {
  asPage,
  Can,
  classifyError,
  errorDetail,
  ResourceDetailPage,
  ResourceListPage,
  ResourceState,
  StatusBadge,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuLabel,
  DropdownMenuSeparator,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { DefinitionList, DefinitionRow, LabelChips } from '@/features/data/definition';
import { formatDate } from '@/features/data/format';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatDuration, formatNumber } from '@/lib/format';
import { MetricChart } from '../metric-chart';
import {
  experimentRunStatus,
  formatMetric,
  groupByKey,
  paramValue,
  runDurationSeconds,
  toMetricPoints,
  type MetricPoint,
} from '../metrics';
import { modelsQuery } from '../models/model-api';
import { serializeSelection } from './compare-selection';
import {
  deleteExperimentRun,
  experimentHref,
  experimentKeys,
  experimentQuery,
  experimentRunQuery,
  runMetricsQuery,
  runParamsQuery,
  type ContractExperimentRun,
  type ContractRunParam,
} from './experiment-api';
import { isExperimentRunTab, type ExperimentRunTab } from './experiment-tabs';
import { EntityName, EntityRef } from '@/features/references/entity-ref';

/**
 * Run d'expérience — détail (porting README #82, brief `docs/porting/vague-2/experience-run-detail.md`).
 * Trois onglets : Métriques (`getExperimentRunMetrics`, regroupées par clé et tracées, puis la liste
 * de tous les points), Paramètres (`getExperimentRunParams`), Résumé (`findExperimentRunById`).
 *
 * Écart volontaire au legacy, signalé par le brief : le legacy n'affichait qu'un run à la fois (on
 * comparait en ouvrant deux onglets). Ici, « Comparer » ouvre une vraie vue de comparaison
 * (`run-compare-page.tsx`), et « Enregistrer une version » crée une version de modèle rattachée à ce
 * run (convention `metadata.run_id` de `models/model-stage.ts`).
 */
export function RunDetailPage({
  tenantId,
  projectId,
  experimentId,
  runId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
  runId: string;
  tab: ExperimentRunTab;
  onTabChange: (tab: ExperimentRunTab) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const experiment = useQuery(experimentQuery(tenantId, projectId, experimentId));
  const run = useQuery(experimentRunQuery(tenantId, projectId, experimentId, runId));
  const [confirm, setConfirm] = useState(false);
  const data = run.data;
  const name = data?.name ?? runId;
  // L'onglet par défaut du détail d'une expérience est la liste de ses runs.
  const back = experimentHref(tenantId, projectId, experimentId);

  const remove = useMutation({
    mutationFn: () => deleteExperimentRun(projectId, experimentId, runId),
    onSuccess: async () => {
      toast.success(t('ml.runs.deleted', { name }));
      await navigate({ to: back, replace: true });
      queryClient.removeQueries({ queryKey: experimentKeys.run(tenantId, projectId, experimentId, runId) });
      await queryClient.invalidateQueries({
        queryKey: experimentKeys.runs(tenantId, projectId, experimentId),
      });
      await queryClient.invalidateQueries({
        queryKey: experimentKeys.metrics(tenantId, projectId, experimentId),
      });
    },
    onError: (error) =>
      toast.error(t('ml.runs.deleteFailed', { detail: errorDetail(error) ?? t('ml.common.unknownDetail') })),
  });

  const tabs: DetailTab[] = [
    {
      id: 'metrics',
      label: t('ml.runs.detail.tabs.metrics'),
      content: () => (
        <MetricsTab
          tenantId={tenantId}
          projectId={projectId}
          experimentId={experimentId}
          run={data}
          runId={runId}
        />
      ),
    },
    {
      id: 'params',
      label: t('ml.runs.detail.tabs.params'),
      content: () => (
        <ParamsTab tenantId={tenantId} projectId={projectId} experimentId={experimentId} runId={runId} />
      ),
    },
    {
      id: 'summary',
      label: t('ml.runs.detail.tabs.summary'),
      content: () => (
        <SummaryTab
          tenantId={tenantId}
          projectId={projectId}
          experimentId={experimentId}
          experimentName={experiment.data?.name ?? experimentId}
          run={data}
          runId={runId}
        />
      ),
    },
  ];

  return (
    <>
      <ResourceDetailPage
        title={<span className="font-mono">{name}</span>}
        description={t('ml.runs.detail.subtitle', { experiment: experiment.data?.name ?? experimentId })}
        status={data ? <StatusBadge status={experimentRunStatus(data.status)} /> : undefined}
        backTo={back}
        backLabel={experiment.data?.name ?? t('ml.experiments.title')}
        state={{ isPending: run.isPending, error: run.error, found: !run.isSuccess || Boolean(data?.id) }}
        tabs={tabs}
        activeTab={tab}
        onTabChange={(next) => onTabChange(isExperimentRunTab(next) ? next : 'metrics')}
        actions={
          <>
            <Button variant="outline" asChild data-testid="run-compare">
              <Link
                to="/$tenant/projects/$projectId/experiments/$experimentId/compare"
                params={{ tenant: tenantId, projectId, experimentId }}
                search={{ runs: serializeSelection([runId]) }}
              >
                <GitCompareArrowsIcon />
                {t('ml.runs.detail.compare')}
              </Link>
            </Button>
            <RegisterVersionMenu
              tenantId={tenantId}
              projectId={projectId}
              experimentId={experimentId}
              runId={runId}
            />
            <Can
              permission="/experiment/edit"
              resource={{ type: 'experiment', id: experimentId }}
              mode="disable"
            >
              <Button
                variant="outline"
                className="text-danger-text"
                onClick={() => setConfirm(true)}
                data-testid="run-delete"
              >
                <Trash2Icon />
                {t('ml.runs.delete')}
              </Button>
            </Can>
          </>
        }
        testId="experiment-run-detail"
      />
      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t('ml.runs.delete')}
        description={t('ml.runs.confirmDelete', { name })}
        confirmLabel={t('ml.runs.delete')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate(undefined, { onSettled: () => setConfirm(false) })}
        testId="run-delete-dialog"
      />
    </>
  );
}

/**
 * « Enregistrer une version » : choisir le modèle du registre qui reçoit la version. Le run
 * d'origine voyage dans l'URL du formulaire (`?run=&experiment=&project=`), pas dans un état caché.
 */
function RegisterVersionMenu({
  tenantId,
  projectId,
  experimentId,
  runId,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
  runId: string;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const models = useQuery(modelsQuery(tenantId, 0));
  const origin = { run: runId, experiment: experimentId, project: projectId };
  return (
    <Can permission="/experiment/edit" resource={{ type: 'project', id: projectId }} mode="disable">
      <DropdownMenu>
        <DropdownMenuTrigger asChild>
          <Button variant="outline" data-testid="run-register">
            <BoxIcon />
            {t('ml.runs.detail.register')}
            <ChevronDownIcon />
          </Button>
        </DropdownMenuTrigger>
        <DropdownMenuContent align="end" className="min-w-56">
          <DropdownMenuLabel>{t('ml.runs.detail.registerTo')}</DropdownMenuLabel>
          {(models.data?.items ?? []).map((model) =>
            model.id ? (
              <DropdownMenuItem
                key={model.id}
                onSelect={() =>
                  void navigate({
                    to: '/$tenant/models/$modelId/versions/new',
                    params: { tenant: tenantId, modelId: model.id ?? '' },
                    search: origin,
                  })
                }
                data-testid={`run-register-${model.id}`}
              >
                <BoxIcon />
                {model.name ?? model.id}
              </DropdownMenuItem>
            ) : null,
          )}
          {models.isSuccess && models.data.items.length === 0 && (
            <DropdownMenuItem disabled>{t('ml.runs.detail.noModel')}</DropdownMenuItem>
          )}
          <DropdownMenuSeparator />
          <DropdownMenuItem onSelect={() => void navigate({ to: `/${tenantId}/models/new` })}>
            <PlusIcon />
            {t('ml.models.new')}
          </DropdownMenuItem>
        </DropdownMenuContent>
      </DropdownMenu>
    </Can>
  );
}

type PointRow = MetricPoint & { id: string };

function MetricsTab({
  tenantId,
  projectId,
  experimentId,
  run,
  runId,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
  run: ContractExperimentRun | undefined;
  runId: string;
}) {
  const { t, i18n } = useTranslation();
  const metrics = useQuery(runMetricsQuery(tenantId, projectId, experimentId, runId));
  const groups = useMemo(() => groupByKey(toMetricPoints(metrics.data)), [metrics.data]);
  const rows: PointRow[] = useMemo(
    () =>
      [...groups.values()]
        .flat()
        .map((point) => ({ ...point, id: `${point.key}@${point.step}@${point.at ?? ''}` })),
    [groups],
  );

  if (metrics.isPending) return <ResourceState kind="loading" rows={4} />;
  if (metrics.error)
    return (
      <ResourceState
        kind={classifyError(metrics.error)}
        detail={errorDetail(metrics.error)}
        error={metrics.error}
      />
    );
  if (groups.size === 0)
    return (
      <ResourceState
        kind="empty"
        title={t('ml.runs.metrics.empty.title')}
        description={t(
          experimentRunStatus(run?.status) === 'running'
            ? 'ml.runs.metrics.empty.running'
            : 'ml.runs.metrics.empty.description',
        )}
      />
    );

  const columns: ListColumn<PointRow>[] = [
    {
      id: 'key',
      header: t('ml.runs.metrics.columns.key'),
      sortValue: (row) => row.key,
      cell: (row) => <span className="font-mono text-xs">{row.key}</span>,
    },
    {
      id: 'step',
      header: t('ml.runs.metrics.columns.step'),
      align: 'end',
      sortValue: (row) => row.step,
      cell: (row) => <span className="tabular-nums">{formatNumber(row.step, i18n.language)}</span>,
    },
    {
      id: 'value',
      header: t('ml.runs.metrics.columns.value'),
      align: 'end',
      sortValue: (row) => row.value,
      cell: (row) => (
        <span className="font-mono text-xs tabular-nums">{formatMetric(row.value, i18n.language)}</span>
      ),
    },
    {
      id: 'time',
      header: t('ml.runs.metrics.columns.time'),
      align: 'end',
      className: 'whitespace-nowrap',
      sortValue: (row) => row.at ?? 0,
      cell: (row) => (
        <span className="text-muted-foreground">
          {row.at === undefined ? '—' : formatDate(new Date(row.at).toISOString(), i18n.language)}
        </span>
      ),
    },
  ];

  return (
    <div className="space-y-6">
      <div className="grid gap-4 lg:grid-cols-2" data-testid="run-metric-charts">
        {[...groups.entries()].map(([key, points]) => (
          <MetricChart
            key={key}
            metric={key}
            series={[{ id: runId, name: run?.name ?? runId, slot: 0, points }]}
            locale={i18n.language}
          />
        ))}
      </div>
      <ResourceListPage<PointRow>
        title={t('ml.runs.metrics.allValues')}
        description={t('ml.runs.metrics.allValuesDescription')}
        state={{ isPending: false, data: asPage(rows) }}
        columns={columns}
        rowKey={(row) => row.id}
        search={{ placeholder: t('ml.runs.metrics.searchPlaceholder'), text: (row) => row.key }}
        filters={[
          {
            id: 'key',
            label: t('ml.runs.metrics.columns.key'),
            options: [...groups.keys()].map((key) => ({ value: key, label: key })),
            match: (row, value) => row.key === value,
          },
        ]}
        defaultSort={{ columnId: 'step', direction: 'asc' }}
        pagination={{ mode: 'client', size: 20 }}
        testId="run-metric-points"
      />
    </div>
  );
}

function ParamsTab({
  tenantId,
  projectId,
  experimentId,
  runId,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
  runId: string;
}) {
  const { t } = useTranslation();
  const params = useQuery(runParamsQuery(tenantId, projectId, experimentId, runId));
  const columns: ListColumn<ContractRunParam>[] = [
    {
      id: 'key',
      header: t('ml.runs.params.columns.key'),
      sortValue: (param) => param.key ?? '',
      cell: (param) => <span className="font-mono text-xs">{param.key ?? '—'}</span>,
    },
    {
      id: 'value',
      header: t('ml.runs.params.columns.value'),
      cell: (param) => <span className="font-mono text-xs break-all">{paramValue(param.value) || '—'}</span>,
    },
  ];
  return (
    <ResourceListPage<ContractRunParam>
      title={t('ml.runs.params.title')}
      description={t('ml.runs.params.description')}
      state={{ isPending: params.isPending, error: params.error, data: asPage(params.data) }}
      columns={columns}
      rowKey={(param) => param.key ?? ''}
      search={{
        placeholder: t('ml.runs.params.searchPlaceholder'),
        text: (param) => `${param.key ?? ''} ${paramValue(param.value)}`,
      }}
      defaultSort={{ columnId: 'key', direction: 'asc' }}
      pagination={{ mode: 'client', size: 25 }}
      empty={{ title: t('ml.runs.params.empty.title'), description: t('ml.runs.params.empty.description') }}
      testId="run-params"
    />
  );
}

function SummaryTab({
  tenantId,
  projectId,
  experimentId,
  experimentName,
  run,
  runId,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
  experimentName: string;
  run: ContractExperimentRun | undefined;
  runId: string;
}) {
  const { t, i18n } = useTranslation();
  const seconds = runDurationSeconds(run?.start, run?.end, new Date());
  return (
    <DefinitionList testId="run-summary">
      <DefinitionRow label={t('ml.common.identifier')}>
        <span className="font-mono text-xs text-muted-foreground">{run?.id ?? runId}</span>
      </DefinitionRow>
      <DefinitionRow label={t('ml.runs.detail.experiment')}>
        <Link
          to="/$tenant/projects/$projectId/experiments/$experimentId"
          params={{ tenant: tenantId, projectId, experimentId }}
          search={{ tab: 'runs' }}
          className="text-foreground hover:underline"
        >
          {experimentName}
        </Link>
      </DefinitionRow>
      <DefinitionRow label={t('ml.runs.detail.status')}>
        <span className="font-mono text-xs">{run?.status ?? '—'}</span>
      </DefinitionRow>
      <DefinitionRow label={t('ml.runs.detail.duration')}>
        {seconds === undefined ? '—' : formatDuration(seconds, i18n.language)}
      </DefinitionRow>
      <DefinitionRow label={t('ml.runs.detail.start')}>{formatDate(run?.start, i18n.language)}</DefinitionRow>
      <DefinitionRow label={t('ml.runs.detail.end')}>{formatDate(run?.end, i18n.language)}</DefinitionRow>
      <DefinitionRow label={t('ml.common.owner')}>
        <EntityRef tenantId={tenantId} kind="principal" id={run?.owner} />
      </DefinitionRow>
      <DefinitionRow label={t('ml.runs.detail.jobRun')}>
        {run?.job_id && run.job_run_id ? (
          <Link
            to="/$tenant/projects/$projectId/jobs/$jobId/runs/$runId"
            params={{ tenant: tenantId, projectId, jobId: run.job_id, runId: run.job_run_id }}
            search={{ tab: 'logs' }}
            className="font-mono text-xs text-foreground underline-offset-2 hover:underline"
            data-testid="run-job-link"
          >
            <EntityName tenantId={tenantId} kind="job" id={run.job_id} scope={{ projectId }} prefer="list" />{' '}
            /{' '}
            <EntityName
              tenantId={tenantId}
              kind="jobRun"
              id={run.job_run_id}
              scope={{ projectId, jobId: run.job_id }}
              prefer="list"
            />
          </Link>
        ) : (
          <span className="text-muted-foreground">{t('ml.runs.detail.noJobRun')}</span>
        )}
      </DefinitionRow>
      <DefinitionRow label={t('ml.runs.detail.artifactUri')}>
        <span className="font-mono text-xs">{run?.artifact_uri ?? '—'}</span>
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.labels')}>
        <LabelChips labels={run?.labels} />
      </DefinitionRow>
      <DefinitionRow label={t('ml.common.description')}>
        <span className="text-muted-foreground">{run?.description ?? '—'}</span>
      </DefinitionRow>
    </DefinitionList>
  );
}
