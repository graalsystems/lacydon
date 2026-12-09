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
import {
  descriptionField,
  edited,
  oneOf,
  optionalText,
  RESOURCE_NAME,
  text,
  withText,
} from '../shared/form-helpers';
import { ENDPOINT_TYPES, MAX_REPLICAS, type EndpointInput } from './endpoint-api';

/**
 * Formulaires des endpoints de serving (F7.4, ADR 0063) : création, répliques, et requête de test
 * (`proxy/infer`). Purs, testés par `endpoint-forms.test.ts`.
 *
 * Le modèle servi est une VERSION du registre, choisie parmi celles des modèles du projet : l'option
 * vaut `<model_id>@<version>`, jamais un identifiant saisi à la main.
 */
export type EndpointCatalogs = {
  /** `<model_id>@<version>` → « nom · v<version> ». */
  models: FieldOption[];
  instanceTypes: FieldOption[];
  infrastructures: FieldOption[];
};

export const modelOption = (modelId: string, version: string) => `${modelId}@${version}`;

/** `p1.prevision@3` → `{ modelId: 'p1.prevision', version: '3' }` (le nom d'un modèle n'a pas d'@). */
export function splitModelOption(value: string): { modelId: string; version: string } {
  const at = value.lastIndexOf('@');
  return at < 0
    ? { modelId: value, version: '' }
    : { modelId: value.slice(0, at), version: value.slice(at + 1) };
}

const replicasSchema = z.custom<number>(
  (value) => typeof value === 'number' && Number.isInteger(value) && value >= 0 && value <= MAX_REPLICAS,
  'replicas',
);

export function endpointSchema(t: TFunction, catalogs: EndpointCatalogs) {
  return z.object({
    name: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => RESOURCE_NAME.test(text(value)), t('admin.common.errors.resourceName')),
    type: oneOf(ENDPOINT_TYPES),
    description: optionalText(),
    model: oneOf(catalogs.models.map((option) => option.value)),
    replicas: replicasSchema,
    instanceType: oneOf(catalogs.instanceTypes.map((option) => option.value)),
    infrastructure: oneOf(catalogs.infrastructures.map((option) => option.value)),
    labels: labelsSchema,
  });
}

export function endpointDefaults(catalogs: EndpointCatalogs): FormValues {
  return {
    name: '',
    type: 'mlflow',
    description: '',
    model: catalogs.models.length === 1 ? (catalogs.models[0]?.value ?? '') : '',
    replicas: 1,
    instanceType: catalogs.instanceTypes[0]?.value ?? '',
    infrastructure: catalogs.infrastructures.length === 1 ? (catalogs.infrastructures[0]?.value ?? '') : '',
    labels: {},
  };
}

const replicasField = (t: TFunction): FieldSpec => ({
  name: 'replicas',
  kind: 'number',
  label: t('admin.endpoints.fields.replicas'),
  description: t('admin.endpoints.fields.replicasHelp', { max: MAX_REPLICAS }),
  required: true,
  min: 0,
  max: MAX_REPLICAS,
});

export function endpointFields(t: TFunction, catalogs: EndpointCatalogs): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('admin.endpoints.fields.name'),
      description: t('admin.common.resourceNameHelp'),
      required: true,
      placeholder: 'prevision-conso',
    },
    {
      name: 'model',
      kind: 'select',
      label: t('admin.endpoints.fields.model'),
      description: t('admin.endpoints.fields.modelHelp'),
      required: true,
      options: catalogs.models,
      wide: true,
    },
    {
      name: 'type',
      kind: 'select',
      label: t('admin.endpoints.fields.type'),
      description: t('admin.endpoints.fields.typeHelp'),
      required: true,
      options: ENDPOINT_TYPES.map((type) => ({ value: type, label: t(`admin.endpoints.types.${type}`) })),
    },
    replicasField(t),
    {
      name: 'instanceType',
      kind: 'select',
      label: t('admin.endpoints.fields.instanceType'),
      required: true,
      options: catalogs.instanceTypes,
    },
    {
      name: 'infrastructure',
      kind: 'select',
      label: t('admin.endpoints.fields.infrastructure'),
      required: true,
      options: catalogs.infrastructures,
    },
    descriptionField(t('admin.endpoints.fields.description')),
    labelsField(t),
  ];
}

