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
 * Formulaires des appareils (lot L5) : enrôlement (une description qui dira à quoi sert le
 * certificat) et définition d'un appareil enrôlé. Purs, testés par `device-forms.test.ts`.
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
 * « Ajouter un site edge » (ADR 0085, geste 1) : un nom et un lieu. Le nom part en `description` de
 * l'enrôlement — c'est lui que `DeviceManager#enrollAgent` reprend quand l'agent n'envoie pas de nom —,
 * le lieu en `metadata.location`.
 * TODO backend (lot E1) : `enrollAgent` préfère le nom d'hôte que l'agent envoie toujours, et ne lit
 * pas `metadata.location` : le site créé ne porte encore ni le nom ni le lieu saisis ici.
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

/** Objet complet pour `toJsonPatch` : `labels` posé s'il en reste, retiré sinon. */
export const toDeviceEditPayload = (entry: Record<string, unknown>, values: FormValues) => {
  const next = edited(entry, values, ['name', 'description', 'location', 'country']);
  const labels = labelsPayload(values['labels']);
  if (labels) next['labels'] = labels;
  else delete next['labels'];
  return next;
};
