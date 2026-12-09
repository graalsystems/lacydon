// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import type { ContractTask, ContractWorkflowRunStep } from '@/api/contract';

/**
 * Où mène une étape (retour de Vincent du 2026-11-05, règle 21 des références) : une étape `job` mène à
 * son job, une étape `workflow` à son sous-workflow ; dans la vue d'un run (graphe coloré par le dernier
 * run, page d'un run), au RUN que l'étape a lancé quand il existe (`WorkflowRunStep.job_id` +
 * `job_run_id` de sa dernière tentative — pour un sous-workflow, `job_id` est le workflow et
 * `job_run_id` son run), sinon à la définition. Les autres types (condition, attente, appel HTTP…) ne
 * désignent aucun objet de la console : pas de lien.
 */
export type StepTarget = { kind: 'job' | 'workflow'; id: string };

/** L'objet que l'étape LANCE (le `ref` d'une étape `job` ou `workflow`), s'il est posé. */
export function stepTarget(task: ContractTask): StepTarget | undefined {
  const ref = typeof task.ref === 'string' ? task.ref.trim() : '';
  if (!ref) return undefined;
  if (task.type === 'job') return { kind: 'job', id: ref };
  if (task.type === 'workflow') return { kind: 'workflow', id: ref };
  return undefined;
}

export type StepLink = {
  href: string;
  /** `run` : le lien mène au run lancé par l'étape ; `definition` : au job ou au workflow. */
  via: 'run' | 'definition';
  /** Ce que le lien ouvre, pour son libellé : un job, un workflow, ou leur run. */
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

/** La dernière tentative de chaque étape (la plus haute `attempt`), éléments d'éventail exclus. */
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

/** Le libellé du lien d'une étape (infobulle et nom accessible). */
export function stepLinkLabel(t: TFunction, step: string, link: StepLink): string {
  if (link.via === 'run')
    return link.kind === 'workflow'
      ? t('workflowEditor.links.workflowRun', { step })
      : t('workflowEditor.links.jobRun', { step });
  return link.kind === 'workflow'
    ? t('workflowEditor.links.workflow', { step })
    : t('workflowEditor.links.job', { step });
}

/** Ce qu'un graphe en LECTURE pose sur le nœud d'une étape : le nom de ce qu'elle lance, et son lien. */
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
