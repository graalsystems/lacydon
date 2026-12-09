// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import { scheduleFromValues, type ContractWorkflow } from '@/api/contract';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import {
  DEFAULT_RETRY_DELAY_SECONDS,
  MAX_RETRIES,
  MAX_RETRY_DELAY_SECONDS,
  retryFields,
  validRetries,
  validRetryDelay,
} from '@/features/orchestration/orchestration-forms';
import { isMarkerType, isStepType } from './graph/step-types';

/**
 * Étape « Tâches » de l'assistant de workflow — la logique pure, testée seule
 * (`workflow-tasks.test.ts`). Revue du 27/09 (CW-11) : l'assistant créait des workflows SANS
 * AUCUNE étape, alors que l'acte 4 prévoit « un workflow à 2 étapes (le job + une vérification) ».
 *
 * Forme au contrat (`merged.yaml`, schéma `Task`, discriminant `type`) :
 *   - `JobTask`       `{type: 'job', name, ref, depends}` — `ref` = l'identifiant du job lancé ;
 *   - `ScriptTask`    `{type: 'script', name, script, depends}` — une vérification, par exemple ;
 *   - `WorkflowTask`  `{type: 'workflow', name, ref, depends}` — un sous-workflow du même projet,
 *     attendu jusqu'à sa fin (2026-10-19) ;
 *   - `ConditionTask` `{type: 'condition', name, expression, depends}` — fausse, l'étape et ce qui en
 *     dépend sont sautés (`skipped`) ;
 *   - `TimeTask`      `{type: 'time', name, duration_seconds | until, depends}` — une attente, sans pod ;
 *   - `ErrorTask`     `{type: 'error', name, message, depends}` — fait échouer le run.
 * `depends` porte les NOMS des tâches précédentes. Pas de tâche `start` / `end` : le moteur construit
 * son graphe depuis les `depends` seuls. Seules les étapes qui LANCENT un run (job, script,
 * sous-workflow) se reprennent : `retries` n'est écrit que pour elles.
 *
 * Valeurs plates (règle du pattern) : une ligne par tâche, repérée par un numéro stable
 * (`taskRows`), et ses champs `task<n>Name`, `task<n>Kind`, `task<n>Ref`, `task<n>Script`,
 * `task<n>After` (numéro de la ligne dont elle dépend, ou `none`), `task<n>Retries` /
 * `task<n>RetryDelay` (reprises, 2026-10-10), et depuis le 2026-10-19 `task<n>Workflow`,
 * `task<n>Expression`, `task<n>WaitMode` (`duration` ou `until`, exclusifs), `task<n>Duration`,
 * `task<n>Until`, `task<n>Message`. Retirer une ligne ne renumérote pas les autres : leurs
 * dépendances restent justes.
 */
export const NO_DEPENDENCY = 'none';
export const TASK_KINDS = ['job', 'script', 'workflow', 'condition', 'time', 'error'] as const;
export type TaskKind = (typeof TASK_KINDS)[number];
/** Les natures qui lancent un run : seules elles ont des reprises. */
export const LAUNCHING_KINDS: readonly string[] = ['job', 'script', 'workflow'];
export const WAIT_MODES = ['duration', 'until'] as const;

const isKind = (value: unknown): value is TaskKind =>
  typeof value === 'string' && (TASK_KINDS as readonly string[]).includes(value);

/**
 * Le libellé traduit d'un type d'étape — les 12 du contrat (ADR 0102) ; un type inconnu (`start`,
 * `end`…) s'affiche tel quel.
 */
export const taskKindLabel = (t: TFunction, type: string | undefined): string =>
  isStepType(type)
    ? t(`workflowEditor.types.${type}`)
    : isMarkerType(type)
      ? t(`workflowEditor.markers.${type}`)
      : (type ?? '—');

/** Bornes du contrat (`TimeTask.duration_seconds`, `ConditionTask.expression`, `ErrorTask.message`). */
export const MAX_WAIT_SECONDS = 604_800;
export const MAX_EXPRESSION_LENGTH = 1024;
export const MAX_MESSAGE_LENGTH = 4096;

