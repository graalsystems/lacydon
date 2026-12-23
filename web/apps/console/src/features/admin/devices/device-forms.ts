// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import {
  labelsField,
  labelsPayload,
  labelsSchema,
  labelsValue,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';
import { COUNTRY, descriptionField, edited, optionalText, requiredText, text } from '../shared/form-helpers';

/**
 * Device forms (lot L5): enrollment (a description that will say what the
 * certificate is for) and definition of an enrolled device. Pure, tested by `device-forms.test.ts`.
 */
export const enrollmentSchema = z.object({ description: requiredText(256) });
export const enrollmentDefaults = (): FormValues => ({ description: '' });

export const enrollmentFields = (t: TFunction): FieldSpec[] => [
  {
    ...descriptionField(t('admin.devices.enroll.description')),
    description: t('admin.devices.enroll.descriptionHelp'),
    required: true,
    placeholder: t('admin.devices.enroll.descriptionPlaceholder'),
  },
];

export const toEnrollmentPayload = (values: FormValues) => ({ description: text(values['description']) });

/**
 * "Add an edge site" (ADR 0085, gesture 1): a name and a location. The name goes as `description` of
 * the enrollment — this is what `DeviceManager#enrollAgent` takes up when the agent sends no name —,
 * the location in `metadata.location`.
 * TODO backend (lot E1): `enrollAgent` prefers the host name the agent always sends, and does not read
 * `metadata.location`: the created site does not yet carry the name or location typed here.
 */
export const edgeSiteSchema = z.object({ name: requiredText(255), location: optionalText(64) });
export const edgeSiteDefaults = (): FormValues => ({ name: '', location: '' });

export const edgeSiteFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'name',
    kind: 'text',
    label: t('admin.devices.edge.name'),
    description: t('admin.devices.edge.nameHelp'),
    placeholder: t('admin.devices.edge.namePlaceholder'),
    required: true,
  },
  {
    name: 'location',
    kind: 'text',
    label: t('admin.devices.edge.location'),
    placeholder: t('admin.devices.edge.locationPlaceholder'),
  },
];

export const toEdgeSitePayload = (values: FormValues) => {
  const location = text(values['location']);
  return {
    description: text(values['name']),
    ...(location ? { metadata: { location } } : {}),
  };
};

export function deviceEditSchema(t: TFunction) {
  return z.object({
    name: requiredText(),
    description: optionalText(),
    location: optionalText(64),
    country: z
      .unknown()
      .optional()
      .refine((value) => text(value) === '' || COUNTRY.test(text(value)), t('admin.common.errors.country')),
    labels: labelsSchema,
  });
}

export const deviceFields = (t: TFunction): FieldSpec[] => [
  { name: 'name', kind: 'text', label: t('admin.devices.fields.name'), required: true },
  { name: 'location', kind: 'text', label: t('admin.devices.fields.location') },
  {
    name: 'country',
    kind: 'text',
    label: t('admin.devices.fields.country'),
    description: t('admin.common.countryHelp'),
  },
  descriptionField(t('admin.devices.fields.description')),
  labelsField(t),
];

export const deviceValuesOf = (device: {
  name?: string;
  description?: string;
  location?: string;
  country?: string;
  labels?: Record<string, string>;
}): FormValues => ({
  name: device.name ?? '',
  description: device.description ?? '',
  location: device.location ?? '',
  country: device.country ?? '',
  labels: labelsValue(device.labels),
});

/** Complete object for `toJsonPatch`: `labels` set if any remain, removed otherwise. */
export const toDeviceEditPayload = (entry: Record<string, unknown>, values: FormValues) => {
  const next = edited(entry, values, ['name', 'description', 'location', 'country']);
  const labels = labelsPayload(values['labels']);
  if (labels) next['labels'] = labels;
  else delete next['labels'];
  return next;
};
