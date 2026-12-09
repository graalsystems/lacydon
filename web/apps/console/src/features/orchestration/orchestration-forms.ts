// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import {
  CATCH_UP_POLICIES,
  cronOf,
  DEFAULT_CATCH_UP,
  DEFAULT_TIMEZONE,
  TRIGGER_END_STATUSES,
  type ContractBackfill,
  type ContractTrigger,
  type CreateBackfillInput,
  type TriggerEndStatus,
  type TriggerType,
} from '@/api/contract';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import type { RunStatus } from '@/components/patterns';

/**
 * Logique pure de l'orchestration côté console (2026-10-10), testée seule
 * (`orchestration-forms.test.ts`) : champs de planification partagés (infrastructure, fuseau,
 * rattrapage), reprises d'étape, backfills, déclencheurs, et l'extrait de signature d'un webhook.
 * Les valeurs restent PLATES (règle des patterns) ; ce module reconstruit la forme du contrat.
 */

const text = (value: unknown): string => (typeof value === 'string' ? value.trim() : '');
const isCron = (values: Record<string, unknown>) => values['scheduleType'] === 'cron';

// --- planification : infrastructure, fuseau, rattrapage --------------------------------------

/**
 * Les trois champs qu'une planification cron exige en plus de son expression. Ils s'ajoutent
 * derrière `scheduleType` / `cronExpression` dans les formulaires existants (assistant de job,
 * définition d'un job, résumé et assistant d'un workflow).
 */
export function cronScheduleFields(
  t: TFunction,
  infrastructures: FieldOption[],
  options: { timezone?: boolean } = {},
): FieldSpec[] {
  return [
    {
      name: 'infrastructureId',
      kind: 'select',
      label: t('orchestration.schedule.infrastructure'),
      description: t('orchestration.schedule.infrastructureHelp'),
      required: true,
      options: infrastructures,
      visibleWhen: isCron,
    },
    ...(options.timezone
      ? [
          {
            name: 'timezone',
            kind: 'text',
            label: t('orchestration.schedule.timezone'),
            description: t('orchestration.schedule.timezoneHelp'),
            placeholder: DEFAULT_TIMEZONE,
            visibleWhen: isCron,
          } satisfies FieldSpec,
        ]
      : []),
    catchUpField(t),
  ];
}

export const catchUpField = (t: TFunction): FieldSpec => ({
  name: 'catchUp',
  kind: 'select',
  label: t('orchestration.schedule.catchUp'),
  description: t('orchestration.schedule.catchUpHelp'),
  required: true,
  options: CATCH_UP_POLICIES.map((policy) => ({
    value: policy,
    label: t(`orchestration.schedule.catchUpPolicies.${policy}`),
  })),
  visibleWhen: isCron,
});

/** Un cron sans infrastructure finit en 400 `MISSING_PARAMETER` à CHAQUE échéance : refusé avant l'envoi. */
export const cronNeedsInfrastructure = (values: { scheduleType?: unknown; infrastructureId?: unknown }) =>
  values.scheduleType !== 'cron' || text(values.infrastructureId) !== '';

/** Valeurs initiales de planification d'une ressource existante (définition, résumé). */
export function scheduleValues(
  schedule: { type?: string } | undefined | null,
  fallbackInfrastructure: string | undefined,
): FormValues {
  const cron = cronOf(schedule);
  return {
    scheduleType: cron ? 'cron' : 'once',
    cronExpression: cron?.cron_expression ?? '',
    infrastructureId: cron?.infrastructure_id ?? fallbackInfrastructure ?? '',
    timezone: cron?.timezone ?? '',
    catchUp: cron?.catch_up ?? DEFAULT_CATCH_UP,
  };
}

// --- reprises d'une étape de workflow ---------------------------------------------------------

export const MAX_RETRIES = 10;
export const MAX_RETRY_DELAY_SECONDS = 86_400;
export const DEFAULT_RETRY_DELAY_SECONDS = 10;