type TaskField =
  | 'Name'
  | 'Kind'
  | 'Ref'
  | 'Script'
  | 'After'
  | 'Retries'
  | 'RetryDelay'
  | 'Workflow'
  | 'Expression'
  | 'WaitMode'
  | 'Duration'
  | 'Until'
  | 'Message';

export const taskKey = (row: number, field: TaskField) => `task${row}${field}`;

export const taskRows = (values: FormValues): number[] =>
  Array.isArray(values['taskRows'])
    ? (values['taskRows'] as unknown[]).filter((row): row is number => Number.isInteger(row))
    : [];

const str = (values: FormValues, key: string): string => {
  const value = values[key];
  return typeof value === 'string' ? value.trim() : '';
};

/** Le champ `script` du pattern stocke une ligne par entrée : on le relit en texte. */
const scriptOf = (values: FormValues, row: number): string => {
  const value = values[taskKey(row, 'Script')];
  return (
    Array.isArray(value) ? value.map(String).join('\n') : typeof value === 'string' ? value : ''
  ).trim();
};

/** Une date ISO 8601 AVEC fuseau (`Z` ou `±hh:mm`) : le serveur la lit en `Instant`. */
const ISO_INSTANT = /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})$/u;
export const validInstant = (value: string): boolean =>
  ISO_INSTANT.test(value) && !Number.isNaN(Date.parse(value));

const validDuration = (value: unknown): boolean =>
  typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= MAX_WAIT_SECONDS;

/** Une ligne neuve : un job, qui dépend de la précédente (enchaînement, le cas de l'acte 4). */
export function addTask(values: FormValues): FormValues {
  const rows = taskRows(values);
  const row = rows.length === 0 ? 1 : Math.max(...rows) + 1;
  const previous = rows.at(-1);
  return {
    taskRows: [...rows, row],
    [taskKey(row, 'Name')]: '',
    [taskKey(row, 'Kind')]: 'job',
    [taskKey(row, 'Ref')]: '',
    [taskKey(row, 'Script')]: [''],
    [taskKey(row, 'After')]: previous === undefined ? NO_DEPENDENCY : String(previous),
    [taskKey(row, 'Retries')]: 0,
    [taskKey(row, 'RetryDelay')]: DEFAULT_RETRY_DELAY_SECONDS,
    [taskKey(row, 'Workflow')]: '',
    [taskKey(row, 'Expression')]: '',
    [taskKey(row, 'WaitMode')]: 'duration',
    [taskKey(row, 'Duration')]: 60,
    [taskKey(row, 'Until')]: '',
    [taskKey(row, 'Message')]: '',
  };
}

/** Retirer une ligne : celles qui en dépendaient ne dépendent plus de rien. */
export function removeTask(values: FormValues, row: number): FormValues {
  const rows = taskRows(values).filter((candidate) => candidate !== row);
  const patch: FormValues = { taskRows: rows };
  for (const other of rows)
    if (values[taskKey(other, 'After')] === String(row)) patch[taskKey(other, 'After')] = NO_DEPENDENCY;
  return patch;
}

const NAME = /^[a-z0-9][a-z0-9-]{0,62}$/u;

/**
 * Schéma de l'étape. Les messages sont des clés du pattern (`required`, `invalidName`) ou des
 * phrases déjà traduites (`t`), que `FormFields` affiche telles quelles. La grammaire d'une condition
 * est vérifiée par le serveur (400 `WORKFLOW_INVALID` qui dit où) : ici, présence et longueur.
 */
