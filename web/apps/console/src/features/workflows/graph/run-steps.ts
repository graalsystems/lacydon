// SPDX-License-Identifier: Apache-2.0
import type { ContractTask, ContractWorkflowRunStep } from '@/api/contract';
import type { RunStatus } from '@/components/patterns';
import { attemptStatus } from '@/features/orchestration/orchestration-forms';

/**
 * L'état d'un run de workflow par étape, depuis ses tentatives (`GET …/steps`, ADR 0102) : une étape
 * reprise a plusieurs tentatives, un `for_each` a une ligne par élément (`<étape>[i]`), regroupées ici
 * sous leur étape. La page du run en tire la couleur des nœuds, les sorties et les approbations en attente.
 */
export type ItemView = { index: number; status: RunStatus; attempts: ContractWorkflowRunStep[] };

export type StepRunView = {
  name: string;
  status: RunStatus;
  /** Toutes les tentatives de l'étape elle-même, de la plus ancienne à la plus récente. */
  attempts: ContractWorkflowRunStep[];
  latest: ContractWorkflowRunStep | undefined;
  /** Les éléments d'un éventail, par indice croissant. */
  items: ItemView[];
  /** Une étape `approval` dont la tentative attend une décision. */
  waitingApproval: boolean;
};

const ITEM_ROW = /^(.*)\[(\d+)\]$/u;

/** `extraire[3]` → `{ step: 'extraire', index: 3 }` ; une étape ordinaire → `index` absent. */
export function parseTaskName(taskName: string): { step: string; index?: number } {
  const match = ITEM_ROW.exec(taskName);
  return match ? { step: match[1]!, index: Number(match[2]) } : { step: taskName };
}

const byAttempt = (a: ContractWorkflowRunStep, b: ContractWorkflowRunStep) =>
  (a.attempt ?? 0) - (b.attempt ?? 0) || (a.created ?? '').localeCompare(b.created ?? '');

/** Le statut d'un ensemble d'éléments : en échec si l'un l'est (après ses reprises), en cours si l'un tourne. */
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
      // La ligne de l'étape fait foi ; à défaut (éventail en cours, ligne pas encore écrite), ses éléments.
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

/** Les étapes `approval` qui attendent une décision, dans l'ordre de la définition. */
export const waitingApprovals = (views: Map<string, StepRunView>): StepRunView[] =>
  [...views.values()].filter((view) => view.waitingApproval);
