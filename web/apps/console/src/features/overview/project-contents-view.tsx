// SPDX-License-Identifier: Apache-2.0
import { useQuery } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import {
  ArrowRightIcon,
  BrainCircuitIcon,
  ClockIcon,
  CodeXmlIcon,
  DatabaseIcon,
  PlayIcon,
  PlugIcon,
  RadioTowerIcon,
  WorkflowIcon,
  ZapIcon,
  type LucideIcon,
} from 'lucide-react';
import type { ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { asRunStatus, cronOf, type ContractRun } from '@/api/contract';
import { jobsQuery, projectRunsQuery, triggersQuery, workflowsQuery } from '@/api/queries';
import { classifyError, errorDetail, ResourceState, StatusBadge } from '@/components/patterns';
import { WorkloadIcon } from '@/components/ui/tech-icon';
import { adminHref } from '@/features/admin/admin-href';
import { ENDPOINT_TYPES, endpointsQuery } from '@/features/admin/endpoints/endpoint-api';
import { ResourceStatusBadge } from '@/features/admin/shared/status';
import { engineOf, streamsQuery } from '@/features/admin/streams/stream-api';
import { workspacesQuery } from '@/features/admin/workspaces/workspace-api';
import { isWorkspaceType } from '@/features/admin/workspaces/workspace-forms';
import { connectionsQuery, isKnownConnectionType } from '@/features/data/connections/connection-api';
import { connectionHref } from '@/features/data/connections/connection-href';
import { warehousesQuery } from '@/features/data/warehouses/warehouse-api';
import { warehouseEngine, declaredEngine } from '@/features/data/warehouses/warehouse-model';
import { WarehouseStatusBadge } from '@/features/data/warehouses/warehouse-status';
import { JOB_TYPE_REGISTRY } from '@/features/jobs/job-types';
import { isJobType } from '@/features/jobs/types';
import { formatRelative } from '@/lib/format';
import {
  byRecent,
  jobTypeCounts,
  lastRunByJob,
  projectStreams,
  projectWarehouses,
  projectWorkspaces,
  SECTION_PREVIEW,
} from './project-contents';

/**
 * "Project contents" of the overview (feedback from Vincent of 2026-11-06): one section per configured
 * kind of workload — jobs, workflows, triggers, data connections, warehouses and databases, streams,
 * workspaces, endpoints —, each with its counter, its first five rows (name + link, status or last
 * execution) and "See all".
 *
 * ONE list request per kind, under the cache key of the resource screen (opening "See all" re-reads
 * nothing); never one request per row. The last run of a job comes from `GET /projects/{id}/runs`,
 * already read by the page. The last run of a WORKFLOW has no list in the contract
 * (`GET /workflows/{id}/runs` per workflow would be an N+1): the section shows the schedule and the
 * last modification.
 *
 * States: those of the patterns (`ResourceState`), compact; a 501 `feature_disabled` of a disabled kind
 * is "feature unavailable" in ITS section, the rest of the page is shown.
 */
export function ProjectContents({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  return (
    <section aria-labelledby="project-contents-title" className="space-y-3" data-testid="project-contents">
      <h2 id="project-contents-title" className="text-caption text-muted-foreground uppercase">
        {t('projectContents.title')}
      </h2>
      {/* By the room of the page, not of the window: beside the sidebar, two cards need 48rem. */}
      <div className="@container">
        <div className="grid gap-3 @3xl:grid-cols-2 2xl:@3xl:grid-cols-4">
          <JobsSection tenantId={tenantId} projectId={projectId} />
          <WorkflowsSection tenantId={tenantId} projectId={projectId} />
          <TriggersSection tenantId={tenantId} projectId={projectId} />
          <ConnectionsSection tenantId={tenantId} projectId={projectId} />
          <WarehousesSection tenantId={tenantId} projectId={projectId} />
          <StreamsSection tenantId={tenantId} projectId={projectId} />
          <WorkspacesSection tenantId={tenantId} projectId={projectId} />
          <EndpointsSection tenantId={tenantId} projectId={projectId} />
        </div>
      </div>
    </section>
  );
}

type SectionId =
  'jobs' | 'workflows' | 'triggers' | 'connections' | 'warehouses' | 'streams' | 'workspaces' | 'endpoints';

type Row = {
  id: string;
  name: string;
  href: string | undefined;
  icon: ReactNode;
  meta?: ReactNode;
  status?: ReactNode;
};

type SectionProps = {
  id: SectionId;
  icon: LucideIcon;
  allHref: string;
  state: { isPending: boolean; error: unknown };
  rows: Row[];
  /** Known total; `partial`: the list read was only a first page ("20+"). */
  total: number;
  partial?: boolean;
  summary?: ReactNode;
};

function ContentSection({ id, icon: Icon, allHref, state, rows, total, partial, summary }: SectionProps) {
  const { t } = useTranslation();
  const title = t(`projectContents.sections.${id}.title`);
  const shown = rows.slice(0, SECTION_PREVIEW);
  const more = total - shown.length;
  const body = state.error ? (
    <ResourceState
      kind={classifyError(state.error)}
      detail={errorDetail(state.error)}
      error={state.error}
      className="py-6"
    />
  ) : state.isPending ? (
    <ResourceState kind="loading" rows={3} className="p-3" />
  ) : rows.length === 0 ? (
    <ResourceState
      kind="empty"
      title={t(`projectContents.sections.${id}.empty`)}
      description={t(`projectContents.sections.${id}.emptyHelp`)}
      className="py-6"
    />
  ) : (
    <ul className="divide-y" data-testid={`project-contents-${id}-rows`}>
      {shown.map((row) => (
        <li
          key={row.id}
          className="flex min-h-9 items-center gap-2 px-3 py-1.5 text-table"
          data-row-id={row.id}
        >
          <span className="inline-flex shrink-0 text-muted-foreground [&>svg]:size-3.5">{row.icon}</span>
          <span className="grid min-w-0 flex-1">
            {row.href ? (
              <Link
                to={row.href}
                className="truncate font-medium text-foreground underline decoration-muted-foreground/60 underline-offset-2 hover:text-signal-text hover:decoration-signal-text @max-sm:wrap-anywhere @max-sm:whitespace-normal"
              >
                {row.name}
              </Link>
            ) : (
              <span className="truncate font-medium text-foreground @max-sm:wrap-anywhere @max-sm:whitespace-normal">
                {row.name}
              </span>
            )}
            {row.meta && <span className="truncate text-xs text-muted-foreground">{row.meta}</span>}
          </span>
          {row.status && <span className="ml-auto shrink-0 text-right">{row.status}</span>}
        </li>
      ))}
    </ul>
  );
  const unavailable = Boolean(state.error);
  return (
    <section
      aria-labelledby={`project-contents-${id}-title`}
      className="@container flex min-w-0 flex-col overflow-hidden rounded-xl border bg-surface-1"
      data-testid={`project-contents-${id}`}
    >
      <header className="flex h-11 items-center gap-2 border-b px-3">
        <Icon className="size-4 shrink-0 text-muted-foreground" aria-hidden />
        <h3
          id={`project-contents-${id}-title`}
          className="min-w-0 truncate text-body font-semibold text-foreground"
        >
          {title}
        </h3>
        {!state.isPending && !unavailable && (
          <span
            className="rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-2xs text-muted-foreground tabular-nums"
            data-testid={`project-contents-${id}-count`}
            title={t('projectContents.count', { count: total })}
          >
            {partial ? t('projectContents.countPartial', { count: total }) : total}
          </span>
        )}
        <Link
          to={allHref}
          className="ml-auto inline-flex shrink-0 items-center gap-1 text-xs text-muted-foreground underline decoration-muted-foreground/60 underline-offset-2 hover:text-signal-text hover:decoration-signal-text"
          aria-label={t('projectContents.viewAllOf', { what: title })}
          data-testid={`project-contents-${id}-all`}
        >
          {t('projectContents.viewAll')}
          <ArrowRightIcon className="size-3" aria-hidden />
        </Link>
      </header>
      {summary && !state.isPending && !unavailable && rows.length > 0 && (
        <div
          className="flex flex-wrap gap-1 border-b px-3 py-2"
          data-testid={`project-contents-${id}-summary`}
        >
          {summary}
        </div>
      )}
      <div className="min-h-0 flex-1">{body}</div>
      {!state.isPending && !unavailable && more > 0 && (
        <p className="border-t px-3 py-1.5 text-xs text-muted-foreground">
          {t('projectContents.more', { count: more })}
        </p>
      )}
    </section>
  );
}

const queryState = (query: { isPending: boolean; error: unknown }) => ({
  isPending: query.isPending,
  error: query.error,
});

function JobsSection({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const now = new Date();
  const jobs = useQuery(jobsQuery(tenantId, projectId));
  const runs = useQuery(projectRunsQuery(tenantId, projectId));
  const items = jobs.data?.items ?? [];
  const latest = lastRunByJob(runs.data ?? []);
  const lastAt = (id: string | undefined) => (id ? latest.get(id)?.created : undefined);
  const typeLabel = (type: string) => (isJobType(type) ? t(`jobTypes.${type}`) : type);
  const typeIcon = (type: string | undefined) => {
    const known = type && isJobType(type) ? type : 'python';
    return <WorkloadIcon kind="job" type={type} fallback={JOB_TYPE_REGISTRY[known].icon} />;
  };
  const rows: Row[] = [...items].sort(byRecent((job) => lastAt(job.id) ?? job.updated)).map((job) => {
    const type = job.options?.type ?? 'python';
    const run: ContractRun | undefined = job.id ? latest.get(job.id) : undefined;
    return {
      id: job.id ?? '',
      name: job.name ?? job.id ?? '—',
      href: job.id ? `/${tenantId}/projects/${projectId}/jobs/${job.id}` : undefined,
      icon: typeIcon(type),
      meta: typeLabel(type),
      status: run ? (
        <span className="inline-flex items-center gap-1.5">
          <span className="text-2xs text-muted-foreground">
            {run.created ? formatRelative(new Date(run.created), now, i18n.language) : ''}
          </span>
          <StatusBadge status={asRunStatus(run.status)} />
        </span>
      ) : (
        <span className="text-2xs text-muted-foreground">
          {t('projectContents.sections.jobs.noRecentRun')}
        </span>
      ),
    };
  });
  const summary = jobTypeCounts(items).map(([type, count]) => (
    <span
      key={type}
      className="inline-flex items-center gap-1 rounded-md bg-surface-2 px-1.5 py-0.5 text-2xs text-muted-foreground [&>svg]:size-3"
      data-job-type={type}
    >
      {typeIcon(type)}
      {typeLabel(type)}
      <span className="font-mono tabular-nums">{count}</span>
    </span>
  ));
  return (
    <ContentSection
      id="jobs"
      icon={PlayIcon}
      allHref={`/${tenantId}/projects/${projectId}/jobs`}
      state={queryState(jobs)}
      rows={rows}
      total={jobs.data?.total ?? items.length}
      summary={summary}
    />
  );
}

function WorkflowsSection({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const now = new Date();
  // Same key as the workflow list and as the references (`reference-kinds.ts`).
  const workflows = useQuery(workflowsQuery(tenantId, projectId, 0, 200));
  const items = workflows.data?.items ?? [];
  const rows: Row[] = [...items].sort(byRecent((workflow) => workflow.updated)).map((workflow) => {
    const cron = cronOf(workflow.schedule);
    return {
      id: workflow.id ?? '',
      name: workflow.name ?? workflow.id ?? '—',
      href: workflow.id ? `/${tenantId}/projects/${projectId}/workflows/${workflow.id}` : undefined,
      icon: <WorkflowIcon aria-hidden />,
      meta: cron ? (
        <span className="inline-flex items-center gap-1 font-mono">
          <ClockIcon className="size-3" aria-hidden />
          {cron.cron_expression}
        </span>
      ) : (
        t('workflows.manual')
      ),
      status: workflow.updated ? (
        <span className="text-2xs text-muted-foreground">
          {t('projectContents.updated', {
            when: formatRelative(new Date(workflow.updated), now, i18n.language),
          })}
        </span>
      ) : undefined,
    };
  });
  return (
    <ContentSection
      id="workflows"
      icon={WorkflowIcon}
      allHref={`/${tenantId}/projects/${projectId}/workflows`}
      state={queryState(workflows)}
      rows={rows}
      total={workflows.data?.total ?? items.length}
    />
  );
}

function TriggersSection({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t, i18n } = useTranslation();
  const now = new Date();
  const triggers = useQuery(triggersQuery(tenantId, projectId));
  const items = triggers.data ?? [];
  const allHref = `/${tenantId}/projects/${projectId}/triggers`;
  const rows: Row[] = [...items]
    .sort(byRecent((trigger) => trigger.last_fired_at ?? trigger.updated))
    .map((trigger) => ({
      id: trigger.id ?? '',
      name: trigger.name ?? trigger.id ?? '—',
      // A trigger has no page of its own: its row leads to the project list.
      href: allHref,
      icon: <ZapIcon aria-hidden />,
      meta: t(`orchestration.triggers.types.${trigger.type ?? 'webhook'}`, {
        defaultValue: trigger.type ?? '',
      }),
      status: (
        <span className="inline-flex items-center gap-1.5">
          <span className="text-2xs text-muted-foreground">
            {trigger.last_fired_at
              ? formatRelative(new Date(trigger.last_fired_at), now, i18n.language)
              : t('orchestration.triggers.never')}
          </span>
          <StatusBadge status={trigger.enabled === false ? 'skipped' : 'running'} />
        </span>
      ),
    }));
  return (
    <ContentSection
      id="triggers"
      icon={ZapIcon}
      allHref={allHref}
      state={queryState(triggers)}
      rows={rows}
      total={items.length}
    />
  );
}

function ConnectionsSection({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const connections = useQuery(connectionsQuery(tenantId, projectId));
  const items = connections.data ?? [];
  const rows: Row[] = [...items]
    .sort((a, b) => (a.name ?? '').localeCompare(b.name ?? ''))
    .map((connection) => ({
      id: connection.id ?? '',
      name: connection.name ?? connection.id ?? '—',
      href: connection.id ? connectionHref.connection(tenantId, projectId, connection.id) : undefined,
      icon: <WorkloadIcon kind="connection" type={connection.type} />,
      meta: isKnownConnectionType(connection.type)
        ? t(`connections.types.${connection.type}`)
        : (connection.type ?? '—'),
      status: connection.managed ? (
        <span className="text-2xs text-muted-foreground">
          {t('projectContents.sections.connections.managed')}
        </span>
      ) : connection.host ? (
        <span className="font-mono text-2xs text-muted-foreground">
          {connection.port ? `${connection.host}:${connection.port}` : connection.host}
        </span>
      ) : undefined,
    }));
  return (
    <ContentSection
      id="connections"
      icon={PlugIcon}
      allHref={connectionHref.connections(tenantId, projectId)}
      state={queryState(connections)}
      rows={rows}
      total={items.length}
    />
  );
}

function WarehousesSection({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const warehouses = useQuery(warehousesQuery(tenantId, 0));
  // The project connections point to its managed warehouses: same request (and same cache) as the Connections
  // section.
  const connections = useQuery(connectionsQuery(tenantId, projectId));
  const page = warehouses.data;
  const items = projectWarehouses(projectId, page?.items ?? [], connections.data ?? []);
  const rows: Row[] = items.map((warehouse) => {
    const engine = warehouseEngine(warehouse.options?.type);
    return {
      id: warehouse.id ?? '',
      name: warehouse.name ?? warehouse.id ?? '—',
      href: warehouse.id ? `/${tenantId}/sql/${encodeURIComponent(warehouse.id)}` : undefined,
      icon: <WorkloadIcon kind="warehouse" type={warehouse.options?.type} />,
      meta:
        engine === 'unknown'
          ? (declaredEngine(warehouse.options) ?? warehouse.options?.type ?? '—')
          : t(`data.warehouses.engines.${engine}`),
      status: <WarehouseStatusBadge status={warehouse.status} />,
    };
  });
  return (
    <ContentSection
      id="warehouses"
      icon={DatabaseIcon}
      allHref={`/${tenantId}/sql`}
      state={queryState(warehouses)}
      rows={rows}
      total={items.length}
      partial={Boolean(page && page.pages > 1)}
    />
  );
}

function StreamsSection({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const streams = useQuery(streamsQuery(tenantId));
  const connections = useQuery(connectionsQuery(tenantId, projectId));
  const items = projectStreams(projectId, streams.data?.items ?? [], connections.data ?? []);
  const rows: Row[] = items.map((stream) => {
    const engine = engineOf(stream);
    return {
      id: stream.id ?? '',
      name: stream.name ?? stream.id ?? '—',
      href: stream.id ? adminHref.stream(tenantId, stream.id) : undefined,
      icon: <WorkloadIcon kind="stream" type={engine} />,
      meta: engine ? t(`admin.streams.engines.${engine}`) : (stream.type ?? '—'),
      status: <ResourceStatusBadge status={stream.status} />,
    };
  });
  return (
    <ContentSection
      id="streams"
      icon={RadioTowerIcon}
      allHref={adminHref.streams(tenantId)}
      state={queryState(streams)}
      rows={rows}
      total={items.length}
    />
  );
}

function WorkspacesSection({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const workspaces = useQuery(workspacesQuery(tenantId));
  const page = workspaces.data;
  const items = projectWorkspaces(projectId, page?.items ?? []);
  const rows: Row[] = items.map((workspace) => ({
    id: workspace.id ?? '',
    name: workspace.name ?? workspace.id ?? '—',
    href: workspace.id ? adminHref.workspace(tenantId, workspace.id) : undefined,
    icon: <WorkloadIcon kind="workspace" type={workspace.type} />,
    meta: isWorkspaceType(workspace.type)
      ? t(`admin.workspaces.types.${workspace.type}`)
      : (workspace.type ?? '—'),
    status: <ResourceStatusBadge status={workspace.status} />,
  }));
  return (
    <ContentSection
      id="workspaces"
      icon={CodeXmlIcon}
      allHref={adminHref.workspaces(tenantId)}
      state={queryState(workspaces)}
      rows={rows}
      total={items.length}
      partial={Boolean(page && page.pages > 1)}
    />
  );
}

function EndpointsSection({ tenantId, projectId }: { tenantId: string; projectId: string }) {
  const { t } = useTranslation();
  const endpoints = useQuery(endpointsQuery(tenantId, projectId, 0));
  const page = endpoints.data;
  const items = page?.items ?? [];
  const rows: Row[] = items.map((endpoint) => ({
    id: endpoint.id ?? '',
    name: endpoint.name ?? endpoint.id ?? '—',
    href: endpoint.id ? adminHref.endpoint(tenantId, projectId, endpoint.id) : undefined,
    icon: <WorkloadIcon kind="endpoint" type={endpoint.type} />,
    meta: (() => {
      const known = ENDPOINT_TYPES.find((type) => type === endpoint.type);
      return known ? t(`admin.endpoints.types.${known}`) : (endpoint.type ?? '—');
    })(),
    status: <ResourceStatusBadge status={endpoint.status} />,
  }));
  return (
    <ContentSection
      id="endpoints"
      icon={BrainCircuitIcon}
      allHref={adminHref.endpoints(tenantId, projectId)}
      state={queryState(endpoints)}
      rows={rows}
      total={page?.total ?? items.length}
    />
  );
}
