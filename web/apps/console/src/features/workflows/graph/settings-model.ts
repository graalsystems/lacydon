// SPDX-License-Identifier: Apache-2.0
import {
  cronOf,
  scheduleFromValues,
  type ContractAlertNotification,
  type ContractWebhookNotification,
  type NotificationEvent,
} from '@/api/contract';
import { labelsValue, type FormValues } from '@/components/patterns';
import { scheduleValues } from '@/features/orchestration/orchestration-forms';
import { withoutSecret, type RevealedSecret } from '@/features/jobs/job-alerts-model';
import type { WorkflowSettings } from './workflow-graph';

/**
 * Workflow settings in the graph editor, without React: flat panel values ↔ definition.
 * Schedule (same fields as the workflow summary), notifications (same form as the Alerts
 * tab of a job, plus `on_alert` where the SLA alerts go) and service level agreement (`sla`).
 */

/** The four lists of `Notifications` in the contract; `on_alert` receives the SLA alerts (lot L5). */
export const WORKFLOW_NOTIFICATION_EVENTS = ['on_start', 'on_success', 'on_failure', 'on_alert'] as const;
export type WorkflowNotificationEvent = (typeof WORKFLOW_NOTIFICATION_EVENTS)[number];
type Notifications = Partial<Record<string, ContractAlertNotification[]>>;

export const SCHEDULE_FIELDS = [
  'scheduleType',
  'cronExpression',
  'infrastructureId',
  'timezone',
  'catchUp',
] as const;

/** Panel field ↔ `Sla` key. */
export const SLA_FIELDS = {
  slaMaxAge: 'max_age_seconds',
  slaSlowFactor: 'slow_factor',
  slaTimeoutFraction: 'timeout_fraction',
} as const;
export type SlaField = keyof typeof SLA_FIELDS;

const slaOf = (settings: WorkflowSettings): Record<string, unknown> =>
  typeof settings['sla'] === 'object' && settings['sla'] !== null
    ? (settings['sla'] as Record<string, unknown>)
    : {};

/**
 * A cron schedule without infrastructure takes the tenant's only usable one (decision of 2026-11-05):
 * it is what the panel already shows, and what goes to the server. With zero or several, nothing is chosen.
 */
export function withSoleInfrastructure(
  settings: WorkflowSettings,
  usable: readonly { value: string }[],
): WorkflowSettings {
  const cron = cronOf(settings.schedule);
  if (!cron || cron.infrastructure_id?.trim() || usable.length !== 1) return settings;
  return { ...settings, schedule: { ...cron, infrastructure_id: usable[0]!.value } };
}

/** Initial values of the panel: general, schedule, SLA and declared parameters. */
export function settingsValues(settings: WorkflowSettings, fallbackInfrastructure?: string): FormValues {
  const sla = slaOf(settings);
  const values: FormValues = {
    wfName: settings.name ?? '',
    wfDescription: settings.description ?? '',
    wfLabels: labelsValue(settings.labels),
    maxParallelTasks: settings.max_parallel_tasks,
    maxActiveRuns: settings.max_active_runs,
    ...scheduleValues(settings.schedule, fallbackInfrastructure),
    ...Object.fromEntries(
      Object.entries(SLA_FIELDS).map(([name, key]) => [
        name,
        typeof sla[key] === 'number' ? sla[key] : undefined,
      ]),
    ),
  };
  (settings.inputs ?? []).forEach((input, index) => {
    values[`input.${index}.name`] = input.name ?? '';
    values[`input.${index}.type`] = input.type ?? 'string';
    values[`input.${index}.default`] = input.default ?? '';
    values[`input.${index}.required`] = input.required === true;
    values[`input.${index}.enum`] = input.enum ?? [];
    values[`input.${index}.description`] = input.description ?? '';
  });
  return values;
}

/**
 * The schedule from the panel fields. `previous` is that of the loaded definition: what
 * the panel does not edit (`device_id`) is kept, and switching to manual then back to cron loses nothing.
 */
export const withSchedule = (
  settings: WorkflowSettings,
  values: FormValues,
  previous: WorkflowSettings['schedule'],
): WorkflowSettings => ({ ...settings, schedule: scheduleFromValues(values, previous) });

