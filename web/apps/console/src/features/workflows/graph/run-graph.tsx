// SPDX-License-Identifier: Apache-2.0
import { Background, BackgroundVariant, Controls, ReactFlow, type Edge } from '@xyflow/react';
import '@xyflow/react/dist/style.css';
import '@/features/design-lab/flow.css';
import { useQuery, useQueryClient } from '@tanstack/react-query';
import { Link } from '@tanstack/react-router';
import { ApiError } from '@graal/api';
import { ArrowUpRightIcon, CheckIcon, ChevronRightIcon, UserCheckIcon, XIcon } from 'lucide-react';
import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { toast } from 'sonner';
import { z } from 'zod';
import {
  decideWorkflowRunStep,
  type ContractTask,
  type ContractWorkflow,
  type ContractWorkflowRunStep,
} from '@/api/contract';
import { LIVE_POLL_MS, queryKeys, workflowRunStepsQuery } from '@/api/queries';
import { Can, ResourceForm, StatusBadge, type FieldSpec } from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { CodeBlock } from '@/components/ui/code-block';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { ScrollArea } from '@/components/ui/scroll-area';
import { attemptStatus } from '@/features/orchestration/orchestration-forms';
import { EntityRef } from '@/features/references/entity-ref';
import { formatRelative } from '@/lib/format';
import { groupRunSteps, waitingApprovals, type StepRunView } from './run-steps';
import { readOnlyNodeLinks, stepLink, stepLinkLabel, stepTarget } from './step-links';
import { StepNode, type StepFlowNode } from './step-node';
import { isStepType } from './step-types';
import { stepEdges, stepsFromWorkflow } from './workflow-graph';
import { workflowRule } from '@/features/workflows/workflow-permissions';

/**
 * The graph of a run (ADR 0102): each step colored by its status (succeeded, failed, skipped, running,
 * waiting), the elements of a fan-out grouped under their step, and for the chosen step its
 * attempts with `outputs` and `progress`. A pending approval is decided here (`decideWorkflowRunStep`).
 *
 * Here a click on a node CHOOSES it (attempts, outputs, approval in the panel); what leads to the
 * job run of the step (otherwise to its job) is the node's ↗ link and the panel's (2026-11-05).
 */
