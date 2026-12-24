// SPDX-License-Identifier: Apache-2.0
import type { ContractTask, ContractWorkflowRunStep } from '@/api/contract';
import type { RunStatus } from '@/components/patterns';
import { attemptStatus } from '@/features/orchestration/orchestration-forms';

/**
 * The state of a workflow run per step, from its attempts (`GET …/steps`, ADR 0102): a retried
 * step has several attempts, a `for_each` has one row per element (`<step>[i]`), grouped here
 * under their step. The run page derives from it the node colors, outputs and pending approvals.
 */
export type ItemView = { index: number; status: RunStatus; attempts: ContractWorkflowRunStep[] };

export type StepRunView = {
  name: string;
  status: RunStatus;
  /** All the attempts of the step itself, from the oldest to the most recent. */
  attempts: ContractWorkflowRunStep[];
  latest: ContractWorkflowRunStep | undefined;
  /** The elements of a fan-out, by increasing index. */
  items: ItemView[];
  /** An `approval` step whose attempt awaits a decision. */
  waitingApproval: boolean;
};

const ITEM_ROW = /^(.*)\[(\d+)\]$/u;

/** `extract[3]` → `{ step: 'extract', index: 3 }`; an ordinary step → `index` absent. */
export function parseTaskName(taskName: string): { step: string; index?: number } {
  const match = ITEM_ROW.exec(taskName);
  return match ? { step: match[1]!, index: Number(match[2]) } : { step: taskName };
}

const byAttempt = (a: ContractWorkflowRunStep, b: ContractWorkflowRunStep) =>
  (a.attempt ?? 0) - (b.attempt ?? 0) || (a.created ?? '').localeCompare(b.created ?? '');

/** The status of a set of elements: failed if one is (after its retries), running if one is running. */
function itemsStatus(items: ItemView[]): RunStatus {
  if (items.some((item) => item.status === 'failed')) return 'failed';
  if (items.some((item) => item.status === 'running' || item.status === 'pending')) return 'running';
  if (items.every((item) => item.status === 'succeeded' || item.status === 'skipped')) return 'succeeded';
  return 'queued';
}

export function groupRunSteps(
  attempts: readonly ContractWorkflowRunStep[],
  tasks: readonly ContractTask[] = [],
): Map<string, StepRunView> {
  const own = new Map<string, ContractWorkflowRunStep[]>();
  const items = new Map<string, Map<number, ContractWorkflowRunStep[]>>();
  for (const attempt of attempts) {
    const { step, index } = parseTaskName(attempt.task_name ?? '');
    if (index === undefined) own.set(step, [...(own.get(step) ?? []), attempt]);
    else {
      const perStep = items.get(step) ?? new Map<number, ContractWorkflowRunStep[]>();
      perStep.set(index, [...(perStep.get(index) ?? []), attempt]);
      items.set(step, perStep);
    }
  }
  const types = new Map(tasks.map((task) => [task.name ?? '', task.type]));
  const names = [...new Set([...tasks.map((task) => task.name ?? ''), ...own.keys(), ...items.keys()])];
  return new Map(
    names.map((name) => {
      const mine = [...(own.get(name) ?? [])].sort(byAttempt);
      const latest = mine.at(-1);
      const itemViews = [...(items.get(name) ?? new Map<number, ContractWorkflowRunStep[]>()).entries()]
        .sort(([a], [b]) => a - b)
        .map(([index, rows]): ItemView => {
          const sorted = [...rows].sort(byAttempt);
          return { index, attempts: sorted, status: attemptStatus(sorted.at(-1)?.status) };
        });
      // The step's row is authoritative; failing that (fan-out in progress, row not yet written), its elements.
      const status: RunStatus = latest
        ? attemptStatus(latest.status)
        : itemViews.length > 0
          ? itemsStatus(itemViews)
          : 'queued';
      const waitingApproval =
        types.get(name) === 'approval' && (latest?.status === 'running' || latest?.status === 'starting');
      return [name, { name, status, attempts: mine, latest, items: itemViews, waitingApproval }];
    }),
  );
}

/** The `approval` steps awaiting a decision, in the order of the definition. */
export const waitingApprovals = (views: Map<string, StepRunView>): StepRunView[] =>
  [...views.values()].filter((view) => view.waitingApproval);