export const tasksSchema = (t: TFunction) =>
  z.custom<FormValues>().superRefine((values, context) => {
    const rows = taskRows(values);
    if (rows.length === 0) {
      context.addIssue({ code: 'custom', path: ['taskRows'], message: t('workflows.tasks.atLeastOne') });
      return;
    }
    const issue = (row: number, field: TaskField, message: string) =>
      context.addIssue({ code: 'custom', path: [taskKey(row, field)], message });
    const names = new Map<string, number>();
    for (const row of rows) {
      const name = str(values, taskKey(row, 'Name'));
      if (!name) issue(row, 'Name', 'required');
      else if (!NAME.test(name)) issue(row, 'Name', 'invalidName');
      else if (names.has(name)) issue(row, 'Name', t('workflows.tasks.duplicateName'));
      else names.set(name, row);

      const kind = values[taskKey(row, 'Kind')];
      if (!isKind(kind)) issue(row, 'Kind', 'required');
      if (kind === 'job' && !str(values, taskKey(row, 'Ref'))) issue(row, 'Ref', 'required');
      if (kind === 'script' && !scriptOf(values, row)) issue(row, 'Script', 'required');
      if (kind === 'workflow' && !str(values, taskKey(row, 'Workflow'))) issue(row, 'Workflow', 'required');
      if (kind === 'condition') {
        const expression = str(values, taskKey(row, 'Expression'));
        if (!expression) issue(row, 'Expression', 'required');
        else if (expression.length > MAX_EXPRESSION_LENGTH)
          issue(row, 'Expression', t('workflows.tasks.tooLong', { max: MAX_EXPRESSION_LENGTH }));
      }
      if (kind === 'time') {
        if (values[taskKey(row, 'WaitMode')] === 'until') {
          if (!validInstant(str(values, taskKey(row, 'Until'))))
            issue(row, 'Until', t('workflows.tasks.invalidUntil'));
        } else if (!validDuration(values[taskKey(row, 'Duration')]))
          issue(row, 'Duration', t('workflows.tasks.invalidDuration', { max: MAX_WAIT_SECONDS }));
      }
      if (kind === 'error' && str(values, taskKey(row, 'Message')).length > MAX_MESSAGE_LENGTH)
        issue(row, 'Message', t('workflows.tasks.tooLong', { max: MAX_MESSAGE_LENGTH }));

      if (LAUNCHING_KINDS.includes(String(kind))) {
        if (!validRetries(values[taskKey(row, 'Retries')]))
          issue(row, 'Retries', t('orchestration.retries.invalidRetries'));
        if (!validRetryDelay(values[taskKey(row, 'RetryDelay')]))
          issue(row, 'RetryDelay', t('orchestration.retries.invalidDelay'));
      }

      // Une dépendance désigne une ligne ANTÉRIEURE : pas de cycle possible par construction.
      const after = values[taskKey(row, 'After')];
      if (after !== NO_DEPENDENCY && !rows.slice(0, rows.indexOf(row)).map(String).includes(String(after)))
        issue(row, 'After', 'invalid');
    }
  });

/** Les noms des étapes en amont d'une ligne (sa chaîne de dépendances), que sa condition peut citer. */
export function upstreamNames(values: FormValues, row: number): string[] {
  const rows = taskRows(values);
  const names: string[] = [];
  let current = values[taskKey(row, 'After')];
  const seen = new Set<string>();
  while (current !== NO_DEPENDENCY && current !== undefined && !seen.has(String(current))) {
    seen.add(String(current));
    const parent = rows.find((other) => String(other) === String(current));
    if (parent === undefined) break;
    const name = str(values, taskKey(parent, 'Name'));
    if (name) names.unshift(name);
    current = values[taskKey(parent, 'After')];
  }
  return names;
}

/**
 * Champs d'une ligne, décrits pour `FormFields`. `workflows` : les workflows du projet qu'une étape
 * peut lancer — le workflow édité en est déjà retiré par l'appelant (un workflow ne se lance pas
 * lui-même ; le serveur refuse aussi tout cycle indirect).
 */