export function WorkflowRunGraph({
  tenantId,
  projectId,
  workflowId,
  runId,
  workflow,
  live,
}: {
  tenantId: string;
  projectId: string;
  workflowId: string;
  runId: string;
  workflow: ContractWorkflow | undefined;
  live: boolean;
}) {
  const { t } = useTranslation();
  const attempts = useQuery({
    ...workflowRunStepsQuery(tenantId, workflowId, runId),
    refetchInterval: live ? LIVE_POLL_MS : false,
  });
  const tasks = workflow?.tasks ?? [];
  const views = groupRunSteps(attempts.data ?? [], tasks);
  const waiting = waitingApprovals(views);
  const [chosen, setChosen] = useState<string | null>(null);
  const selected = chosen ?? waiting[0]?.name ?? null;
  const [decision, setDecision] = useState<{ step: string; approved: boolean } | null>(null);

  if (!workflow || tasks.length === 0) return null;
  const steps = stepsFromWorkflow(workflow);
  const nodes: StepFlowNode[] = steps.map((step) => {
    const view = views.get(step.task.name ?? '');
    return {
      id: step.id,
      type: 'step',
      position: { x: Number(step.task.position?.x ?? 0), y: Number(step.task.position?.y ?? 0) },
      selected: step.task.name === selected,
      draggable: false,
      connectable: false,
      data: {
        task: step.task,
        ...readOnlyNodeLinks(t, tenantId, projectId, step.task, view?.latest),
        status: view?.status ?? 'queued',
        waiting: view?.waitingApproval === true,
        ...(view && view.items.length > 0
          ? { detail: t('workflowEditor.run.items', { count: view.items.length }) }
          : {}),
      },
    };
  });
  const runningTargets = new Set(
    steps.filter((step) => views.get(step.task.name ?? '')?.status === 'running').map((step) => step.id),
  );
  const edges: Edge[] = stepEdges(steps).map((edge) => ({
    ...edge,
    type: 'smoothstep',
    animated: runningTargets.has(edge.target),
  }));
  const view = selected ? views.get(selected) : undefined;
  const selectedTask = tasks.find((task) => task.name === selected);

  return (
    <section className="space-y-3" data-testid="workflow-run-graph">
      <div>
        <h2 className="text-caption text-muted-foreground uppercase">{t('workflowEditor.run.graph')}</h2>
        <p className="text-2xs text-muted-foreground">{t('workflowEditor.run.graphHint')}</p>
      </div>

      {waiting.length > 0 && (
        <div
          className="space-y-2 rounded-lg border border-warning/40 bg-warning-subtle p-3"
          data-testid="workflow-run-approvals"
        >
          <h3 className="flex items-center gap-1.5 text-control font-medium text-warning-text">
            <UserCheckIcon className="size-4" aria-hidden />
            {t('workflowEditor.run.approvals.title')}
          </h3>
          {waiting.map((item) => {
            const task = tasks.find((candidate) => candidate.name === item.name);
            return (
              <div
                key={item.name}
                className="flex flex-wrap items-center gap-3"
                data-testid={`workflow-approval-${item.name}`}
              >
                <div className="min-w-0 flex-1">
                  <p className="text-control text-foreground">
                    {t('workflowEditor.run.approvals.waiting', { step: item.name })}
                  </p>
                  {typeof task?.['message'] === 'string' && (
                    <p className="text-2xs text-muted-foreground">{task['message']}</p>
                  )}
                </div>
                <Can {...workflowRule('/run/create', workflowId, projectId)} mode="disable">
                  <Button
                    size="sm"
                    onClick={() => setDecision({ step: item.name, approved: true })}
                    data-testid={`workflow-approve-${item.name}`}
                  >
                    <CheckIcon />
                    {t('workflowEditor.run.approvals.approve')}
                  </Button>
                </Can>
                <Can {...workflowRule('/run/create', workflowId, projectId)} mode="disable">
                  <Button
                    size="sm"
                    variant="outline"
                    onClick={() => setDecision({ step: item.name, approved: false })}
                    data-testid={`workflow-reject-${item.name}`}
                  >
                    <XIcon />
                    {t('workflowEditor.run.approvals.reject')}
                  </Button>
                </Can>
              </div>
            );
          })}
        </div>
      )}

      <div className="grid h-[26rem] grid-cols-[1fr_22rem] overflow-hidden rounded-lg border">
        <div className="min-h-0">
          <ReactFlow<StepFlowNode>
            className="graal-flow"
            nodes={nodes}
            edges={edges}
            nodeTypes={STEP_NODE_TYPES}
            nodesDraggable={false}
            nodesConnectable={false}
            elementsSelectable
            onNodeClick={(_, node) => setChosen(node.data.task.name ?? null)}
            fitView
            fitViewOptions={{ padding: 0.15, maxZoom: 1 }}
            aria-label={t('workflowEditor.run.graph')}
            data-testid="workflow-run-canvas"
          >
            <Background variant={BackgroundVariant.Dots} gap={18} size={1} color="var(--color-border)" />
            <Controls showInteractive={false} />
          </ReactFlow>
        </div>
        <ScrollArea className="min-h-0 border-l">
          <div className="space-y-3 p-3" data-testid="workflow-run-step-details">
            {!selected || !selectedTask ? (
              <p className="text-control text-muted-foreground">{t('workflowEditor.run.select')}</p>
            ) : (
              <StepDetails
                tenantId={tenantId}
                projectId={projectId}
                task={selectedTask}
                name={selected}
                view={view}
              />
            )}
          </div>
        </ScrollArea>
      </div>

      <DecisionDialog
        tenantId={tenantId}
        workflowId={workflowId}
        runId={runId}
        decision={decision}
        onClose={() => setDecision(null)}
      />
    </section>
  );
}

