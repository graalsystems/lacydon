// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import type { ContractQuota } from '../quotas/quotas-api';
import {
  descriptionField,
  edited,
  nonEmpty,
  oneOf,
  optionalText,
  requiredText,
  text,
  withText,
} from '../shared/form-helpers';
import { TICKET_SEVERITIES, type TicketInput } from './tickets-api';

/**
 * Support forms (lot L5): new incident ticket, definition of a ticket, request
 * to increase a quota. Pure, tested by `ticket-forms.test.ts`.
 */

/** Resources an incident can target (`IssueDetails.resource_type`, free string in the contract). */
export const TICKET_RESOURCE_TYPES = [
  'job',
  'workflow',
  'workspace',
  'endpoint',
  'datawarehouse',
  'bucket',
  'infrastructure',
] as const;

export const ticketCreateSchema = z
  .object({
    title: requiredText(),
    description: optionalText(),
    severity: oneOf(TICKET_SEVERITIES),
    resourceType: z.unknown().optional(),
    resourceId: z.unknown().optional(),
  })
  .superRefine((values, context) => {
    // A resource is designated entirely or not at all: a type without an id helps nobody.
    if (nonEmpty(values.resourceType) && !nonEmpty(values.resourceId))
      context.addIssue({ code: 'custom', path: ['resourceId'], message: 'required' });
  });

export const ticketDefaults = (): FormValues => ({
  title: '',
  description: '',
  severity: 'p2_moderate',
  resourceType: '',
  resourceId: '',
});

export function ticketCreateFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'title',
      kind: 'text',
      label: t('admin.tickets.fields.title'),
      required: true,
      wide: true,
      placeholder: t('admin.tickets.fields.titlePlaceholder'),
    },
    {
      name: 'severity',
      kind: 'select',
      label: t('admin.tickets.fields.severity'),
      description: t('admin.tickets.fields.severityHelp'),
      required: true,
      options: TICKET_SEVERITIES.map((severity) => ({
        value: severity,
        label: t(`admin.tickets.severities.${severity}`),
      })),
    },
    {
      name: 'resourceType',
      kind: 'select',
      label: t('admin.tickets.fields.resourceType'),
      options: TICKET_RESOURCE_TYPES.map((type) => ({
        value: type,
        label: t(`admin.tickets.resources.${type}`),
      })),
    },
    {
      name: 'resourceId',
      kind: 'text',
      label: t('admin.tickets.fields.resourceId'),
      description: t('admin.tickets.fields.resourceIdHelp'),
      visibleWhen: (values) => nonEmpty(values['resourceType']),
      wide: true,
    },
    { ...descriptionField(t('admin.tickets.fields.description')), rows: 5 },
  ];
}

/** Values → `Ticket` (`details.type = issue`). The status and dates are set by the backend. */
export function toTicketPayload(values: FormValues): TicketInput {
  const resourceType = text(values['resourceType']);
  return {
    title: text(values['title']),
    ...withText(values, 'description'),
    details: {
      type: 'issue',
      severity: TICKET_SEVERITIES.find((severity) => severity === values['severity']) ?? 'p2_moderate',
      ...(resourceType ? { resource_type: resourceType, resource_id: text(values['resourceId']) } : {}),
    },
  };
}

/** Definition of an open ticket: title and description (`PATCH`, JSON Patch). */
export const ticketEditSchema = z.object({ title: requiredText(), description: optionalText() });
export const ticketEditFields = (t: TFunction): FieldSpec[] =>
  ticketCreateFields(t).filter((field) => field.name === 'title' || field.name === 'description');
export const toTicketEditPayload = (entry: Record<string, unknown>, values: FormValues) =>
  edited(entry, values, ['title', 'description']);

// --- request to increase a quota ------------------------------------------------

/** The new limit must exceed the current one: asking for less makes no sense here. */
export function quotaIncreaseSchema(t: TFunction, limit: number) {
  return z.object({
    newValue: z
      .custom<number>((value) => typeof value === 'number' && Number.isFinite(value), 'required')
      .refine((value) => Number.isInteger(value), t('admin.quotas.errors.integer'))
      .refine((value) => value > limit, t('admin.quotas.errors.aboveLimit', { limit })),
    reason: requiredText(2_000),
  });
}

export function quotaIncreaseFields(t: TFunction, limit: number): FieldSpec[] {
  return [
    {
      name: 'newValue',
      kind: 'number',
      label: t('admin.quotas.increase.newValue'),
      description: t('admin.quotas.increase.newValueHelp', { limit }),
      required: true,
      min: limit + 1,
    },
    {
      name: 'reason',
      kind: 'textarea',
      label: t('admin.quotas.increase.reason'),
      description: t('admin.quotas.increase.reasonHelp'),
      required: true,
      rows: 4,
      wide: true,
    },
  ];
}

/** `quota` ticket: `QuotaDetails.scope` = the KEY of the quota, `new_value` = the requested limit. */
export function toQuotaTicketPayload(quota: ContractQuota, values: FormValues, title: string): TicketInput {
  return {
    title,
    description: text(values['reason']),
    details: { type: 'quota', scope: quota.key ?? '', new_value: Number(values['newValue']) },
  };
}