export const validRetries = (value: unknown): boolean =>
  value === undefined ||
  value === '' ||
  (typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= MAX_RETRIES);

export const validRetryDelay = (value: unknown): boolean =>
  value === undefined ||
  value === '' ||
  (typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= MAX_RETRY_DELAY_SECONDS);

/**
 * Champs `retries` / `retry_delay_seconds` d'une étape → forme du contrat. Zéro reprise : rien n'est
 * écrit (absent = aucune, au contrat), ni le délai, qui ne servirait à rien.
 */
export function retryFields(
  retries: unknown,
  delay: unknown,
): { retries?: number; retry_delay_seconds?: number } {
  if (typeof retries !== 'number' || retries <= 0) return {};
  return {
    retries,
    retry_delay_seconds: typeof delay === 'number' && delay >= 0 ? delay : DEFAULT_RETRY_DELAY_SECONDS,
  };
}

/** « 2 reprises · 30 s », ou « aucune ». */
export function retrySummary(t: TFunction, task: { retries?: number; retry_delay_seconds?: number }): string {
  if (!task.retries) return t('orchestration.retries.none');
  return t('orchestration.retries.summary', {
    count: task.retries,
    delay: task.retry_delay_seconds ?? DEFAULT_RETRY_DELAY_SECONDS,
  });
}

/** Statut d'une tentative (`WorkflowRunStep.status`) → pastille de la console. */
export function attemptStatus(status: string | undefined): RunStatus {
  switch (status) {
    case 'starting':
      return 'pending';
    case 'running':
      return 'running';
    case 'succeeded':
      return 'succeeded';
    case 'failed':
      return 'failed';
    // Une condition fausse et ce qui en dépend (2026-10-19).
    case 'skipped':
      return 'skipped';
    default:
      return 'queued';
  }
}

// --- backfills --------------------------------------------------------------------------------

export const MAX_BACKFILL_PARALLEL = 5;

/** `2026-10-01` ou `2026-10-01T06:00:00Z` → ISO 8601 complet, ou `undefined` si la date est illisible. */
export function toIsoDate(value: unknown): string | undefined {
  const raw = text(value);
  if (!raw) return undefined;
  const ms = Date.parse(raw);
  return Number.isNaN(ms) ? undefined : new Date(ms).toISOString();
}

/**
 * Schéma du formulaire de backfill. `now` est injecté (testable, et le mock a une horloge figée) :
 * le backend refuse une fin dans le futur (400 `BACKFILL_INVALID`), on le dit avant l'aller-retour.
 */
export const backfillSchema = (t: TFunction, now: () => Date = () => new Date()) =>
  z.custom<FormValues>().superRefine((values, context) => {
    const start = toIsoDate(values['start']);
    const end = toIsoDate(values['end']);
    if (!start)
      context.addIssue({
        code: 'custom',
        path: ['start'],
        message: t('orchestration.backfills.invalidDate'),
      });
    if (!end)
      context.addIssue({ code: 'custom', path: ['end'], message: t('orchestration.backfills.invalidDate') });
    if (end && Date.parse(end) > now().getTime())
      context.addIssue({ code: 'custom', path: ['end'], message: t('orchestration.backfills.endInFuture') });
    if (start && end && Date.parse(end) < Date.parse(start))
      context.addIssue({
        code: 'custom',
        path: ['end'],
        message: t('orchestration.backfills.endBeforeStart'),
      });
    const parallel = values['maxParallel'];
    if (
      typeof parallel !== 'number' ||
      !Number.isInteger(parallel) ||
      parallel < 1 ||
      parallel > MAX_BACKFILL_PARALLEL
    )
      context.addIssue({
        code: 'custom',
        path: ['maxParallel'],
        message: t('orchestration.backfills.invalidParallel'),
      });
  });

/** Valeur du sélecteur qui veut dire « l'infrastructure de la planification » (jamais envoyée). */
export const SCHEDULE_INFRASTRUCTURE = 'schedule';

