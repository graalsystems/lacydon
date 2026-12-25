// SPDX-License-Identifier: Apache-2.0
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { Link, useNavigate } from '@tanstack/react-router';
import type { JsonPatchOperation } from '@graal/api';
import {
  CalendarClockIcon,
  MoreHorizontalIcon,
  PencilIcon,
  PlayIcon,
  Trash2Icon,
  WorkflowIcon,
  XIcon,
} from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import {
  asRunStatus,
  createWorkflowRun,
  cronOf,
  deleteWorkflow,
  patchWorkflow,
  scheduleFromValues,
  type ContractWorkflow,
  type ContractWorkflowRun,
} from '@/api/contract';
import {
  infrastructuresQuery,
  projectQuery,
  queryKeys,
  workflowQuery,
  workflowRunStepsQuery,
  workflowRunsQuery,
  workflowStatsQuery,
} from '@/api/queries';
import {
  asPage,
  Can,
  ResourceDetailPage,
  ResourceForm,
  ResourceListPage,
  ResourceState,
  StatusBadge,
  labelsField,
  labelsPayload,
  labelsSchema,
  labelsValue,
  validateCron,
  type DetailTab,
  type RunStatus,
  type FieldSpec,
  type FormValues,
  type ListColumn,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import {
  DropdownMenu,
  DropdownMenuContent,
  DropdownMenuItem,
  DropdownMenuTrigger,
} from '@/components/ui/dropdown-menu';
import { BackfillsTab } from '@/features/orchestration/backfills-tab';
import {
  cronNeedsInfrastructure,
  cronScheduleFields,
  retryFields,
  retrySummary,
  scheduleValues,
  validRetries,
  validRetryDelay,
} from '@/features/orchestration/orchestration-forms';
import { usableInfrastructures } from '@/features/runs/infrastructure-choice';
import { useRunLauncher } from '@/features/runs/run-launcher';
import { formatDuration, formatRelative, formatSpan } from '@/lib/format';
import { describeCron } from './cron-text';
import { DefinitionGraph } from './graph/definition-graph';
import { groupRunSteps } from './graph/run-steps';
import { stepLink, stepTarget } from './graph/step-links';
import { TRIGGER_RULES } from './graph/step-types';
import { ResourceCosts } from '@/features/admin/usage/resource-costs';
import { FollowButton } from '@/features/social/follow-button';
import { WorkflowLaunchDialog } from './graph/launch-dialog';
import { WorkflowHistoryTab } from './workflow-history';
import { isWorkflowTab, type WorkflowTab } from './workflow-tabs';
import { LAUNCHING_KINDS, taskKindLabel } from './workflow-tasks';
import { EntityRef } from '@/features/references/entity-ref';
import { workflowRule } from '@/features/workflows/workflow-permissions';

/**
 * Detail of a workflow — brief `docs/porting/wave-1/workflow-detail.md`
 * (legacy `project/workflow/details/workflow-details.component.ts/.html`, **act 4**).
 *
 * Tabs: Summary, Runs, History (ADR 0102 §6), Backfills, Notifications, Costs, Permissions. The Costs tab calls
 * `GET /costs`, disabled in v1: it shows "feature unavailable" and **stays in the bar**.
 *
 * Two legacy traps handled here:
 *   - the cron expression was read after a conditional cast on `schedule.type`; the contract
 *     does declare a discriminated union (`RunOnceSchedule | CronSchedule`), we follow it without
 *     any `any`;
 *   - the cron had **no validator**; here `validateCron` refuses submission, as in
 *     the creation wizard.
 *
 * Not ported: Follow / timeline widget (social timeline removed, `v1-scope.md` §8).
 */
const definitionSchema = z
  .object({
    name: z.custom<string>(
      (value) => typeof value === 'string' && /^[a-z0-9][a-z0-9-]{1,62}$/u.test(value),
      'invalidName',
    ),
    cronExpression: z.unknown().optional(),
    scheduleType: z.unknown().optional(),
    infrastructureId: z.unknown().optional(),
    labels: labelsSchema,
  })
  .passthrough()
  .refine(
    (values) =>
      values.scheduleType !== 'cron' ||
      (typeof values.cronExpression === 'string' && validateCron(values.cronExpression) === null),
    { path: ['cronExpression'], message: 'invalidCron' },
  )
  // A scheduled workflow creates its runs on its own: without infrastructure, every due time ends in 400.
  .refine(cronNeedsInfrastructure, { path: ['infrastructureId'], message: 'required' })
  // Step retries (2026-10-10): 0-10 attempts, 0-86,400 s of delay — contract bounds.
  .superRefine((values, context) => {
    for (const [key, value] of Object.entries(values)) {
      if (key.startsWith('retries:') && !validRetries(value))
        context.addIssue({ code: 'custom', path: [key], message: 'invalid' });
      if (key.startsWith('retryDelay:') && !validRetryDelay(value))
        context.addIssue({ code: 'custom', path: [key], message: 'invalid' });
    }
  });

/**
 * The steps that are retried: those that LAUNCH a run (job, script, sub-workflow). A condition,
 * a wait, an error or a milestone have only one attempt (2026-10-19, `WorkflowDag.maxAttempts`).
 */
const retriable = (task: { type?: string }) => LAUNCHING_KINDS.includes(task.type ?? '');

export function WorkflowDetailPage({
  tenantId,
  projectId,
  workflowId,
  tab,
  onTabChange,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  tab: WorkflowTab;
  onTabChange: (tab: WorkflowTab) => void;
}) {
  const { t } = useTranslation();
  const navigate = useNavigate();
  const queryClient = useQueryClient();
  const workflow = useQuery(workflowQuery(tenantId, workflowId));
  const project = useQuery(projectQuery(tenantId, projectId));
  const workflowsHref: string = `/${tenantId}/projects/${projectId}/workflows`;
  // A workflow that declares parameters (ADR 0102) is launched through the form generated from `inputs`.
  const [launching, setLaunching] = useState(false);
  const declaresInputs = (workflow.data?.inputs ?? []).length > 0;

  const onLaunched = async (created: ContractWorkflowRun) => {
    toast.success(t('workflows.runStarted', { name: created.name ?? '' }));
    await queryClient.invalidateQueries({ queryKey: queryKeys.workflowRuns(tenantId, workflowId) });
    if (created.id)
      await navigate({
        to: `/${tenantId}/projects/${projectId}/workflows/${workflowId}/runs/${created.id}`,
      });
  };
  const launcher = useRunLauncher<ContractWorkflowRun>({
    tenantId,
    failureMessage: t('workflows.runFailed'),
    onLaunched,
  });

  const remove = useMutation({
    mutationFn: () => deleteWorkflow(workflowId),
    onSuccess: async () => {
      toast.success(t('workflows.deleted', { name: workflow.data?.name ?? '' }));
      await queryClient.invalidateQueries({ queryKey: queryKeys.workflows(tenantId, projectId, 0) });
      await navigate({ to: workflowsHref });
    },
    onError: () => toast.error(t('workflows.deleteFailed')),
  });

  const tabs: DetailTab[] = [
    {
      id: 'summary',
      label: t('workflows.detail.tabs.summary'),
      content: () => (
        <SummaryTab
          tenantId={tenantId}
          projectId={projectId}
          workflowId={workflowId}
          workflow={workflow.data}
        />
      ),
    },
    {
      id: 'runs',
      label: t('workflows.detail.tabs.runs'),
      content: () => <RunsTab tenantId={tenantId} projectId={projectId} workflowId={workflowId} />,
    },
    {
      id: 'history',
      label: t('workflowEditor.history.tab'),
      content: () => (
        <WorkflowHistoryTab
          tenantId={tenantId}
          projectId={projectId}
          workflowId={workflowId}
          workflow={workflow.data}
        />
      ),
    },
    {
      id: 'backfills',
      label: t('orchestration.backfills.tab'),
      content: () => (
        <BackfillsTab
          tenantId={tenantId}
          kind="workflow"
          targetId={workflowId}
          projectId={projectId}
          schedule={workflow.data?.schedule}
        />
      ),
    },
    {
      id: 'notifications',
      label: t('workflows.detail.tabs.notifications'),
      content: () => <NotificationsTab workflow={workflow.data} />,
    },
    {
      id: 'costs',
      label: t('workflows.detail.tabs.costs'),
      content: () => <CostsTab tenantId={tenantId} workflowId={workflowId} />,
    },
    {
      id: 'permissions',
      label: t('workflows.detail.tabs.permissions'),
      content: () => <PermissionsTab workflowId={workflowId} />,
    },
  ];

  return (
    <ResourceDetailPage
      title={workflow.data?.name ?? workflowId}
      description={
        project.data?.name
          ? t('workflows.detail.subtitle', {
              project: project.data.name,
              count: workflow.data?.tasks?.length ?? 0,
            })
          : t('workflows.detail.subtitle', { context: 'unnamed', count: workflow.data?.tasks?.length ?? 0 })
      }
      meta={<ScheduleTag workflow={workflow.data} />}
      backTo={workflowsHref}
      backLabel={t('workflows.title')}
      state={{
        isPending: workflow.isPending,
        error: workflow.error,
        found: !workflow.isSuccess || Boolean(workflow.data?.id),
      }}
      tabs={tabs}
      activeTab={tab}
      onTabChange={(next) => onTabChange(isWorkflowTab(next) ? next : 'summary')}
      actions={
        <>
          <FollowButton
            tenantId={tenantId}
            type="workflow"
            id={workflowId}
            name={workflow.data?.name ?? workflowId}
          />
          {/* Destructive entry: `Can` in `hide` mode — it does not exist without the permission. */}
          <Can {...workflowRule('/workflow/delete', workflowId, projectId)}>
            <DropdownMenu>
              <DropdownMenuTrigger asChild>
                <Button variant="outline" size="icon" aria-label={t('common.moreActions')}>
                  <MoreHorizontalIcon />
                </Button>
              </DropdownMenuTrigger>
              <DropdownMenuContent align="end">
                <DropdownMenuItem
                  variant="destructive"
                  data-testid="workflow-delete"
                  onSelect={() => remove.mutate()}
                >
                  <Trash2Icon />
                  {t('workflows.delete')}
                </DropdownMenuItem>
              </DropdownMenuContent>
            </DropdownMenu>
          </Can>
          <Can {...workflowRule('/workflow/edit', workflowId, projectId)} mode="disable">
            <Button
              variant="outline"
              onClick={() =>
                void navigate({ to: `/${tenantId}/projects/${projectId}/workflows/${workflowId}/editor` })
              }
              data-testid="workflow-edit-graph"
            >
              <WorkflowIcon />
              {t('workflowEditor.editGraph')}
            </Button>
          </Can>
          <Can {...workflowRule('/run/create', workflowId, projectId)} mode="disable">
            <Button
              onClick={() =>
                declaresInputs
                  ? setLaunching(true)
                  : void launcher.start((infrastructureId) =>
                      createWorkflowRun(workflowId, { infrastructure_id: infrastructureId }),
                    )
              }
              disabled={launcher.pending}
              data-testid="workflow-run-now"
            >
              <PlayIcon />
              {t('workflows.runNow')}
            </Button>
          </Can>
          {launcher.dialog}
          {workflow.data && declaresInputs && (
            <WorkflowLaunchDialog
              tenantId={tenantId}
              workflow={workflow.data}
              open={launching}
              onOpenChange={setLaunching}
              onLaunched={async (created) => {
                setLaunching(false);
                await onLaunched(created);
              }}
            />
          )}
        </>
      }
      testId="workflow-detail"
    />
  );
}

/** Schedule shown next to the title: the sentence in plain words, then the expression and its time zone. */
function ScheduleTag({ workflow }: { workflow: ContractWorkflow | undefined }) {
  const { t, i18n } = useTranslation();
  if (!workflow) return null;
  const cron = cronOf(workflow.schedule);
  if (cron) {
    const text = describeCron(t, cron.cron_expression, i18n.language);
    return (
      <span
        className="inline-flex flex-wrap items-center gap-x-2 gap-y-1 text-2xs text-muted-foreground"
        data-testid="workflow-schedule"
      >
        <CalendarClockIcon className="size-3.5" aria-hidden />
        {text && <span className="text-foreground">{text}</span>}
        <span className="rounded-md border bg-surface-1 px-1.5 py-0.5 font-mono">
          {cron.cron_expression ?? '—'}
        </span>
        {cron.timezone && <span>{cron.timezone}</span>}
      </span>
    );
  }
  return (
    <span className="text-2xs text-muted-foreground" data-testid="workflow-schedule">
      {t('workflows.manual')}
    </span>
  );
}

/** The most recent run, whatever the order returned by the API. */
const latestRun = (runs: readonly ContractWorkflowRun[] | undefined): ContractWorkflowRun | undefined =>
  [...(runs ?? [])].sort((a, b) => (b.created ?? '').localeCompare(a.created ?? ''))[0];

function SummaryTab({
  tenantId,
  projectId,
  workflowId,
  workflow,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  workflow: ContractWorkflow | undefined;
}) {
  const { t, i18n } = useTranslation();
  const stats = useQuery(workflowStatsQuery(tenantId, workflowId));
  const runs = useQuery(workflowRunsQuery(tenantId, workflowId));
  const infrastructures = useQuery(infrastructuresQuery(tenantId));
  const last = latestRun(runs.data);
  const lastSteps = useQuery({
    ...workflowRunStepsQuery(tenantId, workflowId, last?.id ?? ''),
    enabled: Boolean(last?.id),
  });
  const [editing, setEditing] = useState(false);
  const now = new Date();

  if (!workflow || infrastructures.isPending) return <ResourceState kind="loading" rows={3} />;

  const tasks = workflow.tasks ?? [];
  const views = groupRunSteps(lastSteps.data ?? [], tasks);
  const statuses = new Map([...views].map(([name, view]) => [name, view.status] as const));
  // Graph colored by the last run: a step leads to the run it launched there, otherwise to its job.
  const latest = new Map([...views].map(([name, view]) => [name, view.latest] as const));
  const maxParallel = workflow.max_parallel_tasks;
  const cron = cronOf(workflow.schedule);
  const infrastructure = (infrastructures.data ?? []).find((item) => item.id === cron?.infrastructure_id);
  const inputs = workflow.inputs ?? [];
  const labels = Object.entries(workflow.labels ?? {});
  const total = stats.data?.total ?? 0;
  const completed = stats.data?.completed ?? 0;
  const failed = stats.data?.failed ?? 0;
  const running = stats.data?.running ?? 0;
  const runHref = (id: string) => `/${tenantId}/projects/${projectId}/workflows/${workflowId}/runs/${id}`;

  const taskColumns: ListColumn<NonNullable<ContractWorkflow['tasks']>[number]>[] = [
    {
      id: 'name',
      header: t('workflows.columns.taskName'),
      sortValue: (task) => task.name ?? '',
      cell: (task) => (
        <span className="inline-flex items-center gap-2">
          {statuses.get(task.name ?? '') && <StatusDot status={statuses.get(task.name ?? '')!} />}
          <span className="font-mono text-xs">{task.name ?? '—'}</span>
        </span>
      ),
    },
    {
      id: 'type',
      header: t('workflows.columns.taskType'),
      sortValue: (task) => task.type ?? '',
      cell: (task) => <span className="text-muted-foreground">{taskKindLabel(t, task.type)}</span>,
    },
    {
      // Rule 21: what the step launches, by its NAME, link to its page.
      id: 'target',
      header: t('workflowEditor.summary.stepColumns.target'),
      cell: (task) => {
        const target = stepTarget(task);
        return target ? (
          <EntityRef tenantId={tenantId} kind={target.kind} id={target.id} scope={{ projectId }} />
        ) : (
          <span className="text-muted-foreground">—</span>
        );
      },
    },
    {
      id: 'depends',
      header: t('workflows.columns.taskDepends'),
      cell: (task) =>
        (task.depends ?? []).length > 0 ? (
          <span className="flex flex-wrap gap-1">
            {(task.depends ?? []).map((name) => (
              <span key={name} className="rounded-md border bg-surface-1 px-1.5 font-mono text-2xs">
                {name}
              </span>
            ))}
          </span>
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'retries',
      header: t('orchestration.retries.column'),
      sortValue: (task) => task.retries ?? 0,
      cell: (task) =>
        retriable(task) ? (
          <span className="font-mono text-xs text-muted-foreground tabular-nums">
            {retrySummary(t, task)}
          </span>
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
    {
      id: 'trigger',
      header: t('workflowEditor.summary.stepColumns.trigger'),
      sortValue: (task) => String(task.trigger_rule ?? DEFAULT_TRIGGER_RULE),
      cell: (task) => <TriggerRule rule={task.trigger_rule} />,
    },
    {
      id: 'timeout',
      header: t('workflowEditor.summary.stepColumns.timeout'),
      sortValue: (task) => task.timeout_seconds ?? 0,
      cell: (task) =>
        typeof task.timeout_seconds === 'number' ? (
          <span className="font-mono text-xs tabular-nums" title={`${task.timeout_seconds} s`}>
            {formatSpan(task.timeout_seconds, i18n.language)}
          </span>
        ) : (
          <span className="text-muted-foreground">{t('workflowEditor.summary.stepColumns.noLimit')}</span>
        ),
    },
    {
      id: 'success',
      header: t('workflowEditor.summary.stepColumns.successCondition'),
      cell: (task) =>
        typeof task.success_condition === 'string' && task.success_condition.trim() ? (
          <code
            className="block max-w-64 truncate font-mono text-2xs text-foreground"
            title={task.success_condition}
          >
            {task.success_condition}
          </code>
        ) : (
          <span className="text-muted-foreground">—</span>
        ),
    },
  ];

  return (
    <div className="space-y-6">
      {(workflow.description || labels.length > 0) && (
        <div className="flex flex-wrap items-center gap-2 text-control">
          {workflow.description && <p className="text-foreground">{workflow.description}</p>}
          {labels.map(([key, value]) => (
            <span
              key={key}
              className="rounded-md border bg-surface-1 px-1.5 font-mono text-2xs text-muted-foreground"
            >
              {key}={value}
            </span>
          ))}
        </div>
      )}

      <dl className="grid gap-3 sm:grid-cols-2 xl:grid-cols-4" data-testid="workflow-summary-details">
        <Fact label={t('workflowEditor.summary.runs')}>
          {total > 0 ? (
            <div className="space-y-1.5">
              <p className="flex items-baseline gap-2">
                <span className="font-mono text-xl text-foreground tabular-nums">
                  {formatPercent(completed / total, i18n.language)}
                </span>
                <span className="text-2xs text-muted-foreground">
                  {t('workflowEditor.summary.successRate')}
                </span>
              </p>
              <RunBar total={total} completed={completed} failed={failed} running={running} />
              <p className="text-2xs text-muted-foreground tabular-nums">
                {t('workflowEditor.summary.counts', { total, failed, running })}
              </p>
            </div>
          ) : (
            <span className="text-muted-foreground">{t('workflowEditor.summary.noRuns')}</span>
          )}
        </Fact>
        <Fact label={t('workflowEditor.summary.lastRun')}>
          {last?.id ? (
            <Link to={runHref(last.id)} className="inline-flex flex-wrap items-center gap-2 hover:underline">
              <StatusBadge status={asRunStatus(last.status)} />
              <span className="font-mono text-xs">{last.name}</span>
              <span className="text-muted-foreground">
                {last.created ? formatRelative(new Date(last.created), now, i18n.language) : ''}
              </span>
            </Link>
          ) : (
            <span className="text-muted-foreground">{t('workflows.detail.noRuns')}</span>
          )}
        </Fact>
        <Fact label={t('workflowEditor.summary.schedule')}>
          {cron ? (
            <div className="space-y-0.5">
              <p>{describeCron(t, cron.cron_expression, i18n.language) ?? cron.cron_expression}</p>
              <p className="font-mono text-2xs text-muted-foreground">
                {[
                  cron.cron_expression,
                  cron.timezone,
                  cron.catch_up ? t(`orchestration.schedule.catchUpShort.${cron.catch_up}`) : null,
                ]
                  .filter(Boolean)
                  .join(' · ')}
              </p>
              <p className="text-2xs text-muted-foreground">
                {t('workflowEditor.summary.infrastructure')} :{' '}
                <span className="text-foreground">
                  {infrastructure?.name ?? cron.infrastructure_id ?? '—'}
                </span>
              </p>
            </div>
          ) : (
            <span className="text-muted-foreground">{t('workflowEditor.summary.manual')}</span>
          )}
        </Fact>
        <Fact label={t('workflowEditor.summary.inputs')}>
          <div className="space-y-1.5">
            {inputs.length > 0 ? (
              <p className="flex flex-wrap gap-1">
                {inputs.map((input) => (
                  <span key={input.name} className="rounded-md border bg-surface-2 px-1.5 font-mono text-2xs">
                    {input.name}
                  </span>
                ))}
              </p>
            ) : (
              <p className="text-muted-foreground">{t('workflowEditor.summary.noInputs')}</p>
            )}
            <p className="text-2xs text-muted-foreground">
              {t('workflowEditor.summary.updated')} {formatDate(workflow.updated, i18n.language)}
            </p>
            {workflow.identity_id && (
              <p className="truncate text-2xs text-muted-foreground">
                {t('workflowEditor.summary.identity')} :{' '}
                <EntityRef tenantId={tenantId} kind="identity" id={workflow.identity_id} />
              </p>
            )}
          </div>
        </Fact>
      </dl>

      <section className="space-y-2" data-testid="workflow-summary-graph">
        <div className="flex items-baseline justify-between gap-3">
          <h2 className="text-caption text-muted-foreground uppercase">
            {t('workflowEditor.summary.graph')}
          </h2>
          <p className="text-2xs text-muted-foreground">
            {last?.name
              ? t('workflowEditor.summary.graphLastRun', { run: last.name })
              : t('workflowEditor.summary.graphNoRun')}
          </p>
        </div>
        {tasks.length > 0 ? (
          <DefinitionGraph
            workflow={workflow}
            statuses={statuses}
            links={{ tenantId, projectId, latest }}
            fit
            className="bg-surface-1/40"
          />
        ) : (
          <ResourceState kind="empty" description={t('workflowEditor.summary.noSteps')} />
        )}
      </section>

      {/* Read-only: the graph is modified in the editor. */}
      <ResourceListPage
        title={t('workflowEditor.summary.steps')}
        {...(typeof maxParallel === 'number'
          ? { description: t('workflowEditor.summary.maxParallelTasks', { count: maxParallel }) }
          : {})}
        state={{ isPending: false, data: asPage(tasks) }}
        columns={taskColumns}
        rowKey={(task) => task.name ?? ''}
        // The name of a `job` / `workflow` step leads to the DEFINITION it launches; the graph, colored
        // by the last run, leads to the launched run.
        rowHref={(task) => stepLink(tenantId, projectId, task)?.href}
        pagination={{ mode: 'client', size: 20 }}
        empty={{ title: t('workflows.detail.noTasks') }}
        testId="workflow-tasks"
      />

      <section className="space-y-3 rounded-xl border p-4" data-testid="workflow-settings-section">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <div>
            <h2 className="text-control font-medium text-foreground">
              {t('workflowEditor.summary.settings.title')}
            </h2>
            <p className="text-2xs text-muted-foreground">{t('workflowEditor.summary.settings.hint')}</p>
          </div>
          <Can {...workflowRule('/workflow/edit', workflowId, projectId)} mode="disable">
            <Button
              variant="outline"
              size="sm"
              onClick={() => setEditing((value) => !value)}
              aria-expanded={editing}
              data-testid="workflow-definition-edit"
            >
              {editing ? <XIcon /> : <PencilIcon />}
              {editing
                ? t('workflowEditor.summary.settings.close')
                : t('workflowEditor.summary.settings.edit')}
            </Button>
          </Can>
        </div>
        {editing && (
          <DefinitionForm
            tenantId={tenantId}
            projectId={projectId}
            workflowId={workflowId}
            workflow={workflow}
            infrastructures={infrastructures.data}
          />
        )}
      </section>
    </div>
  );
}

/** Name, description, labels, schedule and retries: JSON Patch of the complete workflow. */
function DefinitionForm({
  tenantId,
  projectId,
  workflowId,
  workflow,
  infrastructures,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  workflow: ContractWorkflow;
  infrastructures: Parameters<typeof usableInfrastructures>[0];
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const usable = usableInfrastructures(infrastructures);
  const schedule = scheduleValues(workflow.schedule, usable.length === 1 ? usable[0]!.id : undefined);
  const tasks = workflow.tasks ?? [];
  // Flat retry fields, one pair per step: `retries:<name>` and `retryDelay:<name>`.
  const retryValues: FormValues = Object.fromEntries(
    tasks.filter(retriable).flatMap((task) => [
      [`retries:${task.name ?? ''}`, task.retries ?? 0],
      [`retryDelay:${task.name ?? ''}`, task.retry_delay_seconds ?? 10],
    ]),
  );

  const fields: FieldSpec[] = [
    { name: 'name', kind: 'text', label: t('workflows.fields.name'), required: true },
    { name: 'description', kind: 'text', label: t('workflows.fields.description') },
    labelsField(t, t('workflows.fields.labels')),
    {
      name: 'scheduleType',
      kind: 'select',
      label: t('workflows.fields.scheduleType'),
      required: true,
      options: [
        { value: 'once', label: t('workflows.fields.scheduleOnce') },
        { value: 'cron', label: t('workflows.fields.scheduleCron') },
      ],
    },
    {
      name: 'cronExpression',
      kind: 'cron',
      label: t('workflows.fields.cronExpression'),
      required: true,
      visibleWhen: (values) => values['scheduleType'] === 'cron',
    },
    ...cronScheduleFields(
      t,
      usable.map((item) => ({
        value: item.id,
        label: item.detail ? `${item.name} · ${item.detail}` : item.name,
      })),
      { timezone: true },
    ),
    ...tasks.filter(retriable).flatMap((task): FieldSpec[] => [
      {
        name: `retries:${task.name ?? ''}`,
        kind: 'number',
        label: t('orchestration.retries.taskRetries', { task: task.name ?? '' }),
        description: t('orchestration.retries.retriesHelp'),
        min: 0,
        max: 10,
      },
      {
        name: `retryDelay:${task.name ?? ''}`,
        kind: 'number',
        label: t('orchestration.retries.taskDelay', { task: task.name ?? '' }),
        description: t('orchestration.retries.delayHelp'),
        min: 0,
        max: 86_400,
        visibleWhen: (values) => Number(values[`retries:${task.name ?? ''}`] ?? 0) > 0,
      },
    ]),
  ];

  return (
    <div className="max-w-3xl">
      <ResourceForm
        mode="edit"
        original={workflow}
        schema={definitionSchema}
        fields={fields}
        initialValues={
          {
            name: workflow.name ?? '',
            description: workflow.description ?? '',
            labels: labelsValue(workflow.labels),
            ...schedule,
            ...retryValues,
          } satisfies FormValues
        }
        /** Complete object: `toJsonPatch` must not see the unedited keys disappear. */
        toPayload={(values) => ({
          ...workflow,
          name: String(values['name'] ?? ''),
          description: String(values['description'] ?? ''),
          labels: labelsPayload(values['labels']),
          // Starts from the existing schedule: infrastructure, time zone and backfill are kept.
          schedule: scheduleFromValues(values, workflow.schedule),
          // Retries: only the steps whose value CHANGES emit an operation (JSON Patch).
          tasks: tasks.map((task) => {
            if (!retriable(task)) return task;
            const next = retryFields(
              values[`retries:${task.name ?? ''}`],
              values[`retryDelay:${task.name ?? ''}`],
            );
            const unchanged =
              (task.retries ?? 0) === (next.retries ?? 0) &&
              (next.retries === undefined || task.retry_delay_seconds === next.retry_delay_seconds);
            if (unchanged) return task;
            const rest = { ...task };
            delete rest.retries;
            delete rest.retry_delay_seconds;
            return { ...rest, ...next };
          }),
        })}
        onPatch={async (operations: JsonPatchOperation[]) => {
          await patchWorkflow(workflowId, operations);
          toast.success(t('workflows.detail.saved'));
          await queryClient.invalidateQueries({ queryKey: queryKeys.workflow(tenantId, workflowId) });
        }}
        permission={workflowRule('/workflow/edit', workflowId, projectId)}
        testId="workflow-definition-form"
      />
    </div>
  );
}

/** Succeeded, failed, running: a segmented bar, each part with its status color. */
function RunBar({
  total,
  completed,
  failed,
  running,
}: {
  total: number;
  completed: number;
  failed: number;
  running: number;
}) {
  const part = (value: number) => `${(value / total) * 100}%`;
  return (
    <div className="flex h-1.5 overflow-hidden rounded-full bg-surface-3" aria-hidden>
      <span className="bg-success" style={{ width: part(completed) }} />
      <span className="bg-danger" style={{ width: part(failed) }} />
      <span className="bg-info" style={{ width: part(running) }} />
    </div>
  );
}

/** The start rule of a step (`trigger_rule`, contract: `all_success` by default), translated. */
const DEFAULT_TRIGGER_RULE = 'all_success';

function TriggerRule({ rule }: { rule: unknown }) {
  const { t } = useTranslation();
  const known = (value: unknown): value is (typeof TRIGGER_RULES)[number] =>
    typeof value === 'string' && (TRIGGER_RULES as readonly string[]).includes(value);
  if (rule === undefined || rule === null || rule === '')
    return (
      <span className="text-muted-foreground">
        {t('workflowEditor.summary.stepColumns.defaultRule', {
          rule: t(`workflowEditor.triggerRules.${DEFAULT_TRIGGER_RULE}`),
        })}
      </span>
    );
  if (!known(rule)) return <span className="font-mono text-2xs">{String(rule)}</span>;
  return (
    <span className={rule === DEFAULT_TRIGGER_RULE ? 'text-muted-foreground' : 'text-foreground'}>
      {t(`workflowEditor.triggerRules.${rule}`)}
    </span>
  );
}

const STATUS_DOT: Record<RunStatus, string> = {
  succeeded: 'bg-success',
  failed: 'bg-danger',
  running: 'bg-info',
  retrying: 'bg-warning',
  pending: 'bg-scheduled',
  queued: 'bg-scheduled',
  skipped: 'bg-subtle-foreground',
  cancelled: 'bg-subtle-foreground',
};

/** The status of a step in the last run, as a badge; the label stays in the title (hover, screen reader). */
function StatusDot({ status }: { status: RunStatus }) {
  const { t } = useTranslation();
  return (
    <span
      className={`inline-block size-2 shrink-0 rounded-full ${STATUS_DOT[status]}`}
      role="img"
      aria-label={t(`status.${status}`)}
      title={t(`status.${status}`)}
    />
  );
}

function Fact({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="space-y-2 rounded-xl border bg-surface-1 px-4 py-3">
      <dt className="text-caption text-muted-foreground uppercase">{label}</dt>
      <dd className="text-control text-foreground">{children}</dd>
    </div>
  );
}

const formatPercent = (ratio: number, locale: string): string =>
  new Intl.NumberFormat(locale, { style: 'percent', maximumFractionDigits: 0 }).format(ratio);

function RunsTab({
  tenantId,
  projectId,
  workflowId,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
}) {
  const { t, i18n } = useTranslation();
  const runs = useQuery(workflowRunsQuery(tenantId, workflowId));
  const now = new Date();

  const columns: ListColumn<ContractWorkflowRun>[] = [
    {
      id: 'number',
      header: t('workflows.detail.runNumber'),
      sortValue: (item) => Number(item.metadata?.['number'] ?? 0),
      cell: (item) => <span className="font-mono text-xs">{item.name ?? '—'}</span>,
    },
    {
      id: 'status',
      header: t('overview.columns.status'),
      sortValue: (item) => item.status ?? '',
      cell: (item) => <StatusBadge status={asRunStatus(item.status)} />,
    },
    {
      id: 'started',
      header: t('overview.columns.started'),
      sortValue: (item) => item.created ?? '',
      cell: (item) => (
        <span className="text-muted-foreground">
          {item.created ? formatRelative(new Date(item.created), now, i18n.language) : '—'}
        </span>
      ),
    },
    {
      id: 'duration',
      header: t('overview.columns.duration'),
      align: 'end',
      sortValue: (item) => Number(item.metadata?.['duration_seconds'] ?? 0),
      cell: (item) => {
        const seconds = item.metadata?.['duration_seconds'];
        return (
          <span className="font-mono text-xs text-muted-foreground tabular-nums">
            {typeof seconds === 'number' ? formatDuration(seconds, i18n.language) : '—'}
          </span>
        );
      },
    },
  ];

  return (
    <ResourceListPage<ContractWorkflowRun>
      title={t('workflows.detail.tabs.runs')}
      state={{ isPending: runs.isPending, error: runs.error, data: asPage(runs.data) }}
      columns={columns}
      rowKey={(item) => item.id ?? ''}
      rowHref={(item) =>
        item.id ? `/${tenantId}/projects/${projectId}/workflows/${workflowId}/runs/${item.id}` : undefined
      }
      defaultSort={{ columnId: 'number', direction: 'desc' }}
      pagination={{ mode: 'client', size: 10 }}
      empty={{ title: t('workflows.detail.noRuns') }}
      testId="workflow-runs"
    />
  );
}

/** Costs of the workflow (`GET /costs?for=workflow&workflow=<id>`), like the Usage screen. */
function CostsTab({ tenantId, workflowId }: { tenantId: string; workflowId: string }) {
  return (
    <ResourceCosts tenantId={tenantId} dimension={{ kind: 'workflow', workflowId }} testId="workflow-costs" />
  );
}

function NotificationsTab({ workflow }: { workflow: ContractWorkflow | undefined }) {
  const { t } = useTranslation();
  const notifications = (workflow as { notifications?: Record<string, unknown[]> } | undefined)
    ?.notifications;
  const groups = [
    { id: 'on_start', label: t('workflows.detail.notificationsOnStart') },
    { id: 'on_success', label: t('workflows.detail.notificationsOnSuccess') },
    { id: 'on_failure', label: t('workflows.detail.notificationsOnFailure') },
  ];
  const total = groups.reduce((sum, group) => sum + (notifications?.[group.id]?.length ?? 0), 0);
  if (total === 0) return <ResourceState kind="empty" description={t('workflows.detail.noNotifications')} />;

  return (
    <dl className="grid gap-3 text-control sm:grid-cols-3">
      {groups.map((group) => (
        <Row key={group.id} label={group.label}>
          <span className="text-muted-foreground">{(notifications?.[group.id] ?? []).length}</span>
        </Row>
      ))}
    </dl>
  );
}

function PermissionsTab({ workflowId }: { workflowId: string }) {
  const { t } = useTranslation();
  return (
    <div className="space-y-4">
      <p className="max-w-2xl text-control text-muted-foreground">{t('workflows.detail.permissionsHint')}</p>
      <Can permission="/workflow/grant" resource={{ type: 'workflow', id: workflowId }} mode="disable">
        <Button variant="outline" data-testid="workflow-grant-roles">
          {t('workflows.detail.grantRoles')}
        </Button>
      </Can>
    </div>
  );
}

function Row({ label, children }: { label: string; children: ReactNode }) {
  return (
    <div className="flex items-baseline justify-between gap-4 border-b pb-2">
      <dt className="text-muted-foreground">{label}</dt>
      <dd className="text-right text-foreground">{children}</dd>
    </div>
  );
}

const formatDate = (value: string | undefined, locale: string): string =>
  value ? new Intl.DateTimeFormat(locale, { dateStyle: 'medium' }).format(new Date(value)) : '—';
