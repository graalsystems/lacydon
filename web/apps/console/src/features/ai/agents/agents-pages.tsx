// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient, type UseQueryResult } from '@tanstack/react-query';
import { useNavigate } from '@tanstack/react-router';
import { BotIcon, CheckIcon, PlusIcon, RotateCcwIcon, ShieldOffIcon, XIcon } from 'lucide-react';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { reauthenticate } from '@/auth/auth-service';
import { useSession } from '@/auth/auth-store';
import {
  asPage,
  Can,
  PageHeader,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  type DetailTab,
  type ListColumn,
} from '@/components/patterns';
import { Badge } from '@/components/ui/badge';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { Spinner } from '@/components/ui/spinner';
import { DeleteAction } from '@/features/access/delete-action';
import { DefinitionList, DefinitionRow } from '@/features/data/definition';
import { ConfirmDialog } from '@/features/security/confirm-dialog';
import { aiHref, asPolicyTab, type AgentsTab, type PolicyTab } from '../ai-href';
import {
  commentFields,
  isoDayKey,
  commentSchema,
  policyDefaults,
  policyFields,
  policySchema,
  policyValuesOf,
  reasonFields,
  reasonSchema,
  toPolicyEdit,
  toPolicyPayload,
} from '../ai-forms';
import { AiProblem, aiProblemText } from '../ai-problem';
import { Count, FilterSelect, Mono, usePartialEdit, When } from '../ai-ui';
import { AgentEventRow, AgentFeed } from './agent-feed';
import {
  agentActivityQuery,
  agentKeys,
  agentPoliciesQuery,
  agentPolicyQuery,
  agentsQuery,
  approvalQuery,
  approvalsQuery,
  approveAgentAction,
  APPROVAL_STATUSES,
  createAgentPolicy,
  deleteAgentPolicy,
  principalName,
  rejectAgentAction,
  restoreAgentPolicy,
  revokeAgentPolicy,
  updateAgentPolicy,
  type AgentApproval,
  type AgentPolicy,
  type AgentPolicyInput,
  type AgentSummary,
  type ApprovalStatus,
} from './agents-api';
import { decideOrReauthenticate, takePendingDecision, type Decision } from './approval-decision';
import { EntityRef } from '@/features/references/entity-ref';

const onProject = (projectId: string) => ({ type: 'project', id: projectId });
const onTenant = (tenantId: string) => ({ type: 'tenant', id: tenantId });

const APPROVAL_VARIANT: Record<
  ApprovalStatus,
  'scheduled' | 'success' | 'destructive' | 'info' | 'secondary'
> = {
  pending: 'scheduled',
  approved: 'success',
  rejected: 'destructive',
  consumed: 'info',
  expired: 'secondary',
};

export function ApprovalStatusBadge({ status }: { status: ApprovalStatus }) {
  const { t } = useTranslation();
  return (
    <Badge variant={APPROVAL_VARIANT[status]} data-testid="approval-status" data-status={status}>
      {t(`ai.approvals.status.${status}`)}
    </Badge>
  );
}

/** Summary of a policy's permissions, in one readable line. */
/** The compute guardrails set, in one line; empty = none. */
function computeLimitsLabel(limits: AgentPolicy['compute_limits']): string {
  if (!limits) return '';
  const parts: string[] = [];
  if (limits.allowed_instance_types)
    parts.push(`instance: ${limits.allowed_instance_types.join('|') || '∅'}`);
  if (limits.allowed_job_types) parts.push(`job: ${limits.allowed_job_types.join('|') || '∅'}`);
  if (limits.max_run_duration_seconds != null) parts.push(`≤ ${limits.max_run_duration_seconds} s`);
  if (limits.max_concurrent_runs != null) parts.push(`≤ ${limits.max_concurrent_runs} runs`);
  if (limits.max_run_cost != null) parts.push(`≤ ${limits.max_run_cost} / run`);
  if (limits.max_daily_cost != null) parts.push(`≤ ${limits.max_daily_cost} / 24 h`);
  return parts.join(' ; ');
}