export const backfillFields = (t: TFunction, infrastructures: FieldOption[]): FieldSpec[] => [
  {
    name: 'start',
    kind: 'text',
    label: t('orchestration.backfills.start'),
    description: t('orchestration.backfills.dateHelp'),
    placeholder: '2026-10-01',
    required: true,
  },
  {
    name: 'end',
    kind: 'text',
    label: t('orchestration.backfills.end'),
    description: t('orchestration.backfills.dateHelp'),
    placeholder: '2026-10-07',
    required: true,
  },
  {
    name: 'maxParallel',
    kind: 'number',
    label: t('orchestration.backfills.maxParallel'),
    description: t('orchestration.backfills.maxParallelHelp'),
    required: true,
    min: 1,
    max: MAX_BACKFILL_PARALLEL,
  },
  {
    name: 'infrastructureId',
    kind: 'select',
    label: t('orchestration.backfills.infrastructure'),
    description: t('orchestration.backfills.infrastructureHelp'),
    options: [
      { value: SCHEDULE_INFRASTRUCTURE, label: t('orchestration.backfills.defaultInfrastructure') },
      ...infrastructures,
    ],
  },
];

export const backfillDefaults = (): FormValues => ({
  start: '',
  end: '',
  maxParallel: 1,
  infrastructureId: SCHEDULE_INFRASTRUCTURE,
});

/** Valeurs → corps de `POST …/backfills`. */
export function toBackfillPayload(values: FormValues): CreateBackfillInput {
  const infrastructure = text(values['infrastructureId']);
  return {
    start: toIsoDate(values['start']) ?? '',
    end: toIsoDate(values['end']) ?? '',
    max_parallel: typeof values['maxParallel'] === 'number' ? values['maxParallel'] : 1,
    ...(infrastructure && infrastructure !== SCHEDULE_INFRASTRUCTURE
      ? { infrastructure_id: infrastructure }
      : {}),
  };
}

/** Échéances terminées (réussies, échouées ou annulées) sur le total. */
export function backfillProgress(backfill: ContractBackfill): {
  done: number;
  total: number;
  percent: number;
} {
  const total = backfill.total ?? 0;
  const done = (backfill.succeeded ?? 0) + (backfill.failed ?? 0) + (backfill.cancelled ?? 0);
  return { done, total, percent: total > 0 ? Math.min(100, Math.round((done / total) * 100)) : 0 };
}

/** Pastille d'un backfill : en cours, terminé (échoué s'il compte des échecs), annulé. */
export function backfillStatus(backfill: ContractBackfill): RunStatus {
  if (backfill.status === 'running') return 'running';
  if (backfill.status === 'cancelled') return 'cancelled';
  return (backfill.failed ?? 0) > 0 ? 'failed' : 'succeeded';
}

// --- déclencheurs -----------------------------------------------------------------------------

const STATUS_FIELDS: Record<TriggerEndStatus, string> = {
  complete: 'onComplete',
  failed: 'onFailed',
  killed: 'onKilled',
};

export type TriggerCatalog = {
  jobs: FieldOption[];
  workflows: FieldOption[];
  buckets: FieldOption[];
  infrastructures: FieldOption[];
};

const typeIs = (type: TriggerType) => (values: Record<string, unknown>) => values['type'] === type;
const targetIs = (kind: 'job' | 'workflow') => (values: Record<string, unknown>) =>
  values['targetKind'] === kind;
const sourceIs = (kind: 'job' | 'workflow') => (values: Record<string, unknown>) =>
  values['type'] === 'run_completed' && values['sourceKind'] === kind;

