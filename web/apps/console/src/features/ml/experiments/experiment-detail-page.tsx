// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { GitCompareArrowsIcon, ShieldCheckIcon, Trash2Icon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { projectQuery } from '@/api/queries';
import {
  Can,
  classifyError,
  errorDetail,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  RUN_STATUSES,
  StatusBadge,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { DefinitionList, DefinitionRow, LabelChips } from '@/features/data/definition';
import { formatDate } from '@/features/data/format';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { formatDuration, formatRelative } from '@/lib/format';
import {
  experimentRunStatus,
  groupByKey,
  metricDirection,
  runDurationSeconds,
  toMetricPoints,
} from '../metrics';
import { resourceDefaults, resourceFields, resourceSchema, toEditPayload } from '../ml-forms';
import {
  deleteExperiment,
  experimentHref,
  experimentKeys,
  experimentMetricsQuery,
  experimentQuery,
  experimentRunHref,
  experimentRunsQuery,
  experimentsHref,
  patchExperiment,
  type ContractExperiment,
  type ContractExperimentRun,
} from './experiment-api';
import { isExperimentTab, type ExperimentTab } from './experiment-tabs';
import { EntityRef } from '@/features/references/entity-ref';
import { useReferenceName } from '@/features/references/use-reference';

/**
 * Expérience — détail (porting README #81, brief `docs/porting/vague-2/experiences.md`). Quatre
 * onglets, chacun sur une opération du contrat : Runs (`findRunsForExperiment`), Résumé
 * (`findExperimentById` + `getExperimentById`, les métriques suivies), Définition
 * (`updateExperiment`, JSON Patch), Permissions (renvoie à l'écran des affectations, gardé par
 * `/experiment/grant`). Le widget Follow/timeline du legacy n'est pas porté (périmètre v1 §8).
 */
export function ExperimentDetailPage({
  tenantId,
  projectId,
  experimentId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
  tab: ExperimentTab;
  onTabChange: (tab: ExperimentTab) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const project = useQuery(projectQuery(tenantId, projectId));
  const experiment = useQuery(experimentQuery(tenantId, projectId, experimentId));
  const [confirm, setConfirm] = useState(false);
  const data = experiment.data;
  const name = data?.name ?? experimentId;
  // `owner` est un identifiant d'utilisateur : son nom dans la phrase, sinon un tiret.
  const ownerName = useReferenceName(tenantId, 'principal', data?.owner) ?? '—';

  const remove = useMutation({
    mutationFn: () => deleteExperiment(projectId, experimentId),
    onSuccess: async () => {
      toast.success(t('ml.experiments.deleted', { name }));
      // Quitter l'écran AVANT d'invalider : sa requête, encore active, serait relancée sur une
      // ressource qui n'existe plus (404 en console).
      await navigate({ to: experimentsHref(tenantId, projectId), replace: true });
      queryClient.removeQueries({ queryKey: experimentKeys.experiment(tenantId, projectId, experimentId) });
      await queryClient.invalidateQueries({ queryKey: experimentKeys.all(tenantId, projectId) });
    },
    onError: (error) =>
      toast.error(
        t('ml.experiments.deleteFailed', { detail: errorDetail(error) ?? t('ml.common.unknownDetail') }),
      ),
  });

  const tabs: DetailTab[] = [
    {
      id: 'runs',
      label: t('ml.experiments.detail.tabs.runs'),
      content: () => <RunsTab tenantId={tenantId} projectId={projectId} experimentId={experimentId} />,
    },
    {
      id: 'summary',
      label: t('ml.experiments.detail.tabs.summary'),
      content: () => (
        <SummaryTab
          tenantId={tenantId}
          projectId={projectId}
          experimentId={experimentId}
          experiment={data}
          projectName={project.data?.name}
        />
      ),
    },
    {
      id: 'definition',
      label: t('ml.experiments.detail.tabs.definition'),
      content: () => (
        <DefinitionTab
          tenantId={tenantId}
          projectId={projectId}
          experimentId={experimentId}
          experiment={data}
        />
      ),
    },
    {
      id: 'permissions',
      label: t('ml.experiments.detail.tabs.permissions'),
      content: () => <PermissionsTab tenantId={tenantId} experimentId={experimentId} />,
    },
  ];

  return (
    <>
      <ResourceDetailPage
        title={name}
        description={
          project.data?.name
            ? t('ml.experiments.detail.subtitle', { project: project.data.name, owner: ownerName })
            : t('ml.experiments.detail.subtitle', { context: 'unnamed', owner: ownerName })
        }
        backTo={experimentsHref(tenantId, projectId)}
        backLabel={t('ml.experiments.title')}
        state={{
          isPending: experiment.isPending,
          error: experiment.error,
          found: !experiment.isSuccess || Boolean(data?.id),
        }}
        tabs={tabs}
        activeTab={tab}
        onTabChange={(next) => onTabChange(isExperimentTab(next) ? next : 'runs')}
        actions={
          <Can
            permission="/experiment/delete"
            resource={{ type: 'experiment', id: experimentId }}
            mode="disable"
          >
            <Button
              variant="outline"
              className="text-danger-text"
              onClick={() => setConfirm(true)}
              data-testid="experiment-delete"
            >
              <Trash2Icon />
              {t('ml.experiments.delete')}
            </Button>
          </Can>
        }
        testId="experiment-detail"
      />
      <ConfirmDialog
        open={confirm}
        onOpenChange={setConfirm}
        title={t('ml.experiments.delete')}
        description={t('ml.experiments.confirmDelete', { name })}
        confirmLabel={t('ml.experiments.delete')}
        pending={remove.isPending}
        onConfirm={() => remove.mutate(undefined, { onSettled: () => setConfirm(false) })}
        testId="experiment-delete-dialog"
      />
    </>
  );
}

function RunsTab({
  tenantId,
  projectId,
  experimentId,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
}) {
  const { t, i18n } = useTranslation();
  const runs = useQuery(experimentRunsQuery(tenantId, projectId, experimentId));
  const now = new Date();

  const columns: ListColumn<ContractExperimentRun>[] = [
    {
      id: 'name',
      header: t('ml.runs.columns.name'),
      sortValue: (run) => run.name ?? '',
      cell: (run) => run.name ?? run.id,
    },
    {
      id: 'status',
      header: t('ml.runs.columns.status'),
      sortValue: (run) => experimentRunStatus(run.status),
      cell: (run) => <StatusBadge status={experimentRunStatus(run.status)} />,
    },
    {
      id: 'description',
      header: t('ml.runs.columns.description'),
      cell: (run) => (
        <span className="block max-w-80 truncate text-muted-foreground">{run.description ?? '—'}</span>
      ),
    },
    {
      id: 'duration',
      header: t('ml.runs.columns.duration'),
      align: 'end',
      sortValue: (run) => runDurationSeconds(run.start, run.end, now) ?? -1,
      cell: (run) => {
        const seconds = runDurationSeconds(run.start, run.end, now);
        return (
          <span className="text-muted-foreground tabular-nums">
            {seconds === undefined ? '—' : formatDuration(seconds, i18n.language)}
          </span>
        );
      },
    },
    {
      id: 'start',
      header: t('ml.runs.columns.start'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (run) => run.start ?? '',
      cell: (run) => (
        <span className="text-muted-foreground">
          {run.start ? formatRelative(new Date(run.start), now, i18n.language) : '—'}
        </span>
      ),
    },
  ];

  return (
    <ResourceListPage<ContractExperimentRun>
      title={t('ml.runs.title')}
      description={t('ml.runs.description')}
      state={{ isPending: runs.isPending, error: runs.error, data: runs.data }}
      columns={columns}
      rowKey={(run) => run.id ?? run.name ?? ''}
      rowHref={(run) => (run.id ? experimentRunHref(tenantId, projectId, experimentId, run.id) : undefined)}
      search={{
        placeholder: t('ml.runs.searchPlaceholder'),
        text: (run) => `${run.name ?? ''} ${run.description ?? ''}`,
      }}
      filters={[
        {
          id: 'status',
          label: t('ml.runs.filters.status'),
          options: RUN_STATUSES.filter((status) =>
            ['queued', 'running', 'succeeded', 'failed', 'cancelled'].includes(status),
          ).map((status) => ({ value: status, label: t(`status.${status}`) })),
          match: (run, value) => experimentRunStatus(run.status) === value,
        },
      ]}
      defaultSort={{ columnId: 'start', direction: 'desc' }}
      pagination={{ mode: 'client', size: 20 }}
      // Comparer n'a de sens qu'à partir de deux runs : l'action n'est pas proposée avant.
      {...((runs.data?.total ?? 0) >= 2
        ? {
            primaryAction: {
              label: t('ml.experiments.detail.compare'),
              icon: GitCompareArrowsIcon,
              to: `${experimentHref(tenantId, projectId, experimentId)}/compare`,
            },
          }
        : {})}
      empty={{ title: t('ml.runs.empty.title'), description: t('ml.runs.empty.description') }}
      testId="experiment-runs"
    />
  );
}

function SummaryTab({
  tenantId,
  projectId,
  experimentId,
  experiment,
  projectName,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
  experiment: ContractExperiment | undefined;
  projectName: string | undefined;
}) {
  const { t, i18n } = useTranslation();
  const metrics = useQuery(experimentMetricsQuery(tenantId, projectId, experimentId));
  const keys = [...groupByKey(toMetricPoints(metrics.data)).keys()];
  return (
    <div className="space-y-6">
      <DefinitionList testId="experiment-summary">
        <DefinitionRow label={t('ml.common.identifier')}>
          <span className="font-mono text-xs text-muted-foreground">{experiment?.id ?? experimentId}</span>
        </DefinitionRow>
        <DefinitionRow label={t('ml.common.project')}>
          {projectName ?? <EntityRef tenantId={tenantId} kind="project" id={experiment?.project_id} />}
        </DefinitionRow>
        <DefinitionRow label={t('ml.common.owner')}>
          <EntityRef tenantId={tenantId} kind="principal" id={experiment?.owner} />
        </DefinitionRow>
        <DefinitionRow label={t('ml.common.labels')}>
          <LabelChips labels={experiment?.labels} />
        </DefinitionRow>
        <DefinitionRow label={t('ml.common.description')}>
          <span className="text-muted-foreground">{experiment?.description ?? '—'}</span>
        </DefinitionRow>
        <DefinitionRow label={t('ml.common.created')}>
          {formatDate(experiment?.created, i18n.language)}
        </DefinitionRow>
        <DefinitionRow label={t('ml.common.updated')}>
          {formatDate(experiment?.updated, i18n.language)}
        </DefinitionRow>
      </DefinitionList>
      <section className="space-y-2" data-testid="experiment-tracked-metrics">
        <h2 className="text-control font-medium text-foreground">
          {t('ml.experiments.detail.trackedMetrics')}
        </h2>
        <p className="max-w-2xl text-2xs text-muted-foreground">
          {t('ml.experiments.detail.trackedMetricsHint')}
        </p>
        {metrics.isPending ? (
          <ResourceState kind="loading" rows={1} />
        ) : metrics.error ? (
          <ResourceState
            kind={classifyError(metrics.error)}
            detail={errorDetail(metrics.error)}
            error={metrics.error}
          />
        ) : keys.length === 0 ? (
          <p className="text-2xs text-muted-foreground">{t('ml.experiments.detail.noMetrics')}</p>
        ) : (
          <ul className="flex flex-wrap gap-2">
            {keys.map((key) => {
              const direction = metricDirection(key);
              return (
                <li key={key}>
                  <Badge variant="secondary" className="font-mono">
                    {key}
                    {direction && (
                      <span className="text-subtle-foreground">
                        · {t(`ml.compare.direction.${direction}`)}
                      </span>
                    )}
                  </Badge>
                </li>
              );
            })}
          </ul>
        )}
      </section>
    </div>
  );
}

function DefinitionTab({
  tenantId,
  projectId,
  experimentId,
  experiment,
}: {
  tenantId: string;
  projectId: string;
  experimentId: string;
  experiment: ContractExperiment | undefined;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  if (!experiment) return <ResourceState kind="loading" rows={3} />;
  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={experiment}
        schema={resourceSchema}
        fields={resourceFields('experiment', t)}
        initialValues={resourceDefaults(experiment)}
        toPayload={(values) => toEditPayload(experiment, values)}
        onPatch={async (operations: JsonPatchOperation[]) => {
          await patchExperiment(projectId, experimentId, operations);
          toast.success(t('ml.common.saved'));
          await queryClient.invalidateQueries({ queryKey: experimentKeys.all(tenantId, projectId) });
        }}
        permission={{ permission: '/experiment/edit', resource: { type: 'experiment', id: experimentId } }}
        testId="experiment-definition-form"
      />
    </div>
  );
}

/**
 * Les droits se donnent sur l'écran des affectations : ce bouton y mène, gardé par
 * `/experiment/grant`. Un bouton et non un lien : `Can` grise un bouton (`disabled`), il ne
 * désarme pas une ancre, qui resterait cliquable.
 */
function PermissionsTab({ tenantId, experimentId }: { tenantId: string; experimentId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  return (
    <div className="space-y-4">
      <p className="max-w-2xl text-control text-muted-foreground">
        {t('ml.experiments.detail.permissionsHint')}
      </p>
      <Can permission="/experiment/grant" resource={{ type: 'experiment', id: experimentId }} mode="disable">
        <Button
          variant="outline"
          onClick={() => void navigate({ to: '/$tenant/roles/assignments', params: { tenant: tenantId } })}
          data-testid="experiment-grant-roles"
        >
          <ShieldCheckIcon />
          {t('ml.experiments.detail.grantRoles')}
        </Button>
      </Can>
    </div>
  );
}