export function taskFields(
  t: TFunction,
  values: FormValues,
  row: number,
  jobs: FieldOption[],
  workflows: FieldOption[] = [],
): FieldSpec[] {
  const rows = taskRows(values);
  const earlier = rows.slice(0, rows.indexOf(row));
  const kindIs = (kind: TaskKind) => (current: Record<string, unknown>) =>
    current[taskKey(row, 'Kind')] === kind;
  const upstream = upstreamNames(values, row);
  return [
    {
      name: taskKey(row, 'Name'),
      kind: 'text',
      label: t('workflows.tasks.name'),
      required: true,
      placeholder: rows.indexOf(row) === 0 ? 'ingestion' : 'verification',
    },
    {
      name: taskKey(row, 'Kind'),
      kind: 'select',
      label: t('workflows.tasks.kind'),
      required: true,
      options: TASK_KINDS.map((kind) => ({ value: kind, label: t(`workflows.tasks.kinds.${kind}`) })),
    },
    {
      name: taskKey(row, 'Ref'),
      kind: 'select',
      label: t('workflows.tasks.job'),
      required: true,
      options: jobs,
      visibleWhen: kindIs('job'),
    },
    {
      name: taskKey(row, 'Workflow'),
      kind: 'select',
      label: t('workflows.tasks.workflow'),
      description: t('workflows.tasks.workflowHelp'),
      required: true,
      options: workflows,
      visibleWhen: kindIs('workflow'),
    },
    {
      name: taskKey(row, 'After'),
      kind: 'select',
      label: t('workflows.tasks.after'),
      options: [
        { value: NO_DEPENDENCY, label: t('workflows.tasks.noDependency') },
        ...earlier.map((other) => ({
          value: String(other),
          label:
            str(values, taskKey(other, 'Name')) ||
            t('workflows.tasks.untitled', { position: rows.indexOf(other) + 1 }),
        })),
      ],
    },
    {
      name: taskKey(row, 'Script'),
      kind: 'script',
      label: t('workflows.tasks.script'),
      description: t('workflows.tasks.scriptHelp'),
      required: true,
      rows: 4,
      visibleWhen: kindIs('script'),
    },
    {
      name: taskKey(row, 'Expression'),
      kind: 'textarea',
      label: t('workflows.tasks.expression'),
      description:
        upstream.length > 0
          ? `${t('workflows.tasks.expressionHelp')} ${t('workflows.tasks.expressionUpstream', { steps: upstream.join(', ') })}`
          : `${t('workflows.tasks.expressionHelp')} ${t('workflows.tasks.expressionNoUpstream')}`,
      placeholder: `steps.${upstream.at(-1) ?? 'ingestion'}.results.rows > 0`,
      required: true,
      rows: 2,
      wide: true,
      visibleWhen: kindIs('condition'),
    },
    {
      name: taskKey(row, 'WaitMode'),
      kind: 'select',
      label: t('workflows.tasks.waitMode'),
      required: true,
      options: WAIT_MODES.map((mode) => ({ value: mode, label: t(`workflows.tasks.waitModes.${mode}`) })),
      visibleWhen: kindIs('time'),
    },
    {
      name: taskKey(row, 'Duration'),
      kind: 'number',
      label: t('workflows.tasks.duration'),
      description: t('workflows.tasks.durationHelp'),
      required: true,
      min: 0,
      max: MAX_WAIT_SECONDS,
      visibleWhen: (current) => kindIs('time')(current) && current[taskKey(row, 'WaitMode')] !== 'until',
    },
    {
      name: taskKey(row, 'Until'),
      kind: 'text',
      label: t('workflows.tasks.until'),
      description: t('workflows.tasks.untilHelp'),
      placeholder: '2026-10-20T06:00:00Z',
      required: true,
      visibleWhen: (current) => kindIs('time')(current) && current[taskKey(row, 'WaitMode')] === 'until',
    },
    {
      name: taskKey(row, 'Message'),
      kind: 'textarea',
      label: t('workflows.tasks.message'),
      description: t('workflows.tasks.messageHelp'),
      rows: 2,
      wide: true,
      visibleWhen: kindIs('error'),
    },
    {
      name: taskKey(row, 'Retries'),
      kind: 'number',
      label: t('orchestration.retries.retries'),
      description: t('orchestration.retries.retriesHelp'),
      min: 0,
      max: MAX_RETRIES,
      visibleWhen: (current) => LAUNCHING_KINDS.includes(String(current[taskKey(row, 'Kind')])),
    },
    {
      name: taskKey(row, 'RetryDelay'),
      kind: 'number',
      label: t('orchestration.retries.delay'),
      description: t('orchestration.retries.delayHelp'),
      min: 0,
      max: MAX_RETRY_DELAY_SECONDS,
      visibleWhen: (current) =>
        LAUNCHING_KINDS.includes(String(current[taskKey(row, 'Kind')])) &&
        Number(current[taskKey(row, 'Retries')] ?? 0) > 0,
    },
  ];
}

