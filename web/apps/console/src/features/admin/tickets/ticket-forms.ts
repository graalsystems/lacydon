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
 * Formulaires du support (lot L5) : nouveau ticket d'incident, définition d'un ticket, demande
 * d'augmentation d'un quota. Purs, testés par `ticket-forms.test.ts`.
 */

/** Ressources qu'un incident peut viser (`IssueDetails.resource_type`, chaîne libre au contrat). */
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
    // Une ressource se désigne entièrement ou pas du tout : un type sans identifiant n'aide personne.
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

/** Valeurs → `Ticket` (`details.type = issue`). Le statut et les dates sont posés par le backend. */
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

/** Définition d'un ticket ouvert : titre et description (`PATCH`, JSON Patch). */
export const ticketEditSchema = z.object({ title: requiredText(), description: optionalText() });
export const ticketEditFields = (t: TFunction): FieldSpec[] =>
  ticketCreateFields(t).filter((field) => field.name === 'title' || field.name === 'description');
export const toTicketEditPayload = (entry: Record<string, unknown>, values: FormValues) =>
  edited(entry, values, ['title', 'description']);

// --- demande d'augmentation d'un quota ------------------------------------------------

/** La nouvelle limite doit dépasser l'actuelle : demander moins n'a pas de sens ici. */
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

/** Ticket `quota` : `QuotaDetails.scope` = la CLÉ du quota, `new_value` = la limite demandée. */
export function toQuotaTicketPayload(quota: ContractQuota, values: FormValues, title: string): TicketInput {
  return {
    title,
    description: text(values['reason']),
    details: { type: 'quota', scope: quota.key ?? '', new_value: Number(values['newValue']) },
  };
}