export function triggerFields(t: TFunction, catalog: TriggerCatalog): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('orchestration.triggers.fields.name'),
      required: true,
      placeholder: 'apres-ingestion',
    },
    { name: 'description', kind: 'text', label: t('orchestration.triggers.fields.description') },
    {
      name: 'type',
      kind: 'select',
      label: t('orchestration.triggers.fields.type'),
      required: true,
      options: (['run_completed', 'object_created', 'webhook'] as const).map((type) => ({
        value: type,
        label: t(`orchestration.triggers.types.${type}`),
      })),
      wide: true,
    },
    {
      name: 'sourceKind',
      kind: 'select',
      label: t('orchestration.triggers.fields.sourceKind'),
      required: true,
      options: (['job', 'workflow'] as const).map((kind) => ({
        value: kind,
        label: t(`orchestration.triggers.kinds.${kind}`),
      })),
      visibleWhen: typeIs('run_completed'),
    },
    {
      name: 'sourceJob',
      kind: 'select',
      label: t('orchestration.triggers.fields.sourceJob'),
      required: true,
      options: catalog.jobs,
      visibleWhen: sourceIs('job'),
    },
    {
      name: 'sourceWorkflow',
      kind: 'select',
      label: t('orchestration.triggers.fields.sourceWorkflow'),
      required: true,
      options: catalog.workflows,
      visibleWhen: sourceIs('workflow'),
    },
    {
      name: 'onComplete',
      kind: 'switch',
      label: t('orchestration.triggers.fields.onComplete'),
      visibleWhen: typeIs('run_completed'),
    },
    {
      name: 'onFailed',
      kind: 'switch',
      label: t('orchestration.triggers.fields.onFailed'),
      visibleWhen: typeIs('run_completed'),
    },
    {
      name: 'onKilled',
      kind: 'switch',
      label: t('orchestration.triggers.fields.onKilled'),
      visibleWhen: typeIs('run_completed'),
    },
    {
      name: 'sourceBucket',
      kind: 'select',
      label: t('orchestration.triggers.fields.sourceBucket'),
      required: true,
      options: catalog.buckets,
      visibleWhen: typeIs('object_created'),
    },
    {
      name: 'prefix',
      kind: 'text',
      label: t('orchestration.triggers.fields.prefix'),
      description: t('orchestration.triggers.fields.prefixHelp'),
      placeholder: 'entrants/',
      visibleWhen: typeIs('object_created'),
    },
    {
      name: 'targetKind',
      kind: 'select',
      label: t('orchestration.triggers.fields.targetKind'),
      required: true,
      options: (['job', 'workflow'] as const).map((kind) => ({
        value: kind,
        label: t(`orchestration.triggers.kinds.${kind}`),
      })),
    },
    {
      name: 'targetJob',
      kind: 'select',
      label: t('orchestration.triggers.fields.targetJob'),
      required: true,
      options: catalog.jobs,
      visibleWhen: targetIs('job'),
    },
    {
      name: 'targetWorkflow',
      kind: 'select',
      label: t('orchestration.triggers.fields.targetWorkflow'),
      required: true,
      options: catalog.workflows,
      visibleWhen: targetIs('workflow'),
    },
    {
      name: 'infrastructureId',
      kind: 'select',
      label: t('orchestration.triggers.fields.infrastructure'),
      description: t('orchestration.triggers.fields.infrastructureHelp'),
      required: true,
      options: catalog.infrastructures,
    },
    { name: 'enabled', kind: 'switch', label: t('orchestration.triggers.fields.enabled') },
  ];
}

export const triggerDefaults = (infrastructure: string | undefined): FormValues => ({
  name: '',
  description: '',
  type: 'run_completed',
  sourceKind: 'job',
  sourceJob: '',
  sourceWorkflow: '',
  onComplete: true,
  onFailed: false,
  onKilled: false,
  sourceBucket: '',
  prefix: '',
  targetKind: 'job',
  targetJob: '',
  targetWorkflow: '',
  infrastructureId: infrastructure ?? '',
  enabled: true,
});

const NAME = /^[a-z0-9][a-z0-9-]{1,62}$/u;
const target = (values: FormValues) =>
  text(values[values['targetKind'] === 'workflow' ? 'targetWorkflow' : 'targetJob']);
const source = (values: FormValues) =>
  text(values[values['sourceKind'] === 'workflow' ? 'sourceWorkflow' : 'sourceJob']);

