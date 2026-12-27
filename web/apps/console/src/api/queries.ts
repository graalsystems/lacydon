// SPDX-License-Identifier: Apache-2.0
import { queryOptions } from '@tanstack/react-query';
import { isPushLive } from './push-state';
import {
  getCurrentUser,
  getGraph,
  getJob,
  getJobStats,
  listJobNotificationDeliveries,
  getProject,
  getProjectStats,
  getRole,
  getRun,
  getRunLogs,
  getRunMetrics,
  getWorkflow,
  getWorkflowRun,
  getWorkflowStats,
  getWorkflowRevision,
  listJobRuns,
  listJobs,
  listGraphs,
  listAssignments,
  listAuditLogs,
  listIdentities,
  listInfrastructures,
  listInstanceTypes,
  listNotifications,
  listPlatformModules,
  listPermissions,
  listProjectRuns,
  listProjects,
  listPermissionCatalogue,
  listRolePermissions,
  listRoles,
  listRunEvents,
  listRunFiles,
  listTenants,
  listWorkflowRunEvents,
  listWorkflowRuns,
  listWorkflows,
  listBackfills,
  listTriggerEvents,
  listTriggers,
  listWorkflowRunSteps,
  listWorkflowRevisions,
  getTrigger,
  asRunStatus,
  type BackfillKind,
} from './contract';
import type { RunStatus } from '@/components/patterns/status-badge';

/**
 * Cache keys: always prefixed by the tenant. Switching organization switches both realm AND
 * data set — two tenants must never share a cache entry.
 */