export function toEndpointPayload(values: FormValues): EndpointInput {
  const { modelId, version } = splitModelOption(text(values['model']));
  const labels = labelsPayload(values['labels']);
  return {
    name: text(values['name']),
    type: ENDPOINT_TYPES.find((type) => type === values['type']) ?? 'mlflow',
    ...withText(values, 'description'),
    model_id: modelId,
    model_version: version,
    replicas: typeof values['replicas'] === 'number' ? values['replicas'] : 1,
    instance_type: text(values['instanceType']),
    infrastructure_id: text(values['infrastructure']),
    ...(labels ? { labels } : {}),
  };
}

/**
 * Définition : répliques (0 arrête l'endpoint), description et étiquettes ; le modèle se change en
 * recréant l'endpoint. Les étiquettes s'écrivent depuis le 2026-11-05 (`updateEndpoint` les ignorait).
 */
export const endpointEditSchema = z.object({
  replicas: replicasSchema,
  description: optionalText(),
  labels: labelsSchema,
});
export const endpointEditFields = (t: TFunction): FieldSpec[] => [
  replicasField(t),
  descriptionField(t('admin.endpoints.fields.description')),
  labelsField(t),
];
export const endpointEditValues = (endpoint: {
  replicas?: number;
  description?: string;
  labels?: Record<string, string>;
}): FormValues => ({
  replicas: endpoint.replicas ?? 1,
  description: endpoint.description ?? '',
  labels: labelsValue(endpoint.labels),
});
export const toEndpointEditPayload = (entry: Record<string, unknown>, values: FormValues) => {
  const next: Record<string, unknown> = {
    ...edited(entry, values, ['description']),
    replicas: typeof values['replicas'] === 'number' ? values['replicas'] : entry['replicas'],
  };
  const labels = labelsPayload(values['labels']);
  if (labels) next['labels'] = labels;
  else delete next['labels'];
  return next;
};

// --- requête de test ----------------------------------------------------------------------

/**
 * Corps d'inférence : un objet JSON qui porte une forme MLflow (`dataframe_split` avec `data`,
 * `dataframe_records`, `instances` ou `inputs` non vides) — c'est aussi la forme des tenseurs V2.
 */
export function parseInferPayload(
  value: unknown,
): { ok: true; payload: Record<string, unknown> } | { ok: false } {
  if (typeof value !== 'string') return { ok: false };
  try {
    const parsed = JSON.parse(value) as unknown;
    if (typeof parsed !== 'object' || parsed === null || Array.isArray(parsed)) return { ok: false };
    const record = parsed as Record<string, unknown>;
    const split = record['dataframe_split'];
    const splitRows =
      typeof split === 'object' && split !== null ? (split as Record<string, unknown>)['data'] : undefined;
    const rows = splitRows ?? record['dataframe_records'] ?? record['inputs'] ?? record['instances'];
    return Array.isArray(rows) && rows.length > 0 ? { ok: true, payload: record } : { ok: false };
  } catch {
    return { ok: false };
  }
}

export function inferSchema(t: TFunction) {
  return z.object({
    payload: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => parseInferPayload(value).ok, t('admin.endpoints.test.invalid')),
  });
}

export const INFER_EXAMPLE = JSON.stringify(
  { dataframe_split: { columns: ['temperature', 'jour_semaine'], data: [[12.5, 3]] } },
  null,
  2,
);

export const inferFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'payload',
    kind: 'textarea',
    label: t('admin.endpoints.test.payload'),
    description: t('admin.endpoints.test.payloadHelp'),
    required: true,
    rows: 8,
    wide: true,
  },
];
