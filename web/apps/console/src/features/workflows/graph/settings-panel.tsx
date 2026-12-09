// SPDX-License-Identifier: Apache-2.0
import { PlusIcon, Trash2Icon } from 'lucide-react';
import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { WORKFLOW_INPUT_TYPES, type ContractWorkflowInput } from '@/api/contract';
import {
  FormFields,
  labelsField,
  ResourceForm,
  type FieldOption,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';
import { Button } from '@/components/ui/button';
import { Dialog, DialogContent, DialogDescription, DialogHeader, DialogTitle } from '@/components/ui/dialog';
import { ScrollArea } from '@/components/ui/scroll-area';
import {
  alertDefaults,
  alertFields,
  alertSchema,
  alertTarget,
  toAlert,
} from '@/features/jobs/job-alerts-model';
import { cronScheduleFields } from '@/features/orchestration/orchestration-forms';
import { problemMessage } from './problem-text';
import {
  notificationRows,
  SCHEDULE_FIELDS,
  SLA_FIELDS,
  settingsFieldOf,
  settingsValues,
  withNotificationAdded,
  withNotificationRemoved,
  withLabels,
  withSchedule,
  withSla,
  WORKFLOW_NOTIFICATION_EVENTS,
  type SlaField,
} from './settings-model';
import { useLiveForm } from './use-live-form';
import { SLA_MAX_AGE_LIMIT, type Problem, type WorkflowSettings } from './workflow-graph';

/**
 * Réglages du workflow (panneau latéral quand aucune étape n'est choisie) : nom, description, plafonds,
 * planification, notifications, engagement de service et `inputs` déclarés (ADR 0102 §4). Chaque
 * paramètre a ses champs plats `input.<i>.<champ>` ; ajouter ou retirer un paramètre ou une
 * notification remonte le panneau (`onStructureChange`).
 */
const inputKey = (index: number, field: string) => `input.${index}.${field}`;

function applyInput(input: ContractWorkflowInput, field: string, value: unknown): ContractWorkflowInput {
  const next: ContractWorkflowInput = { ...input };
  const text = typeof value === 'string' ? value : '';
  switch (field) {
    case 'name':
      next.name = text;
      break;
    case 'type':
      next.type = text || 'string';
      break;
    case 'required':
      if (value === true) next.required = true;
      else delete next.required;
      break;
    case 'enum': {
      const items = Array.isArray(value) ? value.map(String).filter((item) => item.trim() !== '') : [];
      if (items.length > 0) next.enum = items;
      else delete next.enum;
      break;
    }
    default: {
      const key = field as 'default' | 'description';
      if (text === '') delete next[key];
      else next[key] = text;
    }
  }
  return next;
}

const isSlaField = (name: string): name is SlaField => name in SLA_FIELDS;
const isScheduleField = (name: string) => (SCHEDULE_FIELDS as readonly string[]).includes(name);

export function SettingsPanel({
  settings,
  problems,
  infrastructures,
  onChange,
  onStructureChange,
}: {
  settings: WorkflowSettings;
  problems: Problem[];
  /** Les infrastructures utilisables : celle des runs planifiés se choisit parmi elles. */
  infrastructures: FieldOption[];
  onChange: (update: (settings: WorkflowSettings) => WorkflowSettings) => void;
  /** Ajout ou retrait d'un paramètre ou d'une notification : le panneau est reconstruit. */
  onStructureChange: (update: (settings: WorkflowSettings) => WorkflowSettings) => void;
}) {
  const { t } = useTranslation();
  const inputs = settings.inputs ?? [];
  const [loaded] = useState(() => ({
    values: settingsValues(settings, infrastructures.length === 1 ? infrastructures[0]!.value : undefined),
    schedule: settings.schedule,
  }));
  const [adding, setAdding] = useState(false);
  const errors: Record<string, string> = {};
  for (const problem of problems) {
    const name = settingsFieldOf(problem.field);
    if (name && !(name in errors)) errors[name] = problemMessage(t, problem);
  }

  const form = useLiveForm(
    loaded.values,
    (name, value, values) => {
      if (name === 'wfName')
        onChange((current) => ({ ...current, name: typeof value === 'string' ? value : '' }));
      else if (name === 'wfDescription')
        onChange((current) => {
          const next = { ...current };
          if (typeof value === 'string' && value !== '') next.description = value;
          else delete next.description;
          return next;
        });
      else if (name === 'wfLabels') onChange((current) => withLabels(current, value));
      else if (name === 'maxParallelTasks' || name === 'maxActiveRuns') {
        const key = name === 'maxParallelTasks' ? 'max_parallel_tasks' : 'max_active_runs';
        onChange((current) => {
          const next = { ...current };
          if (typeof value === 'number' && Number.isFinite(value)) next[key] = value;
          else delete next[key];
          return next;
        });
      } else if (isScheduleField(name)) onChange((current) => withSchedule(current, values, loaded.schedule));
      else if (isSlaField(name)) onChange((current) => withSla(current, name, value));
      else {
        const match = /^input\.(\d+)\.(\w+)$/u.exec(name);
        if (!match) return;
        const index = Number(match[1]);
        onChange((current) => ({
          ...current,
          inputs: (current.inputs ?? []).map((input, position) =>
            position === index ? applyInput(input, match[2]!, value) : input,
          ),
        }));
      }
    },
    errors,
  );

  const general: FieldSpec[] = [
    { name: 'wfName', kind: 'text', label: t('workflowEditor.settings.name'), required: true, wide: true },
    { name: 'wfDescription', kind: 'textarea', label: t('workflowEditor.settings.description'), rows: 2 },
    labelsField(t, undefined, 'wfLabels'),
    {
      name: 'maxParallelTasks',
      kind: 'number',
      label: t('workflowEditor.settings.maxParallelTasks'),
      description: t('workflowEditor.settings.maxParallelTasksHelp'),
      min: 1,
      max: 256,
      wide: true,
    },
    {
      name: 'maxActiveRuns',
      kind: 'number',
      label: t('workflowEditor.settings.maxActiveRuns'),
      description: t('workflowEditor.settings.maxActiveRunsHelp'),
      min: 1,
      wide: true,
    },
  ];
  // Les champs du résumé du workflow (`workflow-detail-page.tsx`), en pleine largeur dans le panneau.
  const scheduleFields: FieldSpec[] = [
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
    ...cronScheduleFields(t, infrastructures, { timezone: true }),
  ];
  const schedule = scheduleFields.map((field): FieldSpec => ({ ...field, wide: true }));
  const sla: FieldSpec[] = [
    {
      name: 'slaMaxAge',
      kind: 'number',
      label: t('workflowEditor.sla.maxAge'),
      description: t('workflowEditor.sla.maxAgeHelp'),
      min: 1,
      max: SLA_MAX_AGE_LIMIT,
      wide: true,
    },
    {
      name: 'slaSlowFactor',
      kind: 'number',
      label: t('workflowEditor.sla.slowFactor'),
      description: t('workflowEditor.sla.slowFactorHelp'),
      min: 1,
      max: 100,
      wide: true,
    },
    {
      name: 'slaTimeoutFraction',
      kind: 'number',
      label: t('workflowEditor.sla.timeoutFraction'),
      description: t('workflowEditor.sla.timeoutFractionHelp'),
      min: 0,
      max: 1,
      wide: true,
    },
  ];
  const inputFields = (index: number): FieldSpec[] => [
    { name: inputKey(index, 'name'), kind: 'text', label: t('workflowEditor.inputs.name'), required: true },
    {
      name: inputKey(index, 'type'),
      kind: 'select',
      label: t('workflowEditor.inputs.type'),
      options: WORKFLOW_INPUT_TYPES.map((type) => ({
        value: type,
        label: t(`workflowEditor.inputs.types.${type}`),
      })),
    },
    { name: inputKey(index, 'default'), kind: 'text', label: t('workflowEditor.inputs.default') },
    { name: inputKey(index, 'required'), kind: 'switch', label: t('workflowEditor.inputs.required') },
    { name: inputKey(index, 'enum'), kind: 'list', label: t('workflowEditor.inputs.enum') },
    {
      name: inputKey(index, 'description'),
      kind: 'text',
      label: t('workflowEditor.inputs.description'),
      wide: true,
    },
  ];
  // Le formulaire de l'onglet Alertes d'un job, avec l'événement `on_alert` (alertes du SLA) en plus.
  const notificationFields: FieldSpec[] = alertFields(t).map((field) =>
    field.name === 'event'
      ? {
          ...field,
          options: WORKFLOW_NOTIFICATION_EVENTS.map((event) => ({
            value: event,
            label: t(`workflowEditor.notifications.events.${event}`),
          })),
        }
      : field,
  );
  const rows = notificationRows(settings['notifications']);
  const eventLabel = (event: string) =>
    (WORKFLOW_NOTIFICATION_EVENTS as readonly string[]).includes(event)
      ? t(`workflowEditor.notifications.events.${event as (typeof WORKFLOW_NOTIFICATION_EVENTS)[number]}`)
      : event;

  return (
    <ScrollArea className="min-h-0">
      <div className="space-y-5 p-3" data-testid="workflow-settings-panel">
        <div>
          <p className="text-control font-medium text-foreground">{t('workflowEditor.settings.title')}</p>
          <p className="text-2xs text-muted-foreground">{t('workflowEditor.settings.help')}</p>
        </div>
        <FormFields fields={general} form={form} />

        <Section
          title={t('workflowEditor.settings.schedule')}
          help={t('workflowEditor.settings.scheduleHelp')}
          testId="workflow-settings-schedule"
        >
          <FormFields fields={schedule} form={form} />
        </Section>

        <Section
          title={t('workflowEditor.notifications.title')}
          help={t('workflowEditor.notifications.help')}
          testId="workflow-settings-notifications"
        >
          {rows.length === 0 ? (
            <p className="text-2xs text-subtle-foreground">{t('workflowEditor.notifications.empty')}</p>
          ) : (
            <ul className="space-y-1.5">
              {rows.map((row) => (
                <li
                  key={row.key}
                  className="flex items-start gap-2 rounded-lg border bg-surface-1 px-2 py-1.5"
                  data-testid="workflow-notification"
                >
                  <div className="min-w-0 flex-1">
                    <p className="text-2xs text-foreground">
                      {eventLabel(row.event)} · {row.notification.type}
                    </p>
                    <p className="font-mono text-2xs break-all text-muted-foreground">
                      {alertTarget(row.notification) || '—'}
                    </p>
                  </div>
                  <Button
                    type="button"
                    variant="ghost"
                    size="icon-xs"
                    aria-label={t('workflowEditor.notifications.remove')}
                    data-testid="workflow-notification-remove"
                    onClick={() =>
                      onStructureChange((current) => withNotificationRemoved(current, row.event, row.index))
                    }
                  >
                    <Trash2Icon />
                  </Button>
                </li>
              ))}
            </ul>
          )}
          <Button
            type="button"
            variant="outline"
            size="sm"
            data-testid="workflow-notification-add"
            onClick={() => setAdding(true)}
          >
            <PlusIcon />
            {t('workflowEditor.notifications.add')}
          </Button>
        </Section>

        <Section
          title={t('workflowEditor.sla.title')}
          help={t('workflowEditor.sla.help')}
          testId="workflow-settings-sla"
        >
          <FormFields fields={sla} form={form} />
        </Section>

        <Section title={t('workflowEditor.settings.inputs')} help={t('workflowEditor.settings.inputsHelp')}>
          {inputs.map((_, index) => (
            <div
              key={index}
              className="space-y-3 rounded-lg border bg-surface-1 p-3"
              data-testid={`workflow-input-${index}`}
            >
              <div className="flex items-center justify-between">
                <span className="text-2xs text-muted-foreground">
                  {t('workflowEditor.settings.input', { position: index + 1 })}
                </span>
                <Button
                  type="button"
                  variant="ghost"
                  size="icon-xs"
                  aria-label={t('workflowEditor.settings.removeInput')}
                  onClick={() =>
                    onStructureChange((current) => ({
                      ...current,
                      inputs: (current.inputs ?? []).filter((__, position) => position !== index),
                    }))
                  }
                >
                  <Trash2Icon />
                </Button>
              </div>
              <FormFields fields={inputFields(index)} form={form} />
            </div>
          ))}
          <Button
            type="button"
            variant="outline"
            size="sm"
            data-testid="workflow-input-add"
            onClick={() =>
              onStructureChange((current) => ({
                ...current,
                inputs: [
                  ...(current.inputs ?? []),
                  { name: `param_${(current.inputs ?? []).length + 1}`, type: 'string' },
                ],
              }))
            }
          >
            <PlusIcon />
            {t('workflowEditor.settings.addInput')}
          </Button>
        </Section>
      </div>

      <Dialog open={adding} onOpenChange={setAdding}>
        <DialogContent data-testid="workflow-notification-dialog" className="sm:max-w-2xl">
          <DialogHeader>
            <DialogTitle>{t('workflowEditor.notifications.addTitle')}</DialogTitle>
            <DialogDescription>{t('workflowEditor.notifications.addDescription')}</DialogDescription>
          </DialogHeader>
          {adding && (
            <ResourceForm
              mode="create"
              schema={alertSchema(t)}
              fields={notificationFields}
              initialValues={alertDefaults() satisfies FormValues}
              submitLabel={t('workflowEditor.notifications.add')}
              onCancel={() => setAdding(false)}
              onCreate={(payload) => {
                const values = payload as FormValues;
                // `toAlert` ne connaît que les trois événements d'un job : l'événement est repris tel quel.
                const event = String(values['event'] ?? 'on_failure');
                const { notification } = toAlert(values);
                setAdding(false);
                onStructureChange((current) => withNotificationAdded(current, event, notification));
                return Promise.resolve();
              }}
              testId="workflow-notification-form"
            />
          )}
        </DialogContent>
      </Dialog>
    </ScrollArea>
  );
}

function Section({
  title,
  help,
  testId,
  children,
}: {
  title: string;
  help: string;
  testId?: string;
  children: ReactNode;
}) {
  return (
    <section className="space-y-3 border-t pt-4" data-testid={testId}>
      <div>
        <h3 className="text-caption text-muted-foreground uppercase">{title}</h3>
        <p className="text-2xs text-muted-foreground">{help}</p>
      </div>
      {children}
    </section>
  );
}