/** An SLA threshold; empty removes it, and an SLA without a threshold disappears from the definition. */
export function withSla(settings: WorkflowSettings, field: SlaField, value: unknown): WorkflowSettings {
  const sla = { ...slaOf(settings) };
  const key = SLA_FIELDS[field];
  if (typeof value === 'number' && Number.isFinite(value)) sla[key] = value;
  else delete sla[key];
  const next = { ...settings };
  if (Object.keys(sla).length > 0) next['sla'] = sla;
  else delete next['sla'];
  return next;
}

export type NotificationRow = {
  key: string;
  event: string;
  index: number;
  notification: ContractAlertNotification;
};

/** All the lists, `on_alert` included (the Alerts tab of a job shows only three). */
export function notificationRows(notifications: unknown): NotificationRow[] {
  if (typeof notifications !== 'object' || notifications === null) return [];
  return Object.entries(notifications as Notifications).flatMap(([event, list]) =>
    (Array.isArray(list) ? list : []).map((notification, index) => ({
      key: `${event}:${index}:${(notification as ContractWebhookNotification).id ?? ''}`,
      event,
      index,
      notification,
    })),
  );
}

/** The secrets that the response of a save has just returned (new webhooks, `on_alert` included). */
export function revealedWorkflowSecrets(notifications: unknown): RevealedSecret[] {
  return notificationRows(notifications).flatMap(({ event, notification }) => {
    const hook = notification as ContractWebhookNotification;
    return notification.type === 'webhook' && hook.id && hook.secret
      ? [{ id: hook.id, event: event as NotificationEvent, url: hook.url ?? '', secret: hook.secret }]
      : [];
  });
}

/** The notifications without any secret (a secret is never sent back); an empty list disappears. */
function cleaned(notifications: unknown): Notifications {
  const out: Notifications = {};
  for (const { event, notification } of notificationRows(notifications))
    out[event] = [...(out[event] ?? []), withoutSecret(notification)];
  return out;
}

function withNotifications(settings: WorkflowSettings, notifications: Notifications): WorkflowSettings {
  const next = { ...settings };
  if (Object.keys(notifications).length > 0) next['notifications'] = notifications;
  else delete next['notifications'];
  return next;
}

export function withNotificationAdded(
  settings: WorkflowSettings,
  event: string,
  notification: ContractAlertNotification,
): WorkflowSettings {
  const next = cleaned(settings['notifications']);
  next[event] = [...(next[event] ?? []), withoutSecret(notification)];
  return withNotifications(settings, next);
}

export function withNotificationRemoved(
  settings: WorkflowSettings,
  event: string,
  index: number,
): WorkflowSettings {
  const next = cleaned(settings['notifications']);
  const list = (next[event] ?? []).filter((_, position) => position !== index);
  if (list.length > 0) next[event] = list;
  else delete next[event];
  return withNotifications(settings, next);
}

/**
 * Labels typed in the panel: an empty `Record` removes the field (never `{}` written). A badly formatted
 * key goes out as is: the server check flags it, like the rest of the settings.
 */
export function withLabels(settings: WorkflowSettings, value: unknown): WorkflowSettings {
  const next = { ...settings };
  const labels =
    typeof value === 'object' && value !== null && !Array.isArray(value)
      ? (value as Record<string, string>)
      : {};
  if (Object.keys(labels).length > 0) next.labels = labels;
  else delete next.labels;
  return next;
}

/** The panel field where to show a validation problem of the settings. */
export function settingsFieldOf(field: string | undefined): string | undefined {
  switch (field) {
    case 'name':
      return 'wfName';
    case 'labels':
      return 'wfLabels';
    case 'max_parallel_tasks':
      return 'maxParallelTasks';
    case 'max_active_runs':
      return 'maxActiveRuns';
    case 'schedule.cron_expression':
      return 'cronExpression';
    case 'schedule.infrastructure_id':
      return 'infrastructureId';
    case 'schedule.catch_up':
      return 'catchUp';
    default: {
      const sla = Object.entries(SLA_FIELDS).find(([, key]) => field === `sla.${key}`);
      if (sla) return sla[0];
      return field?.startsWith('inputs.') ? field.replace(/^inputs\./u, 'input.') : undefined;
    }
  }
}
