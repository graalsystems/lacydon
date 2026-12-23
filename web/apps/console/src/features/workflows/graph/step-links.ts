// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import type { ContractTask, ContractWorkflowRunStep } from '@/api/contract';

/**
 * Where a step leads (feedback from Vincent of 2026-11-05, rule 21 of references): a `job` step leads to
 * its job, a `workflow` step to its sub-workflow; in the view of a run (graph colored by the last
 * run, page of a run), to the RUN the step launched when it exists (`WorkflowRunStep.job_id` +
 * `job_run_id` of its last attempt — for a sub-workflow, `job_id` is the workflow and
 * `job_run_id` its run), otherwise to the definition. The other types (condition, wait, HTTP call…) point
 * to no console object: no link.
 */
export type StepTarget = { kind: 'job' | 'workflow'; id: string };

/** The object the step LAUNCHES (the `ref` of a `job` or `workflow` step), if set. */
export function stepTarget(task: ContractTask): StepTarget | undefined {
  const ref = typeof task.ref === 'string' ? task.ref.trim() : '';
  if (!ref) return undefined;
  if (task.type === 'job') return { kind: 'job', id: ref };
  if (task.type === 'workflow') return { kind: 'workflow', id: ref };
  return undefined;
}

export type StepLink = {
  href: string;
  /** `run`: the link leads to the run launched by the step; `definition`: to the job or workflow. */
  via: 'run' | 'definition';
  /** What the link opens, for its label: a job, a workflow, or their run. */
  kind: 'job' | 'workflow';
};

const enc = encodeURIComponent;

export function stepLink(
  tenantId: string,
  projectId: string,
  task: ContractTask,
  latest?: ContractWorkflowRunStep,
): StepLink | undefined {
  const project = `/${tenantId}/projects/${enc(projectId)}`;
  const kind: StepLink['kind'] = task.type === 'workflow' ? 'workflow' : 'job';
  if (
    latest?.job_id &&
    latest.job_run_id &&
    (task.type === 'job' || task.type === 'workflow' || task.type === 'script')
  )
    return {
      href: `${project}/${kind === 'workflow' ? 'workflows' : 'jobs'}/${enc(latest.job_id)}/runs/${enc(latest.job_run_id)}`,
      via: 'run',
      kind,
    };
  const target = stepTarget(task);
  if (!target) return undefined;
  return {
    href: `${project}/${target.kind === 'workflow' ? 'workflows' : 'jobs'}/${enc(target.id)}`,
    via: 'definition',
    kind: target.kind,
  };
}

/** The last attempt of each step (the highest `attempt`), fan-out elements excluded. */
export function latestAttempts(
  attempts: readonly ContractWorkflowRunStep[],
): Map<string, ContractWorkflowRunStep> {
  const latest = new Map<string, ContractWorkflowRunStep>();
  for (const attempt of attempts) {
    const name = attempt.task_name ?? '';
    const known = latest.get(name);
    if (!known || (attempt.attempt ?? 0) >= (known.attempt ?? 0)) latest.set(name, attempt);
  }
  return latest;
}

/** The label of a step link (tooltip and accessible name). */
export function stepLinkLabel(t: TFunction, step: string, link: StepLink): string {
  if (link.via === 'run')
    return link.kind === 'workflow'
      ? t('workflowEditor.links.workflowRun', { step })
      : t('workflowEditor.links.jobRun', { step });
  return link.kind === 'workflow'
    ? t('workflowEditor.links.workflow', { step })
    : t('workflowEditor.links.job', { step });
}

/** What a graph in READ mode puts on a step node: the name of what it launches, and its link. */
export function readOnlyNodeLinks(
  t: TFunction,
  tenantId: string,
  projectId: string,
  task: ContractTask,
  latest?: ContractWorkflowRunStep,
): {
  reference?: { tenantId: string; projectId: string; target: StepTarget };
  link?: { href: string; label: string };
} {
  const target = stepTarget(task);
  const link = stepLink(tenantId, projectId, task, latest);
  return {
    ...(target ? { reference: { tenantId, projectId, target } } : {}),
    ...(link ? { link: { href: link.href, label: stepLinkLabel(t, task.name ?? '', link) } } : {}),
  };
}