export function PolicyRights({ policy }: { policy: AgentPolicy | null | undefined }) {
  const { t } = useTranslation();
  if (!policy) return <span className="text-muted-foreground">{t('ai.agents.ungoverned')}</span>;
  const operations = policy.allowed_operations ?? [];
  const approvals = policy.approval_operations ?? [];
  return (
    <span className="inline-flex max-w-md flex-wrap items-center gap-1" data-testid="policy-rights">
      {operations.length === 0 ? (
        <span className="text-2xs text-muted-foreground">{t('ai.policies.allOperations')}</span>
      ) : (
        operations.slice(0, 4).map((operation) => (
          <span
            key={operation}
            className="rounded-md bg-surface-2 px-1.5 py-0.5 font-mono text-2xs text-muted-foreground"
          >
            {operation}
          </span>
        ))
      )}
      {operations.length > 4 && (
        <span className="text-2xs text-muted-foreground">+{operations.length - 4}</span>
      )}
      {approvals.length > 0 && (
        <Badge variant="scheduled" className="h-4 px-1.5">
          {t('ai.policies.approvalsCount', { count: approvals.length })}
        </Badge>
      )}
      {policy.max_requests_per_hour ? (
        <span className="text-2xs text-muted-foreground">
          {t('ai.policies.perHour', { count: policy.max_requests_per_hour })}
        </span>
      ) : null}
      {policy.active_hours ? (
        <span className="text-2xs text-muted-foreground">
          {t('ai.policies.hoursShort', {
            from: policy.active_hours.from ?? 0,
            to: policy.active_hours.to ?? 24,
          })}
        </span>
      ) : null}
    </span>
  );
}

function AgentState({ agent }: { agent: AgentSummary }) {
  const { t } = useTranslation();
  if (agent.revoked) return <Badge variant="destructive">{t('ai.agents.state.revoked')}</Badge>;
  if (agent.governed) return <Badge variant="agent">{t('ai.agents.state.governed')}</Badge>;
  return <Badge variant="secondary">{t('ai.agents.state.ungoverned')}</Badge>;
}

// --- Project → Agents ---------------------------------------------------------------------------

/**
 * Project → "Agents": the agents connected to the tenant (permissions, last call, calls and refusals in the
 * last hour, pending approvals) and the LIVE feed of their calls on this project; "Approvals"
 * tab: the agent requests waiting for a person.
 */
export function ProjectAgentsPage({
  tenantId,
  projectId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  tab: AgentsTab;
  onTabChange: (tab: AgentsTab) => void;
}) {
  const { t } = useTranslation();
  const agents = useQuery(agentsQuery(tenantId));
  const pending = useQuery({ ...approvalsQuery(tenantId, projectId, 'pending'), refetchInterval: 15_000 });
  const tabs: DetailTab[] = [
    {
      id: 'agents',
      label: t('ai.agents.tabs.agents'),
      content: () => <AgentsTabContent tenantId={tenantId} projectId={projectId} agents={agents} />,
    },
    {
      id: 'validations',
      label: t('ai.agents.tabs.validations'),
      badge:
        (pending.data?.length ?? 0) > 0 ? (
          <Badge variant="scheduled" className="ml-1 h-4 px-1.5" data-testid="validations-count">
            {pending.data?.length}
          </Badge>
        ) : undefined,
      content: () => <ValidationsTab tenantId={tenantId} projectId={projectId} agents={agents.data} />,
    },
  ];
  return (
    <ResourceDetailPage
      title={t('ai.agents.title')}
      description={t('ai.agents.subtitle')}
      status={
        <Badge variant="agent" className="gap-1">
          <BotIcon className="size-3" aria-hidden />
          {t('ai.agents.badge')}
        </Badge>
      }
      state={{ isPending: false, found: true }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(next === 'validations' ? 'validations' : 'agents')}
      testId="project-agents"
    />
  );
}

