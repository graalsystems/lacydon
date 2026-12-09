// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import {
  labelsField,
  labelsPayload,
  labelsSchema,
  labelsValue,
  type FieldOption,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';
import type { ContractModelVersion } from './models/model-api';
import { MODEL_STAGES, type ModelStage, type VersionOrigin } from './models/model-stage';

/**
 * Formulaires de l'aire ML — expérience et modèle (création, onglet Définition), version de modèle,
 * changement d'étape. Pur : schémas zod, `FieldSpec` et codage vers le contrat, testés par
 * `ml-forms.test.ts`. Les messages d'erreur sont des clés de `patterns.form.errors`.
 */
export const NAME_MAX = 128;
export const VERSION_NAME_MAX = 64;
/** Un numéro de version reste un segment d'URI et un nom de fichier : pas d'espace ni de `/`. */
export const VERSION_NAME = /^[0-9A-Za-z._-]+$/u;
/**
 * Source d'une version : une URI (`s3://…`, `mlflow_artifact:/…`, `runs:/<run>/model`) ou rien. Le
 * schéma admet `_` (hors RFC 3986) : c'est celui des artefacts de graal (`ExperimentManager`).
 */
const SOURCE_URI = /^[a-z][a-z0-9+._-]*:\/\S+$/iu;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const nonEmpty = (value: unknown): value is string => text(value) !== '';

const name = z
  .custom<string>(nonEmpty, 'required')
  .refine((value) => text(value).length <= NAME_MAX, 'tooLong');

/** Expérience ou modèle : les deux portent `name`, `description`, `labels` au contrat. */
export type MlResource = 'experiment' | 'model';

/**
 * Les étiquettes (`labels`) se saisissent comme sur tous les écrans : `labelsField` / `labelsSchema`
 * / `labelsPayload` de `@/components/patterns`.
 */
export const resourceSchema = z.object({
  name,
  description: z.unknown().optional(),
  labels: labelsSchema,
});

export function resourceFields(kind: MlResource, t: TFunction): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('ml.fields.name'),
      description: t(`ml.fields.nameHelp.${kind}`),
      required: true,
      placeholder: kind === 'experiment' ? 'previsions-conso' : 'conso-temperature',
    },
    {
      name: 'description',
      kind: 'textarea',
      label: t('ml.fields.description'),
      rows: 2,
      wide: true,
    },
    labelsField(t),
  ];
}

/**
 * Un modèle appartient à un PROJET (ADR 0042 §1, `Model.project_id` obligatoire à la création et
 * immuable) : son identifiant est `<projet>.<nom>` et ses droits sont ceux des expériences du projet.
 */
export const modelCreateSchema = resourceSchema.extend({
  project_id: z.custom<string>(nonEmpty, 'required'),
});

export function modelCreateFields(t: TFunction, projects: FieldOption[]): FieldSpec[] {
  return [
    {
      name: 'project_id',
      kind: 'select',
      label: t('ml.models.fields.project'),
      description: t('ml.models.fields.projectHelp'),
      required: true,
      options: projects,
    },
    ...resourceFields('model', t),
  ];
}

export function resourceDefaults(entry?: {
  name?: string;
  description?: string;
  labels?: Record<string, string> | null;
}): FormValues {
  return {
    name: entry?.name ?? '',
    description: entry?.description ?? '',
    labels: labelsValue(entry?.labels),
  };
}

/** Valeurs du formulaire de création → corps `Experiment` / `Model`. Rien de vide n'est envoyé. */
export function toCreatePayload(values: FormValues): Record<string, unknown> {
  const description = text(values['description']);
  const projectId = text(values['project_id']);
  const labels = labelsPayload(values['labels']);
  return {
    name: text(values['name']),
    ...(projectId ? { project_id: projectId } : {}),
    ...(description ? { description } : {}),
    ...(labels ? { labels } : {}),
  };
}