export const queryKeys = {
  tenants: () => ['tenants'] as const,
  platformModules: (tenant: string) => [tenant, 'platform-modules'] as const,
  projects: (tenant: string) => [tenant, 'projects'] as const,
  project: (tenant: string, projectId: string) => [tenant, 'project', projectId] as const,
  projectStats: (tenant: string, projectId: string) => [tenant, 'project', projectId, 'stats'] as const,
  projectRuns: (tenant: string, projectId: string) => [tenant, 'project', projectId, 'runs'] as const,
  jobs: (tenant: string, projectId: string, page: number) =>
    [tenant, 'project', projectId, 'jobs', page] as const,
  jobRuns: (tenant: string, jobId: string) => [tenant, 'job', jobId, 'runs'] as const,
  run: (tenant: string, jobId: string, runId: string) => [tenant, 'job', jobId, 'run', runId] as const,
  runLogs: (tenant: string, jobId: string, runId: string) =>
    [tenant, 'job', jobId, 'run', runId, 'logs'] as const,
  runEvents: (tenant: string, jobId: string, runId: string) =>
    [tenant, 'job', jobId, 'run', runId, 'events'] as const,
  runMetric: (tenant: string, jobId: string, runId: string, metric: string) =>
    [tenant, 'job', jobId, 'run', runId, 'metrics', metric] as const,
  runFiles: (tenant: string, jobId: string, runId: string) =>
    [tenant, 'job', jobId, 'run', runId, 'files'] as const,
  me: (tenant: string) => [tenant, 'me'] as const,
  permissions: (tenant: string, resourceType: string, resourceId: string, principalId: string) =>
    [tenant, 'permissions', resourceType, resourceId, principalId] as const,
  job: (tenant: string, jobId: string) => [tenant, 'job', jobId] as const,
  jobStats: (tenant: string, jobId: string) => [tenant, 'job', jobId, 'stats'] as const,
  jobNotificationDeliveries: (tenant: string, jobId: string) =>
    [tenant, 'job', jobId, 'notification-deliveries'] as const,
  workflows: (tenant: string, projectId: string, page: number) =>
    [tenant, 'project', projectId, 'workflows', page] as const,
  instanceTypes: (tenant: string) => [tenant, 'instance-types'] as const,
  infrastructures: (tenant: string) => [tenant, 'infrastructures'] as const,
  graphs: (tenant: string) => [tenant, 'graphs'] as const,
  graph: (tenant: string, graphId: string) => [tenant, 'graph', graphId] as const,
  workflow: (tenant: string, workflowId: string) => [tenant, 'workflow', workflowId] as const,
  workflowStats: (tenant: string, workflowId: string) => [tenant, 'workflow', workflowId, 'stats'] as const,
  workflowRuns: (tenant: string, workflowId: string) => [tenant, 'workflow', workflowId, 'runs'] as const,
  // Under the workflow key: invalidating it (save, restore) also re-reads the history.
  workflowRevisions: (tenant: string, workflowId: string) =>
    [tenant, 'workflow', workflowId, 'revisions'] as const,
  workflowRevision: (tenant: string, workflowId: string, revision: number) =>
    [tenant, 'workflow', workflowId, 'revisions', revision] as const,
  workflowRun: (tenant: string, workflowId: string, runId: string) =>
    [tenant, 'workflow', workflowId, 'run', runId] as const,
  workflowRunEvents: (tenant: string, workflowId: string, runId: string) =>
    [tenant, 'workflow', workflowId, 'run', runId, 'events'] as const,
  roles: (tenant: string) => [tenant, 'roles'] as const,
  permissionCatalogue: (tenant: string) => [tenant, 'permission-catalogue'] as const,
  role: (tenant: string, roleId: string) => [tenant, 'role', roleId] as const,
  rolePermissions: (tenant: string, roleId: string) => [tenant, 'role', roleId, 'permissions'] as const,
  assignments: (tenant: string) => [tenant, 'assignments'] as const,
  auditLogs: (tenant: string) => [tenant, 'auditlogs'] as const,
  identities: (tenant: string) => [tenant, 'identities'] as const,
  notifications: (tenant: string) => [tenant, 'notifications'] as const,
  // Orchestration (2026-10-10).
  workflowRunSteps: (tenant: string, workflowId: string, runId: string) =>
    [tenant, 'workflow', workflowId, 'run', runId, 'steps'] as const,
  backfills: (tenant: string, kind: BackfillKind, targetId: string) =>
    [tenant, kind, targetId, 'backfills'] as const,
  triggers: (tenant: string, projectId: string) => [tenant, 'project', projectId, 'triggers'] as const,
  trigger: (tenant: string, triggerId: string) => [tenant, 'trigger', triggerId] as const,
  triggerEvents: (tenant: string, triggerId: string) => [tenant, 'trigger', triggerId, 'events'] as const,
};

/**
 * Tracking of a running run. The legacy refreshed the events of a workflow run every
 * 5 s (`timer(0, 5000)` in `workflow-run-details.component.ts`): we keep the pace, but
 * only while the run is not in a terminal state — a finished run is no longer polled.
 */
export const LIVE_POLL_MS = 5_000;

const TERMINAL: readonly RunStatus[] = ['succeeded', 'failed', 'cancelled', 'skipped'];
/**
 * Goes through `asRunStatus`: the API returns `complete` (not `succeeded`) for a successful run. Compared
 * with the raw status, a finished run stayed "running" and the page re-read run and log every
 * 5 s, endlessly.
 */
export const isTerminal = (status: string | undefined): boolean =>
  typeof status === 'string' && TERMINAL.includes(asRunStatus(status));

/** The loaded modules only change when the server restarts: no refetch on each screen. */
export const platformModulesQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.platformModules(tenant),
    queryFn: ({ signal }) => listPlatformModules(signal),
    staleTime: 5 * 60_000,
  });

export const tenantsQuery = () =>
  queryOptions({ queryKey: queryKeys.tenants(), queryFn: ({ signal }) => listTenants(signal) });

export const projectsQuery = (tenant: string) =>
  queryOptions({ queryKey: queryKeys.projects(tenant), queryFn: ({ signal }) => listProjects(signal) });

