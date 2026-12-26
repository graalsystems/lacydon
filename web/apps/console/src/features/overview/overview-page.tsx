// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import {
  ActivityIcon,
  GaugeIcon,
  ListChecksIcon,
  PlayIcon,
  PlusIcon,
  SettingsIcon,
  UsersIcon,
} from 'lucide-react';
import { useTranslation } from 'react-i18next';
import { asRunStatus, toUiJob, type ContractRun } from '@/api/contract';
import { jobsQuery, projectQuery, projectRunsQuery, projectStatsQuery } from '@/api/queries';
import {
  AgentBadge,
  asPage,
  Can,
  classifyError,
  errorDetail,
  PageHeader,
  ResourceListPage,
  ResourceState,
  RUN_STATUSES,
  StatusBadge,
  type ListColumn,
  type ListFilter,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Skeleton } from '@/components/ui/skeleton';
import { FollowButton } from '@/features/social/follow-button';
import { formatDuration, formatNumber, formatRelative } from '@/lib/format';
import { cn } from '@/lib/utils';
import { ProjectContents } from './project-contents-view';
import { workflowCreateRule } from '@/features/workflows/workflow-permissions';

/**
 * Overview of a project — brief `docs/porting/wave-1/project-overview.md`
 * (legacy `project/details/project-details.component.ts`, **act 2 of the demo**).
 *
 * What the port keeps from the legacy: the run counters (`GET /projects/{id}/stats`) and
 * the recent activity (`GET /projects/{id}/runs`), plus the jobs/workflows quick links.
 *
 * Since 2026-10-06 (social panel, #52): "Follow" the project in the header, and "Activity"
 * leads to the project feed (`/$tenant/projects/$projectId/activity`, reactions and comments).
 *
 * Since 2026-11-06 (feedback from Vincent: "very empty"): the **project contents**, one section per
 * configured kind of workload, with a counter and "See all" (`project-contents-view.tsx`).
 *
 * What it does NOT carry, and why:
 *   - **devices/edge** and **cloud infrastructure** indicators (`DeviceService`,
 *     `InfrastructureService`): both areas are out of the v1 scope (README §2.2, #61-63),
 *     so no capacity gauge (`findCapacityByInfrastructureById`);
 *   - the **costs** summary stays on the dedicated Costs screen (wave 3): `GET /costs` answers 501
 *     `feature_disabled`, showing it here would put "feature unavailable" on the landing screen;
 *   - the **ngx-echarts curves**: a separate dataviz workstream, flagged in the report.
 *
 * All states (loading, empty, error, no permission) come from the patterns: this screen
 * writes no list skeleton, error message or table of its own.
 */