function AgentsTabContent({
  tenantId,
  projectId,
  agents,
}: {
  tenantId: string;
  projectId: string;
  agents: UseQueryResult<AgentSummary[]>;
}) {
  const { t } = useTranslation();
  const columns: ListColumn<AgentSummary>[] = [
    {
      id: 'name',
      header: t('ai.agents.columns.name'),
      sortValue: (agent) => agent.name ?? agent.principal_id ?? '',
      cell: (agent) => (
        <span className="inline-flex items-center gap-2">
          <span className="inline-flex size-6 items-center justify-center rounded-md bg-agent-subtle text-agent">
            <BotIcon className="size-3.5" aria-hidden />
          </span>
          <span className="inline-flex flex-col">
            <span className="font-medium text-foreground">{agent.name ?? agent.principal_id}</span>
            <span className="font-mono text-2xs text-muted-foreground">{agent.principal_id}</span>
          </span>
        </span>
      ),
    },
    { id: 'state', header: t('ai.agents.columns.state'), cell: (agent) => <AgentState agent={agent} /> },
    {
      id: 'rights',
      header: t('ai.agents.columns.rights'),
      cell: (agent) => <PolicyRights policy={agent.policy} />,
    },
    {
      id: 'lastSeen',
      header: t('ai.agents.columns.lastSeen'),
      sortValue: (agent) => agent.last_seen ?? '',
      cell: (agent) => <When value={agent.last_seen} />,
    },
    {
      id: 'calls',
      header: t('ai.agents.columns.calls'),
      align: 'end',
      sortValue: (agent) => agent.calls_last_hour ?? 0,
      cell: (agent) => <Count value={agent.calls_last_hour} />,
    },
    {
      id: 'denied',
      header: t('ai.agents.columns.denied'),
      align: 'end',
      sortValue: (agent) => agent.denied_last_hour ?? 0,
      cell: (agent) =>
        agent.denied_last_hour ? (
          <span className="font-mono text-danger-text">{agent.denied_last_hour}</span>
        ) : (
          <Count value={0} />
        ),
    },
    {
      id: 'pending',
      header: t('ai.agents.columns.pending'),
      align: 'end',
      sortValue: (agent) => agent.pending_approvals ?? 0,
      cell: (agent) =>
        agent.pending_approvals ? (
          <Badge variant="scheduled">{agent.pending_approvals}</Badge>
        ) : (
          <span className="text-muted-foreground">0</span>
        ),
    },
  ];
  return (
    <div className="-mx-6 -mt-5">
      <ResourceListPage<AgentSummary>
        title={t('ai.agents.connected')}
        description={t('ai.agents.connectedSubtitle')}
        state={{ isPending: agents.isPending, error: agents.error, data: asPage(agents.data) }}
        columns={columns}
        rowKey={(agent) => agent.principal_id ?? agent.name ?? ''}
        rowHref={(agent) => (agent.policy?.id ? aiHref.policy(tenantId, agent.policy.id) : undefined)}
        defaultSort={{ columnId: 'lastSeen', direction: 'desc' }}
        empty={{ title: t('ai.agents.empty.title'), description: t('ai.agents.empty.description') }}
        testId="agents-list"
      />
      <AgentFeed tenantId={tenantId} projectId={projectId} agents={agents.data} />
    </div>
  );
}

function ValidationsTab({
  tenantId,
  projectId,
  agents,
}: {
  tenantId: string;
  projectId: string;
  agents: AgentSummary[] | undefined;
}) {
  const { t } = useTranslation();
  const [status, setStatus] = useState<string>('pending');
  const approvals = useQuery({
    ...approvalsQuery(tenantId, projectId, status === 'all' ? undefined : status),
    refetchInterval: 15_000,
  });
  const columns: ListColumn<AgentApproval>[] = [
    {
      id: 'requested',
      header: t('ai.approvals.columns.requested'),
      sortValue: (approval) => approval.requested ?? '',
      cell: (approval) => <When value={approval.requested} />,
    },
    {
      id: 'agent',
      header: t('ai.approvals.columns.agent'),
      cell: (approval) => (
        <span className="text-agent-text">{principalName(agents, approval.principal_id)}</span>
      ),
    },
    {
      id: 'request',
      header: t('ai.approvals.columns.request'),
      cell: (approval) => (
        <span className="inline-flex flex-col">
          <span className="font-mono text-xs text-foreground">
            {approval.method} {approval.path}
          </span>
          <span className="font-mono text-2xs text-muted-foreground">{approval.operation_id ?? ''}</span>
        </span>
      ),
    },
    {
      id: 'summary',
      header: t('ai.approvals.columns.summary'),
      cell: (approval) => (
        <span className="block max-w-80 truncate text-muted-foreground">{approval.summary ?? '—'}</span>
      ),
    },
    {
      id: 'status',
      header: t('ai.approvals.columns.status'),
      cell: (approval) => <ApprovalStatusBadge status={approval.status} />,
    },
    {
      id: 'expires',
      header: t('ai.approvals.columns.expires'),
      cell: (approval) => <When value={approval.expires} />,
    },
  ];
  return (
    <div className="-mx-6 -mt-5">
      <ResourceListPage<AgentApproval>
        title={t('ai.approvals.title')}
        description={t('ai.approvals.subtitle')}
        state={{ isPending: approvals.isPending, error: approvals.error, data: asPage(approvals.data) }}
        columns={columns}
        rowKey={(approval) => approval.id}
        rowHref={(approval) => aiHref.approval(tenantId, projectId, approval.id)}
        serverFilters={
          <FilterSelect
            label={t('ai.approvals.columns.status')}
            value={status}
            options={[
              ...APPROVAL_STATUSES.map((value) => ({ value, label: t(`ai.approvals.status.${value}`) })),
              { value: 'all', label: t('ai.approvals.allStatuses') },
            ]}
            onChange={setStatus}
            testId="approvals-filter-status"
          />
        }
        defaultSort={{ columnId: 'requested', direction: 'desc' }}
        permission={{ permission: '/approval/read', resource: onProject(projectId) }}
        empty={{ title: t('ai.approvals.empty.title'), description: t('ai.approvals.empty.description') }}
        testId="approvals-list"
      />
    </div>
  );
}