export const projectQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: queryKeys.project(tenant, projectId),
    queryFn: ({ signal }) => getProject(projectId, signal),
  });

export const projectStatsQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: queryKeys.projectStats(tenant, projectId),
    queryFn: ({ signal }) => getProjectStats(projectId, signal),
  });

export const projectRunsQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: queryKeys.projectRuns(tenant, projectId),
    queryFn: ({ signal }) => listProjectRuns(projectId, signal),
  });

export const jobsQuery = (tenant: string, projectId: string, page = 0, size = 200) =>
  queryOptions({
    queryKey: queryKeys.jobs(tenant, projectId, page),
    queryFn: ({ signal }) => listJobs(projectId, { page, size }, signal),
  });

export const jobRunsQuery = (tenant: string, jobId: string) =>
  queryOptions({
    queryKey: queryKeys.jobRuns(tenant, jobId),
    queryFn: ({ signal }) => listJobRuns(jobId, signal),
  });

export const runQuery = (tenant: string, jobId: string, runId: string) =>
  queryOptions({
    queryKey: queryKeys.run(tenant, jobId, runId),
    queryFn: ({ signal }) => getRun(jobId, runId, signal),
  });

export const runLogsQuery = (tenant: string, jobId: string, runId: string) =>
  queryOptions({
    queryKey: queryKeys.runLogs(tenant, jobId, runId),
    // The X-Cursor cursor is kept for incremental tracking (J3); here we read the whole log.
    queryFn: ({ signal }) => getRunLogs(jobId, runId, undefined, signal),
  });

export const runEventsQuery = (tenant: string, jobId: string, runId: string) =>
  queryOptions({
    queryKey: queryKeys.runEvents(tenant, jobId, runId),
    queryFn: ({ signal }) => listRunEvents(jobId, runId, signal),
  });

/**
 * A metrics series of a run. Metrics switched off in v1 (501): a disabled feature is not
 * retried, as for costs.
 */
export const runMetricQuery = (
  tenant: string,
  jobId: string,
  runId: string,
  metric: string,
  window: { from?: string | undefined; to?: string | undefined },
) =>
  queryOptions({
    queryKey: queryKeys.runMetric(tenant, jobId, runId, metric),
    queryFn: ({ signal }) => getRunMetrics(jobId, runId, { metric, ...window }, signal),
    retry: false,
  });

export const runFilesQuery = (tenant: string, jobId: string, runId: string) =>
  queryOptions({
    queryKey: queryKeys.runFiles(tenant, jobId, runId),
    queryFn: ({ signal }) => listRunFiles(jobId, runId, signal),
  });

export const currentUserQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.me(tenant),
    queryFn: ({ signal }) => getCurrentUser(signal),
    retry: false,
    staleTime: 5 * 60_000,
  });

/** Effective permissions of a principal on a resource — consumed by the `Can` pattern. */
export const permissionsQuery = (
  tenant: string,
  resourceType: string,
  resourceId: string,
  principalType: string,
  principalId: string,
) =>
  queryOptions({
    queryKey: queryKeys.permissions(tenant, resourceType, resourceId, principalId),
    queryFn: ({ signal }) => listPermissions(resourceType, resourceId, principalType, principalId, signal),
  });

export const jobQuery = (tenant: string, jobId: string) =>
  queryOptions({ queryKey: queryKeys.job(tenant, jobId), queryFn: ({ signal }) => getJob(jobId, signal) });

export const jobNotificationDeliveriesQuery = (tenant: string, jobId: string) =>
  queryOptions({
    queryKey: queryKeys.jobNotificationDeliveries(tenant, jobId),
    queryFn: ({ signal }) => listJobNotificationDeliveries(jobId, signal),
  });

export const jobStatsQuery = (tenant: string, jobId: string) =>
  queryOptions({
    queryKey: queryKeys.jobStats(tenant, jobId),
    queryFn: ({ signal }) => getJobStats(jobId, signal),
  });