function StepDetails({
  tenantId,
  projectId,
  task,
  name,
  view,
}: {
  tenantId: string;
  projectId: string;
  task: ContractTask;
  name: string;
  view: StepRunView | undefined;
}) {
  const { t } = useTranslation();
  const type = task.type;
  const target = stepTarget(task);
  const link = stepLink(tenantId, projectId, task, view?.latest);
  return (
    <>
      <div className="flex items-center justify-between gap-2">
        <div className="min-w-0">
          <p className="truncate font-mono text-control text-foreground">{name}</p>
          <p className="text-2xs text-muted-foreground">
            {isStepType(type)
              ? t(`workflowEditor.types.${type}`)
              : t('workflowEditor.typeUnknown', { type: type ?? '—' })}
            {target && (
              <>
                {' · '}
                <EntityRef
                  tenantId={tenantId}
                  kind={target.kind}
                  id={target.id}
                  scope={{ projectId }}
                  className="text-2xs"
                />
              </>
            )}
          </p>
        </div>
        <StatusBadge status={view?.status ?? 'queued'} />
      </div>
      {link && (
        <Link
          to={link.href}
          className="inline-flex items-center gap-1 text-2xs text-primary-text underline-offset-4 hover:underline"
          data-testid="workflow-run-step-link"
        >
          <ArrowUpRightIcon className="size-3" aria-hidden />
          {stepLinkLabel(t, name, link)}
        </Link>
      )}
      {!view || (view.attempts.length === 0 && view.items.length === 0) ? (
        <p className="text-2xs text-muted-foreground">{t('workflowEditor.run.notStarted')}</p>
      ) : (
        <>
          {view.attempts.length > 0 && (
            <section className="space-y-2">
              <h3 className="text-caption text-muted-foreground uppercase">
                {t('workflowEditor.run.attempts')}
              </h3>
              {view.attempts.map((attempt) => (
                <AttemptCard
                  key={`${attempt.task_name ?? ''}#${attempt.attempt ?? 0}`}
                  tenantId={tenantId}
                  projectId={projectId}
                  subWorkflow={type === 'workflow'}
                  attempt={attempt}
                  open={attempt === view.latest}
                />
              ))}
            </section>
          )}
          {view.items.length > 0 && (
            <section className="space-y-2" data-testid="workflow-run-items">
              <h3 className="text-caption text-muted-foreground uppercase">
                {t('workflowEditor.run.items', { count: view.items.length })}
              </h3>
              {view.items.map((item) => (
                <details key={item.index} className="group rounded-lg border bg-surface-1">
                  <summary className="flex cursor-pointer items-center gap-2 px-2 py-1.5 text-control">
                    <ChevronRightIcon
                      className="size-3 transition-transform group-open:rotate-90"
                      aria-hidden
                    />
                    <span className="flex-1 font-mono text-xs">
                      {t('workflowEditor.run.item', { index: item.index })}
                    </span>
                    <StatusBadge status={item.status} />
                  </summary>
                  <div className="space-y-2 border-t p-2">
                    {item.attempts.map((attempt) => (
                      <AttemptCard
                        key={`${attempt.task_name ?? ''}#${attempt.attempt ?? 0}`}
                        tenantId={tenantId}
                        projectId={projectId}
                        subWorkflow={type === 'workflow'}
                        attempt={attempt}
                        open={false}
                      />
                    ))}
                  </div>
                </details>
              ))}
            </section>
          )}
        </>
      )}
    </>
  );
}

function AttemptCard({
  tenantId,
  projectId,
  subWorkflow,
  attempt,
  open,
}: {
  tenantId: string;
  projectId: string;
  subWorkflow: boolean;
  attempt: ContractWorkflowRunStep;
  open: boolean;
}) {
  const { t, i18n } = useTranslation();
  const outputs = attempt.outputs && Object.keys(attempt.outputs).length > 0 ? attempt.outputs : undefined;
  const childHref =
    attempt.job_id && attempt.job_run_id
      ? subWorkflow
        ? `/${tenantId}/projects/${projectId}/workflows/${attempt.job_id}/runs/${attempt.job_run_id}`
        : `/${tenantId}/projects/${projectId}/jobs/${attempt.job_id}/runs/${attempt.job_run_id}`
      : undefined;
  return (
    <div className="space-y-1.5 rounded-lg border bg-surface-1 p-2" data-testid="workflow-run-attempt">
      <div className="flex items-center gap-2">
        <span className="flex-1 text-2xs text-muted-foreground">
          {t('workflowEditor.run.attempt', { number: attempt.attempt ?? 1 })}
          {attempt.created
            ? ` · ${formatRelative(new Date(attempt.created), new Date(), i18n.language)}`
            : ''}
        </span>
        <StatusBadge status={attemptStatus(attempt.status)} />
      </div>
      {attempt.progress && (
        <p className="text-2xs text-info-text" data-testid="workflow-run-progress">
          <span className="text-muted-foreground">{t('workflowEditor.run.progress')} · </span>
          {attempt.progress}
        </p>
      )}
      {attempt.error && (
        <p className="font-mono text-2xs text-danger-text">
          <span className="font-without text-muted-foreground">{t('workflowEditor.run.error')} · </span>
          {attempt.error}
        </p>
      )}
      {childHref && (
        <Link
          to={childHref}
          className="font-mono text-2xs text-primary-text underline-offset-4 hover:underline"
        >
          {t('workflowEditor.run.openChildRun')}
        </Link>
      )}
      {outputs ? (
        <details open={open} className="group" data-testid="workflow-run-outputs">
          <summary className="flex cursor-pointer items-center gap-1 text-2xs text-muted-foreground">
            <ChevronRightIcon className="size-3 transition-transform group-open:rotate-90" aria-hidden />
            {t('workflowEditor.run.outputs')}
          </summary>
          <CodeBlock code={JSON.stringify(outputs, null, 2)} className="mt-1 text-2xs" maxHeight="14rem" />
        </details>
      ) : (
        <p className="text-2xs text-subtle-foreground">{t('workflowEditor.run.noOutputs')}</p>
      )}
    </div>
  );
}