// --- Detail of an approval ---------------------------------------------------------------------

/** The frozen body, readable: indented JSON when it is JSON, otherwise as is. */
export function prettyBody(body: string | null | undefined, contentType: string | null | undefined): string {
  if (!body) return '';
  if (contentType && !/json/u.test(contentType)) return body;
  try {
    return JSON.stringify(JSON.parse(body), null, 2);
  } catch {
    return body;
  }
}

/**
 * Detail of an approval: who asks, what (method, path, frozen body), and the decision.
 * Deciding requires a person re-authenticated less than 5 minutes ago: on 401
 * `REAUTHENTICATION_REQUIRED`, the console restarts the realm sign-in and REPLAYS the decision on
 * return (`approval-decision.ts`), without the user having to click again.
 */
export function ApprovalDetailPage({
  tenantId,
  projectId,
  approvalId,
}: {
  tenantId: string;
  projectId: string;
  approvalId: string;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const session = useSession();
  const approval = useQuery(approvalQuery(tenantId, approvalId));
  const agents = useQuery(agentsQuery(tenantId));
  const [deciding, setDeciding] = useState<Decision | undefined>();
  const [state, setState] = useState<{ phase: 'idle' | 'replaying' | 'reauthenticating'; error?: unknown }>({
    phase: 'idle',
  });
  const data = approval.data;

  const run = async (decision: Decision, comment: string) => {
    const outcome = await decideOrReauthenticate({
      pending: { tenantId, approvalId, decision, comment },
      decide: () =>
        decision === 'approve'
          ? approveAgentAction(approvalId, comment)
          : rejectAgentAction(approvalId, comment),
      reauthenticate: () => {
        setState({ phase: 'reauthenticating' });
        return reauthenticate({
          tenantId,
          realm: session?.realm ?? tenantId,
          returnTo: `${window.location.pathname}${window.location.search}${window.location.hash}`,
        });
      },
    });
    if (outcome.kind === 'decided') {
      toast.success(
        t(decision === 'approve' ? 'ai.approvals.decision.approved' : 'ai.approvals.decision.rejected'),
      );
      queryClient.setQueryData(
        agentKeys.approval(tenantId, approvalId),
        (current: AgentApproval | undefined) => ({
          ...current,
          ...outcome.result,
        }),
      );
      await queryClient.invalidateQueries({ queryKey: agentKeys.approvals(tenantId) });
      setDeciding(undefined);
      setState({ phase: 'idle' });
    }
    return outcome;
  };

  // Return from re-authentication: the decision remembered for THIS approval is replayed once.
  const replayed = useRef(false);
  useEffect(() => {
    if (replayed.current || !session) return;
    replayed.current = true;
    const pending = takePendingDecision(tenantId, approvalId);
    if (!pending) return;
    // Deferred by one tick: the screen state does not change during the effect's render.
    queueMicrotask(() => {
      setState({ phase: 'replaying' });
      run(pending.decision, pending.comment).catch((error: unknown) => setState({ phase: 'idle', error }));
    });
    // `run` changes on each render; only the first available session matters.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [session, tenantId, approvalId]);

  const decideGuard = { permission: '/approval/decide', resource: onProject(projectId) };
  const tabs: DetailTab[] = [
    {
      id: 'request',
      label: t('ai.approvals.tabs.request'),
      content: () =>
        data ? (
          <div className="max-w-4xl space-y-5">
            {state.phase !== 'idle' && (
              <p
                role="status"
                className="inline-flex items-center gap-2 rounded-lg border bg-surface-2 px-3 py-2 text-control text-muted-foreground"
                data-testid="approval-phase"
                data-phase={state.phase}
              >
                <Spinner /> {t(`ai.approvals.decision.phase.${state.phase}`)}
              </p>
            )}
            {state.error !== undefined && <AiProblem error={state.error} testId="approval-error" />}
            <DefinitionList testId="approval-summary">
              <DefinitionRow label={t('ai.approvals.columns.agent')}>
                <span className="text-agent-text">{principalName(agents.data, data.principal_id)}</span>
              </DefinitionRow>
              <DefinitionRow label={t('ai.approvals.fields.principal')}>
                <EntityRef tenantId={tenantId} kind="principal" id={data.principal_id} />
              </DefinitionRow>
              <DefinitionRow label={t('ai.approvals.fields.operation')}>
                <Mono>{data.operation_id ?? '—'}</Mono>
              </DefinitionRow>
              <DefinitionRow label={t('ai.approvals.fields.request')}>
                <Mono>
                  {data.method} {data.path}
                  {data.query ? `?${data.query}` : ''}
                </Mono>
              </DefinitionRow>
              <DefinitionRow label={t('ai.approvals.columns.requested')}>
                <When value={data.requested} />
              </DefinitionRow>
              <DefinitionRow label={t('ai.approvals.columns.expires')}>
                <When value={data.expires} />
              </DefinitionRow>
              {data.decided_by && (
                <>
                  <DefinitionRow label={t('ai.approvals.fields.decidedBy')}>
                    <Mono>{data.decided_by}</Mono>
                  </DefinitionRow>
                  <DefinitionRow label={t('ai.approvals.fields.decidedAt')}>
                    <When value={data.decided_at} />
                  </DefinitionRow>
                </>
              )}
              {data.comment && (
                <DefinitionRow label={t('ai.approvals.decision.comment')}>
                  <span className="text-muted-foreground">{data.comment}</span>
                </DefinitionRow>
              )}
              {data.consumed_at && (
                <DefinitionRow label={t('ai.approvals.fields.consumedAt')}>
                  <When value={data.consumed_at} />
                </DefinitionRow>
              )}
            </DefinitionList>
            {data.summary && <p className="text-control text-foreground">{data.summary}</p>}
            {data.body ? (
              <CodeBlock
                code={prettyBody(data.body, data.content_type)}
                label={t('ai.approvals.fields.body', { type: data.content_type ?? '' })}
                maxHeight="max-h-80"
                data-testid="approval-body"
              />
            ) : (
              <p className="text-2xs text-muted-foreground">{t('ai.approvals.fields.noBody')}</p>
            )}
            <p className="text-2xs text-muted-foreground">{t('ai.approvals.decision.rules')}</p>
          </div>
        ) : null,
    },
  ];

  return (
    <>
      <ResourceDetailPage
        title={data?.operation_id ?? t('ai.approvals.detailTitle')}
        description={<span className="font-mono">{approvalId}</span>}
        status={data ? <ApprovalStatusBadge status={data.status} /> : undefined}
        backTo={aiHref.agents(tenantId, projectId)}
        backLabel={t('ai.agents.tabs.validations')}
        state={{
          isPending: approval.isPending,
          error: approval.error,
          found: !approval.isSuccess || Boolean(data?.id),
        }}
        tabs={tabs}
        activeTab="request"
        onTabChange={() => undefined}
        actions={
          data?.status === 'pending' ? (
            <>
              <Can {...decideGuard} mode="disable">
                <Button
                  variant="outline"
                  className="text-danger-text"
                  onClick={() => setDeciding('reject')}
                  disabled={state.phase !== 'idle'}
                  data-testid="approval-reject"
                >
                  <XIcon />
                  {t('ai.approvals.decision.reject')}
                </Button>
              </Can>
              <Can {...decideGuard} mode="disable">
                <Button
                  onClick={() => setDeciding('approve')}
                  disabled={state.phase !== 'idle'}
                  data-testid="approval-approve"
                >
                  <CheckIcon />
                  {t('ai.approvals.decision.approve')}
                </Button>
              </Can>
            </>
          ) : undefined
        }
        testId="approval-detail"
      />
      <Dialog open={deciding !== undefined} onOpenChange={(open) => !open && setDeciding(undefined)}>
        <DialogContent data-testid="approval-dialog">
          <DialogHeader>
            <DialogTitle>
              {deciding === 'reject'
                ? t('ai.approvals.decision.rejectTitle')
                : t('ai.approvals.decision.approveTitle')}
            </DialogTitle>
            <DialogDescription>{t('ai.approvals.decision.reauthHint')}</DialogDescription>
          </DialogHeader>
          {state.phase === 'reauthenticating' ? (
            <p className="inline-flex items-center gap-2 text-control text-muted-foreground" role="status">
              <Spinner /> {t('ai.approvals.decision.phase.reauthenticating')}
            </p>
          ) : (
            <ResourceForm
              mode="create"
              schema={commentSchema()}
              fields={commentFields(t)}
              initialValues={{ comment: '' }}
              submitLabel={
                deciding === 'reject' ? t('ai.approvals.decision.reject') : t('ai.approvals.decision.approve')
              }
              onCreate={async (payload) => {
                if (!deciding) return;
                try {
                  await run(deciding, String((payload as { comment?: string }).comment ?? '').trim());
                } catch (error) {
                  // Explicit refusal (policy author, already decided…): stated and translated on the page.
                  setDeciding(undefined);
                  setState({ phase: 'idle', error });
                }
              }}
              onCancel={() => setDeciding(undefined)}
              testId="approval-form"
            />
          )}
        </DialogContent>
      </Dialog>
    </>
  );
}

// --- Administration → Agents (policies) ------------------------------------------------------

export function PoliciesPage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const policies = useQuery(agentPoliciesQuery(tenantId));
  const columns: ListColumn<AgentPolicy>[] = [
    {
      id: 'name',
      header: t('ai.policies.columns.name'),
      sortValue: (policy) => policy.name,
      cell: (policy) => (
        <span className="inline-flex flex-col">
          <span className="font-medium text-foreground">{policy.name}</span>
          <span className="text-2xs text-muted-foreground">
            <EntityRef tenantId={tenantId} kind="principal" id={policy.principal_id} />
          </span>
        </span>
      ),
    },
    {
      id: 'state',
      header: t('ai.policies.columns.state'),
      cell: (policy) =>
        policy.revoked ? (
          <Badge variant="destructive">{t('ai.agents.state.revoked')}</Badge>
        ) : (
          <Badge variant="success">{t('ai.policies.active')}</Badge>
        ),
    },
    {
      id: 'rights',
      header: t('ai.policies.columns.rights'),
      cell: (policy) => <PolicyRights policy={policy} />,
    },
    {
      id: 'projects',
      header: t('ai.policies.columns.projects'),
      cell: (policy) =>
        (policy.allowed_projects?.length ?? 0) === 0 ? (
          <span className="text-2xs text-muted-foreground">{t('ai.policies.allProjects')}</span>
        ) : (
          <Mono>{policy.allowed_projects?.join(', ')}</Mono>
        ),
    },
    {
      id: 'updated',
      header: t('ai.common.updated'),
      sortValue: (policy) => policy.updated ?? '',
      cell: (policy) => <When value={policy.updated} />,
    },
  ];
  return (
    <ResourceListPage<AgentPolicy>
      title={t('ai.policies.title')}
      description={t('ai.policies.subtitle')}
      state={{ isPending: policies.isPending, error: policies.error, data: asPage(policies.data) }}
      columns={columns}
      rowKey={(policy) => policy.id}
      rowHref={(policy) => aiHref.policy(tenantId, policy.id)}
      search={{
        placeholder: t('ai.policies.searchPlaceholder'),
        text: (policy) =>
          `${policy.name} ${policy.principal_id} ${(policy.allowed_operations ?? []).join(' ')}`,
      }}
      filters={[
        {
          id: 'state',
          label: t('ai.policies.columns.state'),
          options: [
            { value: 'active', label: t('ai.policies.active') },
            { value: 'revoked', label: t('ai.agents.state.revoked') },
          ],
          match: (policy, value) => (value === 'revoked') === Boolean(policy.revoked),
        },
      ]}
      primaryAction={{
        label: t('ai.policies.new'),
        icon: PlusIcon,
        to: aiHref.newPolicy(tenantId),
        permission: '/agent/admin',
        resource: onTenant(tenantId),
      }}
      permission={{ permission: '/agent/read', resource: onTenant(tenantId) }}
      empty={{ title: t('ai.policies.empty.title'), description: t('ai.policies.empty.description') }}
      testId="policies-list"
    />
  );
}

export function PolicyCreatePage({ tenantId }: { tenantId: string }) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  return (
    <div className="mx-auto max-w-3xl space-y-6 px-6 py-5">
      <PageHeader title={t('ai.policies.newTitle')} description={t('ai.policies.newSubtitle')} />
      <ResourceForm
        mode="create"
        schema={policySchema(t, 'create')}
        fields={policyFields(t, 'create')}
        initialValues={policyDefaults()}
        toPayload={toPolicyPayload}
        onCreate={async (payload) => {
          const created = await createAgentPolicy(payload as AgentPolicyInput);
          toast.success(t('ai.policies.created', { name: created.name }));
          await queryClient.invalidateQueries({ queryKey: agentKeys.policies(tenantId) });
          await queryClient.invalidateQueries({ queryKey: agentKeys.agents(tenantId) });
          await navigate({ to: aiHref.policy(tenantId, created.id) });
        }}
        onCancel={() => void navigate({ to: aiHref.policies(tenantId) })}
        permission={{ permission: '/agent/admin', resource: onTenant(tenantId) }}
        testId="policy-form"
      />
    </div>
  );
}

export function PolicyDetailPage({
  tenantId,
  policyId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  policyId: string;
  tab: PolicyTab;
  onTabChange: (tab: PolicyTab) => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const policy = useQuery(agentPolicyQuery(tenantId, policyId));
  const [revoking, setRevoking] = useState(false);
  const [restoring, setRestoring] = useState(false);
  const data = policy.data;
  const admin = { permission: '/agent/admin', resource: onTenant(tenantId) };
  const refresh = async (next: AgentPolicy) => {
    queryClient.setQueryData(agentKeys.policy(tenantId, policyId), next);
    await Promise.all([
      queryClient.invalidateQueries({ queryKey: agentKeys.policies(tenantId) }),
      queryClient.invalidateQueries({ queryKey: agentKeys.agents(tenantId) }),
    ]);
  };
  const edit = usePartialEdit(
    (values) => (data ? toPolicyEdit(data, values) : {}),
    async (partial) => {
      await refresh(await updateAgentPolicy(policyId, partial as AgentPolicyInput));
      toast.success(t('ai.common.saved'));
    },
  );
  const restore = useMutation({
    mutationFn: () => restoreAgentPolicy(policyId),
    onSuccess: async (next) => {
      toast.success(t('ai.policies.restored', { name: next.name }));
      await refresh(next);
    },
    onError: (error) => toast.error(aiProblemText(t, error)),
  });

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('ai.common.tabs.summary'),
      content: () =>
        data ? (
          <div className="max-w-4xl space-y-5">
            {data.revoked && (
              <p
                role="alert"
                className="flex items-start gap-2 rounded-lg border border-danger/30 bg-danger-subtle px-3 py-2 text-control text-danger-text"
                data-testid="policy-revoked"
              >
                <ShieldOffIcon className="mt-0.5 size-4 shrink-0" aria-hidden />
                {t('ai.policies.revokedNotice', {
                  by: data.revoked_by ?? '—',
                  reason: data.revoked_reason ?? '—',
                })}
              </p>
            )}
            <DefinitionList testId="policy-summary">
              <DefinitionRow label={t('ai.policies.fields.principalId')}>
                <EntityRef tenantId={tenantId} kind="principal" id={data.principal_id} />
              </DefinitionRow>
              <DefinitionRow label={t('ai.policies.fields.allowedOperations')}>
                <Mono>{(data.allowed_operations ?? []).join(', ') || t('ai.policies.allOperations')}</Mono>
              </DefinitionRow>
              <DefinitionRow label={t('ai.policies.fields.allowedProjects')}>
                <Mono>{(data.allowed_projects ?? []).join(', ') || t('ai.policies.allProjects')}</Mono>
              </DefinitionRow>
              <DefinitionRow label={t('ai.policies.fields.approvalOperations')}>
                <Mono>{(data.approval_operations ?? []).join(', ') || '—'}</Mono>
              </DefinitionRow>
              <DefinitionRow label={t('ai.policies.fields.maxRequestsPerHour')}>
                {data.max_requests_per_hour ? (
                  <Count value={data.max_requests_per_hour} />
                ) : (
                  t('ai.policies.unlimited')
                )}
              </DefinitionRow>
              <DefinitionRow label={t('ai.policies.fields.computeLimits')}>
                <Mono>{computeLimitsLabel(data.compute_limits) || t('ai.policies.unlimited')}</Mono>
              </DefinitionRow>
              <DefinitionRow label={t('ai.policies.fields.activeHours')}>
                {data.active_hours
                  ? t('ai.policies.hours', {
                      from: data.active_hours.from ?? 0,
                      to: data.active_hours.to ?? 24,
                      days:
                        (data.active_hours.days ?? [])
                          .map((day) => t(`ai.policies.days.${isoDayKey(day)}`))
                          .join(', ') || t('ai.policies.everyDay'),
                    })
                  : t('ai.policies.anyTime')}
              </DefinitionRow>
              <DefinitionRow label={t('ai.policies.fields.createdBy')}>
                <Mono>{data.created_by ?? '—'}</Mono>
              </DefinitionRow>
              <DefinitionRow label={t('ai.common.updated')}>
                <When value={data.updated} />
              </DefinitionRow>
            </DefinitionList>
            {data.description && <p className="text-control text-muted-foreground">{data.description}</p>}
          </div>
        ) : null,
    },
    {
      id: 'definition',
      label: t('ai.common.tabs.definition'),
      ...admin,
      content: () =>
        data ? (
          <div className="max-w-3xl">
            <ResourceForm
              mode="edit"
              original={data}
              schema={policySchema(t, 'edit')}
              fields={policyFields(t, 'edit')}
              initialValues={policyValuesOf(data)}
              toPayload={edit.toPayload}
              onPatch={edit.onPatch}
              testId="policy-definition"
            />
          </div>
        ) : null,
    },
    {
      id: 'activity',
      label: t('ai.policies.tabs.activity'),
      content: () => (data ? <PolicyActivity tenantId={tenantId} principalId={data.principal_id} /> : null),
    },
  ];

  return (
    <>
      <ResourceDetailPage
        title={data?.name ?? policyId}
        description={
          data?.principal_id ? (
            <EntityRef tenantId={tenantId} kind="principal" id={data.principal_id} />
          ) : undefined
        }
        status={
          data ? (
            data.revoked ? (
              <Badge variant="destructive">{t('ai.agents.state.revoked')}</Badge>
            ) : (
              <Badge variant="success">{t('ai.policies.active')}</Badge>
            )
          ) : undefined
        }
        backTo={aiHref.policies(tenantId)}
        backLabel={t('ai.policies.title')}
        state={{
          isPending: policy.isPending,
          error: policy.error,
          found: !policy.isSuccess || Boolean(data?.id),
        }}
        tabs={tabs}
        activeTab={tab}
        onTabChange={(next) => onTabChange(asPolicyTab(next))}
        actions={
          data ? (
            <>
              {data.revoked ? (
                <Can {...admin} mode="disable">
                  <Button variant="outline" onClick={() => setRestoring(true)} data-testid="policy-restore">
                    <RotateCcwIcon />
                    {t('ai.policies.restore')}
                  </Button>
                </Can>
              ) : (
                <Can {...admin} mode="disable">
                  <Button
                    variant="outline"
                    className="text-danger-text"
                    onClick={() => setRevoking(true)}
                    data-testid="policy-revoke"
                  >
                    <ShieldOffIcon />
                    {t('ai.policies.revoke.action')}
                  </Button>
                </Can>
              )}
              <DeleteAction
                label={t('ai.policies.delete')}
                confirm={t('ai.policies.confirmDelete', { name: data.name })}
                deleted={t('ai.policies.deleted', { name: data.name })}
                {...admin}
                remove={() => deleteAgentPolicy(policyId)}
                invalidate={[agentKeys.policies(tenantId), agentKeys.agents(tenantId)]}
                backTo={aiHref.policies(tenantId)}
                testId="policy-delete"
              />
            </>
          ) : undefined
        }
        testId="policy-detail"
      />
      <Dialog open={revoking} onOpenChange={setRevoking}>
        <DialogContent data-testid="policy-revoke-dialog">
          <DialogHeader>
            <DialogTitle>{t('ai.policies.revoke.title', { name: data?.name ?? '' })}</DialogTitle>
            <DialogDescription>{t('ai.policies.revoke.description')}</DialogDescription>
          </DialogHeader>
          <ResourceForm
            mode="create"
            schema={reasonSchema()}
            fields={reasonFields(t)}
            initialValues={{ reason: '' }}
            submitLabel={t('ai.policies.revoke.action')}
            onCreate={async (payload) => {
              const next = await revokeAgentPolicy(
                policyId,
                String((payload as { reason: string }).reason).trim(),
              );
              toast.success(t('ai.policies.revoke.done', { name: next.name }));
              setRevoking(false);
              await refresh(next);
            }}
            onCancel={() => setRevoking(false)}
            testId="policy-revoke-form"
          />
        </DialogContent>
      </Dialog>
      <ConfirmDialog
        open={restoring}
        onOpenChange={setRestoring}
        title={t('ai.policies.restore')}
        description={t('ai.policies.confirmRestore', { name: data?.name ?? '' })}
        confirmLabel={t('ai.policies.restore')}
        pending={restore.isPending}
        onConfirm={() => restore.mutate(undefined, { onSettled: () => setRestoring(false) })}
        testId="policy-restore-dialog"
      />
    </>
  );
}

function PolicyActivity({ tenantId, principalId }: { tenantId: string; principalId: string }) {
  const { t } = useTranslation();
  const agents = useQuery(agentsQuery(tenantId));
  const activity = useQuery(agentActivityQuery(tenantId, { principalId, limit: 50 }));
  if (activity.isPending) return <Spinner />;
  if (activity.error) return <AiProblem error={activity.error} />;
  if ((activity.data?.length ?? 0) === 0)
    return <p className="text-control text-muted-foreground">{t('ai.agents.feed.empty.title')}</p>;
  return (
    <ol className="relative ml-1 max-w-4xl border-l border-border" data-testid="policy-activity">
      {activity.data?.map((event) => (
        <AgentEventRow key={event.id ?? event.created} event={event} agents={agents.data} />
      ))}
    </ol>
  );
}