export const workflowsQuery = (tenant: string, projectId: string, page = 0, size = 20) =>
  queryOptions({
    queryKey: queryKeys.workflows(tenant, projectId, page),
    queryFn: ({ signal }) => listWorkflows(projectId, { page, size }, signal),
  });

/** Costs: switched off in v1 (501 `feature_disabled`). A disabled feature is not retried. */

export const instanceTypesQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.instanceTypes(tenant),
    queryFn: ({ signal }) => listInstanceTypes(signal),
    staleTime: 5 * 60_000,
  });

/** The tenant's execution infrastructures: read when launching a run, then kept 5 min. */
export const infrastructuresQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.infrastructures(tenant),
    queryFn: ({ signal }) => listInfrastructures(signal),
    staleTime: 5 * 60_000,
  });

export const graphsQuery = (tenant: string) =>
  queryOptions({ queryKey: queryKeys.graphs(tenant), queryFn: ({ signal }) => listGraphs(signal) });

export const workflowQuery = (tenant: string, workflowId: string) =>
  queryOptions({
    queryKey: queryKeys.workflow(tenant, workflowId),
    queryFn: ({ signal }) => getWorkflow(workflowId, signal),
  });

export const workflowStatsQuery = (tenant: string, workflowId: string) =>
  queryOptions({
    queryKey: queryKeys.workflowStats(tenant, workflowId),
    queryFn: ({ signal }) => getWorkflowStats(workflowId, signal),
  });

export const workflowRunsQuery = (tenant: string, workflowId: string) =>
  queryOptions({
    queryKey: queryKeys.workflowRuns(tenant, workflowId),
    queryFn: ({ signal }) => listWorkflowRuns(workflowId, signal),
  });

/** ADR 0102 §6: the history of definitions, and a revision with its definition. */
export const workflowRevisionsQuery = (tenant: string, workflowId: string) =>
  queryOptions({
    queryKey: queryKeys.workflowRevisions(tenant, workflowId),
    queryFn: ({ signal }) => listWorkflowRevisions(workflowId, signal),
  });

export const workflowRevisionQuery = (tenant: string, workflowId: string, revision: number) =>
  queryOptions({
    queryKey: queryKeys.workflowRevision(tenant, workflowId, revision),
    queryFn: ({ signal }) => getWorkflowRevision(workflowId, revision, signal),
    // A written revision never changes.
    staleTime: Infinity,
  });

export const workflowRunQuery = (tenant: string, workflowId: string, runId: string) =>
  queryOptions({
    queryKey: queryKeys.workflowRun(tenant, workflowId, runId),
    queryFn: ({ signal }) => getWorkflowRun(workflowId, runId, signal),
  });

export const workflowRunEventsQuery = (tenant: string, workflowId: string, runId: string) =>
  queryOptions({
    queryKey: queryKeys.workflowRunEvents(tenant, workflowId, runId),
    queryFn: ({ signal }) => listWorkflowRunEvents(workflowId, runId, signal),
  });

/** `GET /graphs/{graphId}` — graph opened in the low-code editor. */
export const graphQuery = (tenant: string, graphId: string) =>
  queryOptions({
    queryKey: queryKeys.graph(tenant, graphId),
    queryFn: ({ signal }) => getGraph(graphId, signal),
  });

// --- governance (act 7b) ---------------------------------------------------

export const rolesQuery = (tenant: string) =>
  queryOptions({ queryKey: queryKeys.roles(tenant), queryFn: ({ signal }) => listRoles(signal) });

export const roleQuery = (tenant: string, roleId: string) =>
  queryOptions({
    queryKey: queryKeys.role(tenant, roleId),
    queryFn: ({ signal }) => getRole(roleId, signal),
  });

export const permissionCatalogueQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.permissionCatalogue(tenant),
    queryFn: ({ signal }) => listPermissionCatalogue(signal),
    staleTime: 5 * 60_000,
  });