/** Ce que le backend refuserait en 400 `TRIGGER_INVALID` ou `MISSING_PARAMETER`, dit avant l'envoi. */
export const triggerSchema = (t: TFunction) =>
  z.custom<FormValues>().superRefine((values, context) => {
    const issue = (path: string, message: string) =>
      context.addIssue({ code: 'custom', path: [path], message });
    if (!NAME.test(text(values['name']))) issue('name', 'invalidName');
    if (!target(values))
      issue(values['targetKind'] === 'workflow' ? 'targetWorkflow' : 'targetJob', 'required');
    if (!text(values['infrastructureId'])) issue('infrastructureId', 'required');
    if (values['type'] === 'run_completed') {
      const field = values['sourceKind'] === 'workflow' ? 'sourceWorkflow' : 'sourceJob';
      if (!source(values)) issue(field, 'required');
      else if (values['sourceKind'] === values['targetKind'] && source(values) === target(values))
        issue(field, t('orchestration.triggers.sameAsTarget'));
      if (!TRIGGER_END_STATUSES.some((status) => values[STATUS_FIELDS[status]] === true))
        issue('onComplete', t('orchestration.triggers.atLeastOneStatus'));
    }
    if (values['type'] === 'object_created' && !text(values['sourceBucket']))
      issue('sourceBucket', 'required');
  });

/** Valeurs → corps de `POST /projects/{projectId}/triggers` (schéma `Trigger`), champs du type seulement. */
export function toTriggerPayload(values: FormValues): ContractTrigger {
  const type = values['type'] as TriggerType;
  const description = text(values['description']);
  const base: ContractTrigger = {
    name: text(values['name']),
    ...(description ? { description } : {}),
    enabled: values['enabled'] !== false,
    type,
    target_kind: values['targetKind'] === 'workflow' ? 'workflow' : 'job',
    target_id: target(values),
    infrastructure_id: text(values['infrastructureId']),
  };
  if (type === 'run_completed')
    return {
      ...base,
      source_kind: values['sourceKind'] === 'workflow' ? 'workflow' : 'job',
      source_id: source(values),
      statuses: TRIGGER_END_STATUSES.filter((status) => values[STATUS_FIELDS[status]] === true),
    };
  if (type === 'object_created') {
    const prefix = text(values['prefix']);
    return {
      ...base,
      source_kind: 'bucket',
      source_id: text(values['sourceBucket']),
      ...(prefix ? { prefix } : {}),
    };
  }
  return base;
}

// --- webhook : URL et signature ------------------------------------------------------------

/** URL absolue du webhook : `apiUrl` peut être relative (`/api/v1`, même origine en production). */
export function webhookUrl(apiUrl: string, origin: string, triggerId: string): string {
  const base = /^https?:\/\//u.test(apiUrl)
    ? apiUrl
    : `${origin}${apiUrl.startsWith('/') ? '' : '/'}${apiUrl}`;
  return `${base.replace(/\/+$/u, '')}/triggers/${encodeURIComponent(triggerId)}/hooks`;
}

/**
 * Exemple d'appel signé. Il ne contient JAMAIS le secret (convention de `token-snippets.ts`) : `read -rs`
 * le lit au clavier, `openssl` signe `horodatage + "." + corps`, `curl` envoie les trois en-têtes.
 */
export function webhookCurl(url: string): string {
  return [
    'read -rs GRAAL_TRIGGER_SECRET',
    'BODY=\'{"source":"exemple"}\'',
    'TS=$(date +%s)',
    'SIG=$(printf \'%s.%s\' "$TS" "$BODY" | openssl dgst -sha256 -hmac "$GRAAL_TRIGGER_SECRET" -hex | sed \'s/^.* //\')',
    `curl -sS -X POST '${url}' \\`,
    "  -H 'Content-Type: application/json' \\",
    '  -H "X-Graal-Timestamp: $TS" \\',
    '  -H "X-Graal-Signature: sha256=$SIG" \\',
    '  -H "X-Graal-Delivery: $(date +%s%N)" \\',
    '  --data "$BODY"',
  ].join('\n');
}
