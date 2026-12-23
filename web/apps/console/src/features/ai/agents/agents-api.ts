// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Governed agents (ADR 0080 §6) — tag `agent` of `merged.yaml`. A POLICY applies to a machine
 * token of the tenant (identity or application, by its clientId): allowed operations (operationId
 * patterns, `find*`), projects, hourly cap, time windows, operations subject to human
 * APPROVAL. graal-api applies it to every request of that token (`AgentPolicyWebFilter`).
 *
 * Permissions: `/agent/read` (read), `/agent/admin` (write, revoke) on the tenant;
 * `/approval/read` and `/approval/decide` on the project or the tenant. Deciding also requires a
 * person re-authenticated less than 5 minutes ago (401 `REAUTHENTICATION_REQUIRED`, see
 * `approval-decision.ts`), who is neither the author of the policy nor an owner of the identity.
 */
export type AgentActiveHours = { from?: number; to?: number; days?: number[] } | null;

/** Compute guardrails (`AgentComputeLimits` schema): applied when the agent launches a run. */
export type AgentComputeLimits = {
  allowed_instance_types?: string[] | null;
  allowed_job_types?: string[] | null;
  max_run_duration_seconds?: number | null;
  max_concurrent_runs?: number | null;
  max_run_cost?: number | null;
  max_daily_cost?: number | null;
} | null;

export type AgentPolicy = {
  id: string;
  principal_id: string;
  name: string;
  description?: string | null;
  allowed_operations?: string[] | null;
  allowed_projects?: string[] | null;
  max_requests_per_hour?: number | null;
  active_hours?: AgentActiveHours;
  approval_operations?: string[] | null;
  compute_limits?: AgentComputeLimits;
  revoked?: string | null;
  revoked_by?: string | null;
  revoked_reason?: string | null;
  created_by?: string;
  created?: string;
  updated?: string;
};
export type AgentPolicyInput = {
  principal_id?: string;
  name?: string;
  description?: string;
  allowed_operations?: string[] | null;
  allowed_projects?: string[] | null;
  max_requests_per_hour?: number | null;
  active_hours?: AgentActiveHours;
  approval_operations?: string[] | null;
  compute_limits?: AgentComputeLimits;
};

/** `AgentSummary` schema: an agent seen in the last 24 hours, or governed. */
export type AgentSummary = {
  principal_id?: string;
  name?: string;
  governed?: boolean;
  revoked?: boolean;
  policy?: AgentPolicy | null;
  last_seen?: string | null;
  calls_last_hour?: number;
  denied_last_hour?: number;
  pending_approvals?: number;
};

export const APPROVAL_STATUSES = ['pending', 'approved', 'rejected', 'consumed', 'expired'] as const;
export type ApprovalStatus = (typeof APPROVAL_STATUSES)[number];

/** `AgentApproval` schema; `body` (frozen request body) is only returned by the detail. */
export type AgentApproval = {
  id: string;
  principal_id?: string;
  policy_id?: string | null;
  operation_id?: string | null;
  method?: string;
  path?: string;
  query?: string | null;
  project_id?: string | null;
  status: ApprovalStatus;
  summary?: string;
  requested?: string;
  expires?: string;
  decided_by?: string | null;
  decided_at?: string | null;
  comment?: string | null;
  consumed_at?: string | null;
  outcome_status?: number | null;
  content_type?: string | null;
  body?: string | null;
};

export const AGENT_OUTCOMES = ['allowed', 'denied', 'approval_required', 'approved_replay'] as const;
export type AgentOutcome = (typeof AGENT_OUTCOMES)[number];

/** `AgentEvent` schema: a call of a machine token and what governance did with it. */
export type AgentEvent = {
  id?: string;
  principal_id?: string;
  policy_id?: string | null;
  operation_id?: string | null;
  method?: string;
  path?: string;
  project_id?: string | null;
  outcome?: AgentOutcome;
  status?: number;
  reason?: string | null;
  approval_id?: string | null;
  created?: string;
};
export type AgentActivityFilter = {
  principalId?: string | undefined;
  projectId?: string | undefined;
  since?: string | undefined;
  limit?: number;
};

const enc = encodeURIComponent;
const policy = (id: string) => `/agent-policies/${enc(id)}`;
const approval = (id: string) => `/approvals/${enc(id)}`;

export const listAgents = (signal?: AbortSignal) =>
  apiFetch<AgentSummary[]>({ url: '/agents', method: 'GET', signal });

export const listAgentPolicies = (signal?: AbortSignal) =>
  apiFetch<AgentPolicy[]>({ url: '/agent-policies', method: 'GET', signal });