/**
 * Objet COMPLET édité : `toJsonPatch` compare à l'original et ne doit pas voir disparaître les clés
 * non éditées (`id`, `owner`, `created`…). Un champ vidé est retiré, jamais mis à `''` ni `{}`.
 */
export function toEditPayload(entry: Record<string, unknown>, values: FormValues): Record<string, unknown> {
  const next: Record<string, unknown> = { ...entry };
  next['name'] = text(values['name']);
  const description = text(values['description']);
  if (description) next['description'] = description;
  else delete next['description'];
  const labels = labelsPayload(values['labels']);
  if (labels) next['labels'] = labels;
  else delete next['labels'];
  return next;
}

// --- version de modèle ---------------------------------------------------------

export const versionSchema = z.object({
  name: z
    .custom<string>(nonEmpty, 'required')
    .refine((value) => VERSION_NAME.test(text(value)), 'invalid')
    .refine((value) => text(value).length <= VERSION_NAME_MAX, 'tooLong'),
  description: z.unknown().optional(),
  // Obligatoire : une version naît d'une source DU PROJET (`runs:/<run>/<chemin>`, `mlflow-artifacts:/…`,
  // `models:/…`), vérifiée par le registre (400 `MODEL_INVALID` sinon).
  source: z.custom<string>(nonEmpty, 'required').refine((value) => SOURCE_URI.test(text(value)), 'invalid'),
});

export function versionFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('ml.versions.fields.name'),
      description: t('ml.versions.fields.nameHelp'),
      required: true,
    },
    {
      name: 'source',
      kind: 'text',
      label: t('ml.versions.fields.source'),
      description: t('ml.versions.fields.sourceHelp'),
      required: true,
      placeholder: 'runs:/<run_id>/model',
      wide: true,
    },
    {
      name: 'description',
      kind: 'textarea',
      label: t('ml.fields.description'),
      rows: 2,
      wide: true,
    },
  ];
}

export const versionDefaults = (versionName: string, source = ''): FormValues => ({
  name: versionName,
  source,
  description: '',
});

/**
 * Valeurs → corps `ModelVersion`. Une version naît à l'étape `None` (comme sous MLflow) ; son run
 * d'origine, quand elle vient d'un run, est rangé dans `metadata` (convention de `model-stage.ts`).
 */
export function toVersionPayload(values: FormValues, origin: VersionOrigin = {}): ContractModelVersion {
  const description = text(values['description']);
  const source = text(values['source']);
  return {
    name: text(values['name']),
    ...(description ? { description } : {}),
    // Les champs du contrat (ADR 0042 §1) ; la convention `metadata.*` reste écrite pour les écrans existants.
    ...(source ? { source } : {}),
    ...(origin.runId ? { run_id: origin.runId } : {}),
    metadata: {
      stage: 'None' satisfies ModelStage,
      ...(source ? { source } : {}),
      ...(origin.runId ? { run_id: origin.runId } : {}),
      ...(origin.experimentId ? { experiment_id: origin.experimentId } : {}),
      ...(origin.projectId ? { project_id: origin.projectId } : {}),
    },
  };
}

// --- changement d'étape --------------------------------------------------------

export const stageSchema = z.object({
  stage: z.custom<ModelStage>(
    (value) => typeof value === 'string' && (MODEL_STAGES as readonly string[]).includes(value),
    'required',
  ),
  archiveExisting: z.unknown().optional(),
});

export function stageFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'stage',
      kind: 'select',
      label: t('ml.stages.field'),
      required: true,
      options: MODEL_STAGES.map((stage) => ({ value: stage, label: t(`ml.stages.values.${stage}`) })),
      // Une colonne : le formulaire vit dans une boîte de dialogue étroite.
      wide: true,
    },
    {
      name: 'archiveExisting',
      kind: 'switch',
      label: t('ml.stages.archiveExisting'),
      description: t('ml.stages.archiveExistingHelp'),
      visibleWhen: (values) => values['stage'] === 'Production',
      wide: true,
    },
  ];
}
