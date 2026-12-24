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
 * Forms of the ML area — experiment and model (creation, Definition tab), model version,
 * stage change. Pure: zod schemas, `FieldSpec` and encoding to the contract, tested by
 * `ml-forms.test.ts`. Error messages are keys of `patterns.form.errors`.
 */
export const NAME_MAX = 128;
export const VERSION_NAME_MAX = 64;
/** A version number remains a URI segment and a file name: no space or `/`. */
export const VERSION_NAME = /^[0-9A-Za-z._-]+$/u;
/**
 * Source of a version: a URI (`s3://…`, `mlflow_artifact:/…`, `runs:/<run>/model`) or nothing. The
 * scheme allows `_` (outside RFC 3986): it is that of graal's artifacts (`ExperimentManager`).
 */
const SOURCE_URI = /^[a-z][a-z0-9+._-]*:\/\S+$/iu;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const nonEmpty = (value: unknown): value is string => text(value) !== '';

const name = z
  .custom<string>(nonEmpty, 'required')
  .refine((value) => text(value).length <= NAME_MAX, 'tooLong');

/** Experiment or model: both carry `name`, `description`, `labels` in the contract. */
export type MlResource = 'experiment' | 'model';

/**
 * Labels (`labels`) are entered as on all screens: `labelsField` / `labelsSchema`
 * / `labelsPayload` of `@/components/patterns`.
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
 * A model belongs to a PROJECT (ADR 0042 §1, `Model.project_id` mandatory at creation and
 * immutable): its id is `<project>.<name>` and its permissions are those of the project's experiments.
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

/** Values of the creation form → `Experiment` / `Model` body. Nothing empty is sent. */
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
 * COMPLETE edited object: `toJsonPatch` compares it with the original and must not see the unedited
 * keys disappear (`id`, `owner`, `created`…). A cleared field is removed, never set to `''` or `{}`.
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

// --- model version -------------------------------------------------------------

export const versionSchema = z.object({
  name: z
    .custom<string>(nonEmpty, 'required')
    .refine((value) => VERSION_NAME.test(text(value)), 'invalid')
    .refine((value) => text(value).length <= VERSION_NAME_MAX, 'tooLong'),
  description: z.unknown().optional(),
  // Mandatory: a version is born from a source OF THE PROJECT (`runs:/<run>/<path>`, `mlflow-artifacts:/…`,
  // `models:/…`), checked by the registry (400 `MODEL_INVALID` otherwise).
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
 * Values → `ModelVersion` body. A version is born at stage `None` (as under MLflow); its source
 * run, when it comes from a run, is stored in `metadata` (convention of `model-stage.ts`).
 */
export function toVersionPayload(values: FormValues, origin: VersionOrigin = {}): ContractModelVersion {
  const description = text(values['description']);
  const source = text(values['source']);
  return {
    name: text(values['name']),
    ...(description ? { description } : {}),
    // The contract fields (ADR 0042 §1); the `metadata.*` convention is still written for the existing screens.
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

// --- stage change --------------------------------------------------------------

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
      // One column: the form lives in a narrow dialog box.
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
