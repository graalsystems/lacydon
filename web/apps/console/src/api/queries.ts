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
  listPermissions,
  listProjectRuns,
  listProjects,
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
 * Clés de cache : toujours préfixées par le tenant. Changer d'organisation change de realm ET de
 * jeu de données — deux tenants ne doivent jamais partager une entrée de cache.
 */
export const queryKeys = {
  tenants: () => ['tenants'] as const,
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
  // Sous la clé du workflow : l'invalider (enregistrement, restauration) relit aussi l'historique.
  workflowRevisions: (tenant: string, workflowId: string) =>
    [tenant, 'workflow', workflowId, 'revisions'] as const,
  workflowRevision: (tenant: string, workflowId: string, revision: number) =>
    [tenant, 'workflow', workflowId, 'revisions', revision] as const,
  workflowRun: (tenant: string, workflowId: string, runId: string) =>
    [tenant, 'workflow', workflowId, 'run', runId] as const,
  workflowRunEvents: (tenant: string, workflowId: string, runId: string) =>
    [tenant, 'workflow', workflowId, 'run', runId, 'events'] as const,
  roles: (tenant: string) => [tenant, 'roles'] as const,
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
 * Suivi d'un run en cours. Le legacy rafraîchissait les événements d'un run de workflow toutes
 * les 5 s (`timer(0, 5000)` dans `workflow-run-details.component.ts`) : on garde la cadence, mais
 * seulement tant que le run n'est pas dans un état terminal — un run fini n'est plus interrogé.
 */
export const LIVE_POLL_MS = 5_000;

const TERMINAL: readonly RunStatus[] = ['succeeded', 'failed', 'cancelled', 'skipped'];
/**
 * Passe par `asRunStatus` : l'API rend `complete` (et non `succeeded`) pour un run réussi. Comparé
 * au statut brut, un run terminé restait « en cours » et la page relisait run et journal toutes les
 * 5 s, sans fin.
 */
export const isTerminal = (status: string | undefined): boolean =>
  typeof status === 'string' && TERMINAL.includes(asRunStatus(status));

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
    // Le curseur X-Cursor est conservé pour le suivi incrémental (J3) ; ici on lit tout le journal.
    queryFn: ({ signal }) => getRunLogs(jobId, runId, undefined, signal),
  });

export const runEventsQuery = (tenant: string, jobId: string, runId: string) =>
  queryOptions({
    queryKey: queryKeys.runEvents(tenant, jobId, runId),
    queryFn: ({ signal }) => listRunEvents(jobId, runId, signal),
  });

/**
 * Une série de métriques d'un run. Métriques coupées en v1 (501) : on ne retente pas une fonction
 * désactivée, comme pour les coûts.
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

/** Droits effectifs d'un principal sur une ressource — consommé par le pattern `Can`. */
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

/** Coûts : coupés en v1 (501 `feature_disabled`). On ne retente pas une fonction désactivée. */

export const instanceTypesQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.instanceTypes(tenant),
    queryFn: ({ signal }) => listInstanceTypes(signal),
    staleTime: 5 * 60_000,
  });

/** Infrastructures d'exécution du tenant : lues au moment de lancer un run, puis gardées 5 min. */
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

/** ADR 0102 §6 : l'historique des définitions, et une révision avec sa définition. */
export const workflowRevisionsQuery = (tenant: string, workflowId: string) =>
  queryOptions({
    queryKey: queryKeys.workflowRevisions(tenant, workflowId),
    queryFn: ({ signal }) => listWorkflowRevisions(workflowId, signal),
  });

export const workflowRevisionQuery = (tenant: string, workflowId: string, revision: number) =>
  queryOptions({
    queryKey: queryKeys.workflowRevision(tenant, workflowId, revision),
    queryFn: ({ signal }) => getWorkflowRevision(workflowId, revision, signal),
    // Une révision écrite ne change plus.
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

/** `GET /graphs/{graphId}` — graphe ouvert dans l'éditeur bas-code. */
export const graphQuery = (tenant: string, graphId: string) =>
  queryOptions({
    queryKey: queryKeys.graph(tenant, graphId),
    queryFn: ({ signal }) => getGraph(graphId, signal),
  });

// --- gouvernance (acte 7b) ---------------------------------------------------

export const rolesQuery = (tenant: string) =>
  queryOptions({ queryKey: queryKeys.roles(tenant), queryFn: ({ signal }) => listRoles(signal) });

export const roleQuery = (tenant: string, roleId: string) =>
  queryOptions({
    queryKey: queryKeys.role(tenant, roleId),
    queryFn: ({ signal }) => getRole(roleId, signal),
  });

export const rolePermissionsQuery = (tenant: string, roleId: string) =>
  queryOptions({
    queryKey: queryKeys.rolePermissions(tenant, roleId),
    queryFn: ({ signal }) => listRolePermissions(roleId, signal),
    staleTime: 60_000,
  });

/** Toutes les affectations du tenant ; les écrans filtrent en mémoire (par rôle, par principal). */
export const assignmentsQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.assignments(tenant),
    queryFn: ({ signal }) => listAssignments(undefined, signal),
  });

/** Identités machine (jetons d'agent) : sert à reconnaître un agent dans le journal d'audit. */
export const identitiesQuery = (tenant: string) =>
  queryOptions({
    queryKey: queryKeys.identities(tenant),
    queryFn: ({ signal }) => listIdentities(signal),
    staleTime: 60_000,
  });

export const auditLogsQuery = (tenant: string) =>
  queryOptions({ queryKey: queryKeys.auditLogs(tenant), queryFn: ({ signal }) => listAuditLogs(signal) });

/**
 * Notifications de l'utilisateur courant. Le chemin nominal est le websocket `/push`
 * (`useNotificationsPush`, `api/push.ts`) : chaque message relit cette requête. Tant qu'il est
 * ouvert, on n'interroge PAS ; s'il tombe ou n'a jamais pu s'ouvrir (mocks, module coupé, proxy),
 * repli sur l'interrogation toutes les `NOTIFICATIONS_POLL_MS` — ce qui allumait seul le badge
 * « Agent » de l'acte 7 jusqu'au 2026-10-03 (J3-13). Un 401 (jeton machine) ou un 501 ne sont pas
 * retentés : la cloche reste vide, l'écran ne rougit pas.
 */
export const NOTIFICATIONS_POLL_MS = 4_000;

export const notificationsQuery = (tenant: string, enabled = true) =>
  queryOptions({
    queryKey: queryKeys.notifications(tenant),
    queryFn: ({ signal }) => listNotifications(signal),
    enabled,
    retry: false,
    refetchInterval: () => (isPushLive(tenant) ? false : NOTIFICATIONS_POLL_MS),
    refetchIntervalInBackground: false,
  });

// --- orchestration (2026-10-10) ------------------------------------------------

/** Tentatives d'étape d'un run de workflow : relues comme les événements, tant que le run tourne. */
export const workflowRunStepsQuery = (tenant: string, workflowId: string, runId: string) =>
  queryOptions({
    queryKey: queryKeys.workflowRunSteps(tenant, workflowId, runId),
    queryFn: ({ signal }) => listWorkflowRunSteps(workflowId, runId, signal),
  });

/** Un backfill en cours progresse seul (un run lancé à la fois, ou `max_parallel`) : on relit. */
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