const decisionSchema = z.object({ comment: z.string().max(4096, 'tooLong').optional() });

function DecisionDialog({
  tenantId,
  workflowId,
  runId,
  decision,
  onClose,
}: {
  tenantId: string;
  workflowId: string;
  runId: string;
  decision: { step: string; approved: boolean } | null;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const queryClient = useQueryClient();
  const fields: FieldSpec[] = [
    {
      name: 'comment',
      kind: 'textarea',
      label: t('workflowEditor.run.approvals.comment'),
      description: t('workflowEditor.run.approvals.commentHelp'),
      rows: 3,
      wide: true,
    },
  ];
  return (
    <Dialog open={decision !== null} onOpenChange={(open) => (open ? undefined : onClose())}>
      <DialogContent data-testid="workflow-decision-dialog">
        <DialogHeader>
          <DialogTitle>
            {decision?.approved
              ? t('workflowEditor.run.approvals.approveTitle', { step: decision.step })
              : t('workflowEditor.run.approvals.rejectTitle', { step: decision?.step ?? '' })}
          </DialogTitle>
          <DialogDescription>{t('workflowEditor.run.approvals.dialogDescription')}</DialogDescription>
        </DialogHeader>
        {decision && (
          <ResourceForm
            mode="create"
            schema={decisionSchema}
            fields={fields}
            initialValues={{ comment: '' }}
            submitLabel={
              decision.approved
                ? t('workflowEditor.run.approvals.approve')
                : t('workflowEditor.run.approvals.reject')
            }
            onCancel={onClose}
            onCreate={async (payload) => {
              const comment = String((payload as { comment?: unknown }).comment ?? '').trim();
              const refresh = async () => {
                await Promise.all([
                  queryClient.invalidateQueries({
                    queryKey: queryKeys.workflowRunSteps(tenantId, workflowId, runId),
                  }),
                  queryClient.invalidateQueries({
                    queryKey: queryKeys.workflowRun(tenantId, workflowId, runId),
                  }),
                  queryClient.invalidateQueries({
                    queryKey: queryKeys.workflowRunEvents(tenantId, workflowId, runId),
                  }),
                ]);
                onClose();
              };
              try {
                const decided = await decideWorkflowRunStep(workflowId, runId, decision.step, {
                  approved: decision.approved,
                  ...(comment ? { comment } : {}),
                });
                toast.success(
                  decision.approved
                    ? t('workflowEditor.run.approvals.approved', { step: decision.step })
                    : t('workflowEditor.run.approvals.rejected', { step: decision.step }),
                );
                await refresh();
                return decided;
              } catch (error) {
                // Four eyes, or outside the approvers (ADR 0102 §6): an expected refusal, said as such.
                if (error instanceof ApiError && error.status === 403) {
                  toast.error(t('workflowEditor.run.approvals.forbidden'));
                  onClose();
                  return undefined;
                }
                // Decided elsewhere in the meantime: we say so and re-read, it is not an outage.
                if (!(error instanceof ApiError && error.status === 409)) throw error;
                toast.info(t('workflowEditor.run.approvals.notWaiting'));
                await refresh();
                return undefined;
              }
            }}
            testId="workflow-decision-form"
          />
        )}
      </DialogContent>
    </Dialog>
  );
}

const STEP_NODE_TYPES = { step: StepNode };