export const getAgentPolicy = (id: string, signal?: AbortSignal) =>
  apiFetch<AgentPolicy>({ url: policy(id), method: 'GET', signal });
export const createAgentPolicy = (input: AgentPolicyInput) =>
  apiFetch<AgentPolicy>({ url: '/agent-policies', method: 'POST', data: input });
export const updateAgentPolicy = (id: string, input: AgentPolicyInput) =>
  apiFetch<AgentPolicy>({ url: policy(id), method: 'PUT', data: input });
export const deleteAgentPolicy = (id: string) => apiFetch<void>({ url: policy(id), method: 'DELETE' });
/** Any request of the agent is rejected (403 `AGENT_REVOKED`) from the next one on, whatever its token. */
export const revokeAgentPolicy = (id: string, reason: string) =>
  apiFetch<AgentPolicy>({ url: `${policy(id)}/revocation`, method: 'POST', data: { reason } });
export const restoreAgentPolicy = (id: string) =>
  apiFetch<AgentPolicy>({ url: `${policy(id)}/revocation`, method: 'DELETE' });

export const listApprovals = (
  filter: { status?: string | undefined; projectId?: string | undefined },
  signal?: AbortSignal,
) =>
  apiFetch<AgentApproval[]>({
    url: '/approvals',
    method: 'GET',
    params: { status: filter.status, project_id: filter.projectId },
    signal,
  });
export const getApproval = (id: string, signal?: AbortSignal) =>
  apiFetch<AgentApproval>({ url: approval(id), method: 'GET', signal });
export const approveAgentAction = (id: string, comment?: string) =>
  apiFetch<AgentApproval>({
    url: `${approval(id)}/approve`,
    method: 'POST',
    data: comment ? { comment } : {},
  });
export const rejectAgentAction = (id: string, comment?: string) =>
  apiFetch<AgentApproval>({
    url: `${approval(id)}/reject`,
    method: 'POST',
    data: comment ? { comment } : {},
  });

export const listAgentActivity = (filter: AgentActivityFilter, signal?: AbortSignal) =>
  apiFetch<AgentEvent[]>({
    url: '/agent-activity',
    method: 'GET',
    params: {
      principal_id: filter.principalId,
      project_id: filter.projectId,
      since: filter.since,
      limit: filter.limit ?? 50,
    },
    signal,
  });

export const agentKeys = {
  agents: (tenant: string) => [tenant, 'agents'] as const,
  policies: (tenant: string) => [tenant, 'agent-policies'] as const,
  policy: (tenant: string, id: string) => [tenant, 'agent-policies', id] as const,
  approvals: (tenant: string) => [tenant, 'approvals'] as const,
  approvalList: (tenant: string, projectId: string | undefined, status: string | undefined) =>
    [tenant, 'approvals', 'list', projectId ?? '', status ?? ''] as const,
  approval: (tenant: string, id: string) => [tenant, 'approvals', id] as const,
  activity: (tenant: string, filter: AgentActivityFilter) =>
    [tenant, 'agent-activity', filter.projectId ?? '', filter.principalId ?? '', filter.limit ?? 50] as const,
};

export const agentsQuery = (tenant: string) =>
  queryOptions({ queryKey: agentKeys.agents(tenant), queryFn: ({ signal }) => listAgents(signal) });
export const agentPoliciesQuery = (tenant: string) =>
  queryOptions({ queryKey: agentKeys.policies(tenant), queryFn: ({ signal }) => listAgentPolicies(signal) });
export const agentPolicyQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: agentKeys.policy(tenant, id),
    queryFn: ({ signal }) => getAgentPolicy(id, signal),
  });
export const approvalsQuery = (tenant: string, projectId: string | undefined, status: string | undefined) =>
  queryOptions({
    queryKey: agentKeys.approvalList(tenant, projectId, status),
    queryFn: ({ signal }) => listApprovals({ projectId, status }, signal),
  });
export const approvalQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: agentKeys.approval(tenant, id),
    queryFn: ({ signal }) => getApproval(id, signal),
  });
export const agentActivityQuery = (tenant: string, filter: AgentActivityFilter) =>
  queryOptions({
    queryKey: agentKeys.activity(tenant, filter),
    queryFn: ({ signal }) => listAgentActivity(filter, signal),
  });

/** Readable name of a principal: that of the known agent, otherwise its clientId. */
export function principalName(agents: readonly AgentSummary[] | undefined, principalId: string | undefined) {
  if (!principalId) return '—';
  return agents?.find((agent) => agent.principal_id === principalId)?.name ?? principalId;
}
