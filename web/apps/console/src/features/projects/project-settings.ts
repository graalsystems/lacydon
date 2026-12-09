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
} from '@/components/patterns';

/**
 * Réglages d'un projet — portage de `project/configuration` du legacy, qui n'éditait que le repère
 * (`badge`, une couleur hexadécimale) et la bannière. Ici, tout ce que `PATCH /projects/{id}` écrit
 * vraiment (`R2dbcProjectRepositoryAdapterImpl#updateProject`) : nom, description, étiquettes — et le
 * repère, qui a sa propre section depuis le 2026-11-06 (`project-color.tsx` : palette de pastilles et
 * aperçu de la barre latérale). Ce formulaire ne touche plus `badge` : il le recopie tel quel, donc un
 * repère hérité (`#1a2b3c`) n'est jamais réécrit par un enregistrement du nom ou des étiquettes.
 * La bannière (`POST /projects/{id}/banner`) n'est pas portée : aucun écran de la console ne l'affiche.
 *
 * Pur, testé par `project-settings.test.ts`.
 */
export const PROJECT_NAME = /^[a-z0-9][a-z0-9-]{1,62}$/u;
const DESCRIPTION_MAX = 2_000;
const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

export function projectSettingsSchema() {
  return z.object({
    name: z.custom<string>((value) => PROJECT_NAME.test(text(value)), 'invalidName'),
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
 * Objet COMPLET édité : `toJsonPatch` le compare à l'original. Une description vidée est retirée,
 * des étiquettes vidées aussi — jamais `''` ni `{}` écrits à la place d'un champ absent.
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
