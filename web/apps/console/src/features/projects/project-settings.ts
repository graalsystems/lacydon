// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { ContractProject } from '@/api/contract';
import {
  labelsField,
  labelsPayload,
  labelsSchema,
  labelsValue,
  type FieldSpec,
  type FormValues,
  keepingCurrent,
} from '@/components/patterns';

/**
 * Settings of a project — port of the legacy `project/configuration`, which edited only the marker
 * (`badge`, a hexadecimal color) and the banner. Here, everything that `PATCH /projects/{id}` really
 * writes (`R2dbcProjectRepositoryAdapterImpl#updateProject`): name, description, labels — and the
 * marker, which has had its own section since 2026-11-06 (`project-color.tsx`: palette of swatches and
 * sidebar preview). This form no longer touches `badge`: it copies it as is, so an inherited marker
 * (`#1a2b3c`) is never rewritten when the name or labels are saved.
 * The banner (`POST /projects/{id}/banner`) is not ported: no console screen shows it.
 *
 * Pure, tested by `project-settings.test.ts`.
 */
export const PROJECT_NAME = /^[a-z0-9][a-z0-9-]{1,62}$/u;
const DESCRIPTION_MAX = 2_000;
const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/** `current`: the saved name, which may not follow the rule the form asks of a new one. */
export function projectSettingsSchema(current?: string) {
  return z.object({
    name: keepingCurrent(
      current,
      z.custom<string>((value) => PROJECT_NAME.test(text(value)), 'invalidName'),
    ),
    description: z
      .unknown()
      .optional()
      .refine((value) => text(value).length <= DESCRIPTION_MAX, 'tooLong'),
    labels: labelsSchema,
  });
}

export function projectSettingsFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('projects.fields.name'),
      description: t('projects.fields.nameHelp'),
      required: true,
    },
    { name: 'description', kind: 'textarea', label: t('projects.fields.description'), rows: 2, wide: true },
    labelsField(t, t('projects.fields.labels')),
  ];
}

export const projectSettingsValues = (project: ContractProject): FormValues => ({
  name: project.name ?? '',
  description: project.description ?? '',
  labels: labelsValue(project.labels),
});

/**
 * COMPLETE edited object: `toJsonPatch` compares it with the original. A cleared description is removed,
 * cleared labels too — never `''` or `{}` written in place of an absent field.
 */
export function toProjectSettingsPayload(project: ContractProject, values: FormValues): ContractProject {
  const next: ContractProject = { ...project, name: text(values['name']) };
  const description = text(values['description']);
  if (description) next.description = description;
  else delete next.description;
  const labels = labelsPayload(values['labels']);
  if (labels) next.labels = labels;
  else delete next.labels;
  return next;
}