type Retry = { retries?: number; retry_delay_seconds?: number };
type Base = { name: string; depends?: string[] };
export type ContractTask =
  | ({ type: 'job'; ref: string } & Base & Retry)
  | ({ type: 'script'; script: string } & Base & Retry)
  | ({ type: 'workflow'; ref: string } & Base & Retry)
  | ({ type: 'condition'; expression: string } & Base)
  | ({ type: 'time'; duration_seconds?: number; until?: string } & Base)
  | ({ type: 'error'; message?: string } & Base);

/**
 * Les workflows qu'une étape « sous-workflow » peut lancer : ceux du projet, SAUF le workflow édité
 * (`currentId`), qui ne se lance pas lui-même.
 */
export function subWorkflowOptions(
  workflows: readonly { id?: string; name?: string }[],
  currentId: string | undefined,
): FieldOption[] {
  return workflows
    .filter((workflow): workflow is { id: string; name?: string } => Boolean(workflow.id))
    .filter((workflow) => workflow.id !== currentId)
    .map((workflow) => ({ value: workflow.id, label: workflow.name ?? workflow.id }));
}

/** Valeurs → `Workflow.tasks` du contrat. */
export function toTasks(values: FormValues): ContractTask[] {
  const rows = taskRows(values);
  return rows.map((row): ContractTask => {
    const name = str(values, taskKey(row, 'Name'));
    const after = values[taskKey(row, 'After')];
    const parent = rows.find((other) => String(other) === String(after));
    const depends = parent === undefined ? {} : { depends: [str(values, taskKey(parent, 'Name'))] };
    // Zéro reprise : rien n'est écrit (absent = aucune reprise, au contrat).
    const retry = retryFields(values[taskKey(row, 'Retries')], values[taskKey(row, 'RetryDelay')]);
    switch (values[taskKey(row, 'Kind')]) {
      case 'script':
        return { type: 'script', name, script: scriptOf(values, row), ...depends, ...retry };
      case 'workflow':
        return { type: 'workflow', name, ref: str(values, taskKey(row, 'Workflow')), ...depends, ...retry };
      case 'condition':
        return { type: 'condition', name, expression: str(values, taskKey(row, 'Expression')), ...depends };
      case 'time': {
        const wait =
          values[taskKey(row, 'WaitMode')] === 'until'
            ? { until: str(values, taskKey(row, 'Until')) }
            : { duration_seconds: Number(values[taskKey(row, 'Duration')] ?? 0) };
        return { type: 'time', name, ...wait, ...depends };
      }
      case 'error': {
        const message = str(values, taskKey(row, 'Message'));
        return { type: 'error', name, ...(message ? { message } : {}), ...depends };
      }
      default:
        return { type: 'job', name, ref: str(values, taskKey(row, 'Ref')), ...depends, ...retry };
    }
  });
}

/** Valeurs → corps de `POST /projects/{id}/workflows` (schéma `Workflow`), tâches comprises. */
export function toWorkflowPayload(values: FormValues): ContractWorkflow {
  const description = String(values['description'] ?? '').trim();
  return {
    name: String(values['name'] ?? '').trim(),
    ...(description ? { description } : {}),
    tasks: toTasks(values),
    // Un workflow planifié nomme son infrastructure (`CronSchedule.infrastructure_id`, 400 à chaque
    // échéance sinon) et sa politique de rattrapage (`catch_up`), depuis le 2026-10-10.
    schedule: scheduleFromValues(values, undefined),
  };
}