export function OverviewPage({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  return (
    <Can permission="/project/read" resource={{ type: 'project', id: projectId }}>
      {(verdict) =>
        verdict.pending ? (
          <ResourceState kind="loading" rows={4} />
        ) : verdict.allowed ? (
          <ProjectOverview tenantId={tenantId} projectId={projectId} />
        ) : (
          <ResourceState kind="forbidden" />
        )
      }
    </Can>
  );
}

function ProjectOverview({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const now = new Date();
  const project = useQuery(projectQuery(tenantId, projectId));
  const stats = useQuery(projectStatsQuery(tenantId, projectId));
  const runs = useQuery(projectRunsQuery(tenantId, projectId));
  const jobs = useQuery(jobsQuery(tenantId, projectId));

  // The project carries the screen: its failure is the screen's failure (readable 404, 403, 501, error).
  if (project.isPending) return <ResourceState kind="loading" rows={4} />;
  if (project.error)
    return (
      <ResourceState
        kind={classifyError(project.error)}
        detail={errorDetail(project.error)}
        error={project.error}
      />
    );
  if (!project.data?.id) return <ResourceState kind="not-found" />;

  // `Link to` is typed on the route tree: targets built at run time go through
  // a string, like `rowHref` of `ResourceListPage`.
  const jobsHref: string = `/${tenantId}/projects/${projectId}/jobs`;
  // ADR 0102: "New workflow" opens the graph editor; the step-by-step wizard stays as a secondary action.
  const newWorkflowHref: string = `/${tenantId}/projects/${projectId}/workflows/editor`;
  const workflowWizardHref: string = `/${tenantId}/projects/${projectId}/workflows/new`;
  // Lot L4: who has access to the project (role assignments on the project).
  const membersHref: string = `/${tenantId}/projects/${projectId}/members`;
  const activityHref: string = `/${tenantId}/projects/${projectId}/activity`;
  // 2026-10-23 (gaps with the Angular console): CPU/memory metrics and project settings.
  const metricsHref: string = `/${tenantId}/projects/${projectId}/metrics`;
  const settingsHref: string = `/${tenantId}/projects/${projectId}/settings`;
  const jobById = new Map((jobs.data?.items ?? []).map((job) => [job.id ?? '', job]));
  const jobNameOf = (run: ContractRun) => jobById.get(run.job_id ?? '')?.name ?? run.job_id ?? '—';

  const columns: ListColumn<ContractRun>[] = [
    {
      id: 'job',
      header: t('overview.columns.job'),
      sortValue: jobNameOf,
      cell: jobNameOf,
    },
    {
      id: 'run',
      header: t('overview.columns.run'),
      sortValue: (run) => Number(run.metadata?.['number'] ?? 0),
      cell: (run) => <span className="font-mono text-xs text-muted-foreground">{run.name ?? '—'}</span>,
    },
    {
      id: 'status',
      header: t('overview.columns.status'),
      sortValue: (run) => run.status ?? '',
      cell: (run) => <StatusBadge status={asRunStatus(run.status)} />,
    },
    {
      id: 'triggeredBy',
      header: t('overview.columns.triggeredBy'),
      sortValue: (run) => String(run.metadata?.['triggered_by'] ?? run.initiator ?? ''),
      cell: (run) => {
        const job = jobById.get(run.job_id ?? '');
        const owner = job ? toUiJob(job, run).owner : undefined;
        return (
          <span className="inline-flex items-center gap-1.5 text-muted-foreground">
            {owner?.kind === 'agent' && <AgentBadge client={owner.client} />}
            <span className="truncate">{owner?.name ?? run.initiator ?? '—'}</span>
          </span>
        );
      },
    },
    {
      id: 'started',
      header: t('overview.columns.started'),
      align: 'end',
      className: 'whitespace-nowrap',
      headClassName: 'whitespace-nowrap',
      sortValue: (run) => run.created ?? '',
      cell: (run) => (
        <span className="text-muted-foreground">
          {run.created ? formatRelative(new Date(run.created), now, i18n.language) : '—'}
        </span>
      ),
    },
    {
      id: 'duration',
      header: t('overview.columns.duration'),
      align: 'end',
      sortValue: (run) => Number(run.metadata?.['duration_seconds'] ?? 0),
      cell: (run) => {
        const seconds = run.metadata?.['duration_seconds'];
        return (
          <span className="font-mono text-xs text-muted-foreground tabular-nums">
            {typeof seconds === 'number' ? formatDuration(seconds, i18n.language) : '—'}
          </span>
        );
      },
    },
  ];

  // No paginated operation of the contract accepts a server-side filter: the pattern's filter
  // works in memory, on the current page (see `patterns/CLAUDE.md` §5).
  const filters: ListFilter<ContractRun>[] = [
    {
      id: 'status',
      label: t('overview.columns.status'),
      options: RUN_STATUSES.map((status) => ({ value: status, label: t(`status.${status}`) })),
      match: (run, value) => asRunStatus(run.status) === value,
    },
  ];

  return (
    // The page scrolls as one block: header, counters, project contents, then recent activity (8 rows
    // per page, the pattern's list takes its content height).
    <div className="h-full min-h-0 overflow-auto" data-testid="project-overview">
      <div className="space-y-4 px-6 pt-5 pb-1">
        <PageHeader
          // The title stays "Overview": the project is named by the project selector and
          // in the description. `/$tenant/overview` redirects here (last opened project).
          title={t('overview.title')}
          description={
            project.data.name
              ? t('overview.subtitle', { project: project.data.name })
              : t('overview.subtitle', { context: 'unnamed' })
          }
          meta={
            project.data.description ? (
              // The description gives way first: the title is not truncated for its sake.
              <span className="min-w-0 shrink-[1000] truncate text-control text-muted-foreground">
                {project.data.description}
              </span>
            ) : undefined
          }
          // Seven actions: below 1,280 px, the four navigation links of the project show only their
          // icon (accessible name and tooltip kept) — otherwise the title was truncated ("Vue d'ens…").
          actions={
            <>
              <FollowButton
                tenantId={tenantId}
                type="project"
                id={projectId}
                name={project.data.name ?? projectId}
              />
              <Button variant="outline" asChild>
                <Link
                  to={activityHref}
                  data-testid="overview-activity"
                  aria-label={t('social.page.short')}
                  title={t('social.page.short')}
                >
                  <ActivityIcon />
                  <span className="hidden xl:inline">{t('social.page.short')}</span>
                </Link>
              </Button>
              <Button variant="outline" asChild>
                <Link
                  to={membersHref}
                  data-testid="overview-members"
                  aria-label={t('access.projectMembers.short')}
                  title={t('access.projectMembers.short')}
                >
                  <UsersIcon />
                  <span className="hidden xl:inline">{t('access.projectMembers.short')}</span>
                </Link>
              </Button>
              <Button variant="outline" asChild>
                <Link
                  to={metricsHref}
                  data-testid="overview-metrics"
                  aria-label={t('projectMetrics.short')}
                  title={t('projectMetrics.short')}
                >
                  <GaugeIcon />
                  <span className="hidden xl:inline">{t('projectMetrics.short')}</span>
                </Link>
              </Button>
              <Button variant="outline" asChild>
                <Link
                  to={settingsHref}
                  data-testid="overoverviewtings"
                  aria-label={t('projectSettings.short')}
                  title={t('projectSettings.short')}
                >
                  <SettingsIcon />
                  <span className="hidden xl:inline">{t('projectSettings.short')}</span>
                </Link>
              </Button>
              <Button variant="outline" asChild>
                <Link to={jobsHref}>
                  <PlayIcon />
                  {t('overview.viewJobs')}
                </Link>
              </Button>
              <Can {...workflowCreateRule(tenantId, projectId)}>
                <Button variant="outline" asChild>
                  <Link
                    to={workflowWizardHref}
                    data-testid="overview-workflow-wizard"
                    aria-label={t('workflowEditor.openWizard')}
                    title={t('workflowEditor.openWizard')}
                  >
                    <ListChecksIcon />
                    <span className="hidden xl:inline">{t('workflowEditor.openWizard')}</span>
                  </Link>
                </Button>
              </Can>
              <Can {...workflowCreateRule(tenantId, projectId)} mode="disable">
                <Button asChild data-testid="overview-new-workflow">
                  <Link to={newWorkflowHref}>
                    <PlusIcon />
                    {t('workflows.new')}
                  </Link>
                </Button>
              </Can>
            </>
          }
        />
        <Stats
          state={{ isPending: stats.isPending, error: stats.error }}
          values={stats.data}
          locale={i18n.language}
        />
        <ProjectContents tenantId={tenantId} projectId={projectId} />
      </div>

      {/* Block with no imposed height: the pattern's `h-full` there equals its content height (8 rows at most). */}
      <div>
        <ResourceListPage<ContractRun>
          title={t('overview.recent')}
          state={{ isPending: runs.isPending, error: runs.error, data: asPage(runs.data) }}
          columns={columns}
          rowKey={(run) => run.id ?? ''}
          rowHref={(run) =>
            run.job_id && run.id
              ? `/${tenantId}/projects/${projectId}/jobs/${run.job_id}/runs/${run.id}`
              : undefined
          }
          search={{ placeholder: t('overview.searchPlaceholder'), text: jobNameOf }}
          filters={filters}
          defaultSort={{ columnId: 'started', direction: 'desc' }}
          pagination={{ mode: 'client', size: 8 }}
          empty={{ title: t('overview.empty'), description: t('overview.emptyHelp') }}
          testId="overview-runs"
        />
      </div>
    </div>
  );
}

/**
 * Figure tiles. The `ResourceState` pattern covers loading and error; the tile itself
 * stays local, like the `StatCard` of reference screen no. 2 — a request for a shared `StatTile`
 * pattern has been raised to the owner of the patterns (porting report).
 */
function Stats({
  state,
  values,
  locale,
}: {
  state: { isPending: boolean; error?: unknown };
  values: { total?: number; running?: number; completed?: number; failed?: number } | undefined;
  locale: string;
}) {
  const { t } = useTranslation();
  if (state.error) return <ResourceState kind={classifyError(state.error)} className="py-6" />;
  if (state.isPending)
    return (
      <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
        {Array.from({ length: 4 }, (_, index) => (
          <Skeleton key={index} className="h-[88px] rounded-xl" />
        ))}
      </div>
    );

  const tiles = [
    { label: t('overview.runsTotal'), value: values?.total ?? 0 },
    { label: t('overview.runsRunning'), value: values?.running ?? 0 },
    { label: t('overview.runsSucceeded'), value: values?.completed ?? 0, tone: 'success' as const },
    { label: t('overview.runsFailed'), value: values?.failed ?? 0, tone: 'danger' as const },
  ];

  return (
    <div className="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
      {tiles.map((tile) => (
        <div key={tile.label} className="rounded-lg border bg-surface-1 px-4 py-3">
          <div className="text-caption text-muted-foreground uppercase">{tile.label}</div>
          <div
            className={cn(
              'mt-1 font-mono text-2xl font-medium tabular-nums',
              tile.tone === 'danger'
                ? 'text-danger-text'
                : tile.tone === 'success'
                  ? 'text-success-text'
                  : 'text-foreground',
            )}
          >
            {formatNumber(tile.value, locale)}
          </div>
        </div>
      ))}
    </div>
  );
}
