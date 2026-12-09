// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { workflowEditorFr } from '@/i18n/locales/workflow-editor.fr';
import type { Problem } from './workflow-graph';

const COMMON = workflowEditorFr.common;
const FIELDS = workflowEditorFr.fields;

/** Le libellé traduit d'un champ (clé du contrat), ou la clé elle-même quand la console ne la connaît pas. */
export function fieldLabel(t: TFunction, key: string | undefined, stepType?: string): string {
  if (!key) return '';
  if (key === 'ref' && stepType === 'workflow') return t('workflowEditor.fields.workflowRef');
  if (key in COMMON) return t(`workflowEditor.common.${key as keyof typeof COMMON}`);
  if (key === 'ref') return t('workflowEditor.fields.ref');
  if (key in FIELDS) return t(`workflowEditor.fields.${key as keyof typeof FIELDS}`);
  if (key === 'max_parallel_tasks') return t('workflowEditor.settings.maxParallelTasks');
  if (key === 'max_active_runs') return t('workflowEditor.settings.maxActiveRuns');
  if (key === 'schedule.cron_expression') return t('workflows.fields.cronExpression');
  if (key === 'schedule.infrastructure_id') return t('orchestration.schedule.infrastructure');
  if (key === 'schedule.catch_up') return t('orchestration.schedule.catchUp');
  if (key === 'sla.max_age_seconds') return t('workflowEditor.sla.maxAge');
  if (key === 'sla.slow_factor') return t('workflowEditor.sla.slowFactor');
  if (key === 'sla.timeout_fraction') return t('workflowEditor.sla.timeoutFraction');
  return key;
}

/** Le message traduit d'un problème de validation locale. */
export function problemMessage(t: TFunction, problem: Problem, stepType?: string): string {
  const options: Record<string, string | number> = {
    field: fieldLabel(t, problem.field, stepType),
    step: '',
    ...problem.params,
  };
  // Les paramètres varient selon le code : le typage des interpolations d'i18next ne suit pas une union.
  const translate = t as unknown as (key: string, values: Record<string, string | number>) => string;
  return translate(
    `workflowEditor.problems.${problem.code}` satisfies `workflowEditor.problems.${string}`,
    options,
  );
}