export const rolePermissionsQuery = (tenant: string, roleId: string) =>
  queryOptions({
    queryKey: queryKeys.rolePermissions(tenant, roleId),
    queryFn: ({ signal }) => listRolePermissions(roleId, signal),
    staleTime: 60_000,
  });

/** All the tenant's assignments; screens filter in memory (by role, by principal). */
export const assignmentsQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.assignments(tenant),
    queryFn: ({ signal }) => listAssignments(undefined, signal),
  });

/** Machine identities (agent tokens): used to recognize an agent in the audit log. */
export const identitiesQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.identities(tenant),
    queryFn: ({ signal }) => listIdentities(signal),
    staleTime: 60_000,
  });

export const auditLogsQuery = (tenant: string) =>
  queryOptions({ queryKey: queryKeys.auditLogs(tenant), queryFn: ({ signal }) => listAuditLogs(signal) });

/**
 * Notifications of the current user. The nominal path is the `/push` websocket
 * (`useNotificationsPush`, `api/push.ts`): each message re-reads this query. While it is
 * open, we do NOT poll; if it drops or could never open (mocks, switched-off module, proxy),
 * fall back to polling every `NOTIFICATIONS_POLL_MS` — which alone lit the "Agent"
 * badge of act 7 until 2026-10-03 (J3-13). A 401 (machine token) or a 501 are not
 * retried: the bell stays empty, the screen does not turn red.
 */
export const NOTIFICATIONS_POLL_MS = 4_000;

/** How many the bell loads: the server's default, asked for so that the bell knows when it is full. */
export const NOTIFICATIONS_WINDOW = 20;

/** `size` above the server's default: its own cache entry, under the same key prefix. */
export const notificationsQuery = (tenant: string, enabled = true, size?: number) =>
  queryOptions({
    queryKey: size ? [...queryKeys.notifications(tenant), size] : queryKeys.notifications(tenant),
    queryFn: ({ signal }) => listNotifications(signal, size ?? NOTIFICATIONS_WINDOW),
    enabled,
    retry: false,
    refetchInterval: () => (isPushLive(tenant) ? false : NOTIFICATIONS_POLL_MS),
    refetchIntervalInBackground: false,
  });

// --- orchestration (2026-10-10) ------------------------------------------------

/** Step attempts of a workflow run: re-read like events, while the run is running. */
export const workflowRunStepsQuery = (tenant: string, workflowId: string, runId: string) =>
  queryOptions({
    queryKey: queryKeys.workflowRunSteps(tenant, workflowId, runId),
    queryFn: ({ signal }) => listWorkflowRunSteps(workflowId, runId, signal),
  });

/** A running backfill progresses on its own (one run launched at a time, or `max_parallel`): we re-read. */
export const backfillsQuery = (tenant: string, kind: BackfillKind, targetId: string) =>
  queryOptions({
    queryKey: queryKeys.backfills(tenant, kind, targetId),
    queryFn: ({ signal }) => listBackfills(kind, targetId, signal),
    refetchInterval: (query) =>
      (query.state.data ?? []).some((backfill) => backfill.status === 'running') ? LIVE_POLL_MS : false,
  });

export const triggersQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: queryKeys.triggers(tenant, projectId),
    queryFn: ({ signal }) => listTriggers(projectId, signal),
  });

export const triggerQuery = (tenant: string, triggerId: string) =>
  queryOptions({
    queryKey: queryKeys.trigger(tenant, triggerId),
    queryFn: ({ signal }) => getTrigger(triggerId, signal),
  });

export const triggerEventsQuery = (tenant: string, triggerId: string) =>
  queryOptions({
    queryKey: queryKeys.triggerEvents(tenant, triggerId),
    queryFn: ({ signal }) => listTriggerEvents(triggerId, signal),
  });
