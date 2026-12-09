// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import type { CatalogLevel, ContractCatalogField, ContractCatalogTable } from './catalog-api';

/**
 * Formulaires du catalogue — création (les 4 niveaux) et édition (onglet Définition). Pur : les
 * schémas zod, les `FieldSpec` et le codage vers le contrat, testés par `catalog-forms.test.ts`.
 *
 * `technical_name` suit le `technicalNameValidator` du legacy (`^[0-9a-z_]+$`) : c'est la clé des
 * URL (`/layers/{layer_name}/…`) et un nom de schéma SQL côté moteur. Il ne s'édite pas ensuite —
 * le renommer casserait les URL et les références des niveaux inférieurs.
 */
export const TECHNICAL_NAME = /^[0-9a-z_]+$/u;
export const TECHNICAL_NAME_MAX = 63;

/** Formats proposés pour une table : ce que lisent Spark, Trino et PyIceberg (ADR 0020). */
export const TABLE_FORMATS = ['parquet', 'iceberg', 'csv', 'json', 'orc', 'avro'] as const;

const nonEmpty = (value: unknown): value is string => typeof value === 'string' && value.trim() !== '';

const technicalName = z
  .custom<string>(nonEmpty, 'required')
  .refine((value) => TECHNICAL_NAME.test(value), 'invalid')
  .refine((value) => value.length <= TECHNICAL_NAME_MAX, 'tooLong');

/** Un emplacement de table est une URI (`s3://…`, `abfs://…`) ou rien. */
const optionalUri = z.custom<string>(
  (value) =>
    value === undefined ||
    value === '' ||
    (typeof value === 'string' && /^[a-z][a-z0-9+.-]*:\/\/\S+$/iu.test(value)),
  'invalid',
);

export function createSchema(level: CatalogLevel) {
  const base = z.object({
    technicalName,
    name: z.unknown().optional(),
    description: z.unknown().optional(),
  });
  if (level === 'table')
    return base.extend({
      uri: optionalUri,
      tableType: z.unknown().optional(),
      format: z.unknown().optional(),
    });
  if (level === 'field')
    return base.extend({
      fieldType: z.custom<string>(nonEmpty, 'required'),
      nullable: z.unknown().optional(),
    });
  return base;
}

export function editSchema(level: CatalogLevel) {
  const base = z.object({ name: z.unknown().optional(), description: z.unknown().optional() });
  if (level === 'table')
    return base.extend({
      uri: optionalUri,
      tableType: z.unknown().optional(),
      format: z.unknown().optional(),
    });
  if (level === 'field')
    return base.extend({
      fieldType: z.custom<string>(nonEmpty, 'required'),
      nullable: z.unknown().optional(),
    });
  return base;
}

/** Champs propres à un niveau (après nom et description), communs à la création et à l'édition. */
function levelFields(level: CatalogLevel, t: TFunction): FieldSpec[] {
  if (level === 'table')
    return [
      {
        name: 'uri',
        kind: 'text',
        label: t('data.catalog.fields.uri'),
        description: t('data.catalog.fields.uriHelp'),
        placeholder: 's3://energie-demo/curated/conso/',
        wide: true,
      },
      {
        name: 'tableType',
        kind: 'text',
        label: t('data.catalog.fields.tableType'),
        description: t('data.catalog.fields.tableTypeHelp'),
      },
      {
        name: 'format',
        kind: 'select',
        label: t('data.catalog.fields.format'),
        options: TABLE_FORMATS.map((format) => ({ value: format, label: format })),
      },
    ];
  if (level === 'field')
    return [
      {
        name: 'fieldType',
        kind: 'text',
        label: t('data.catalog.fields.fieldType'),
        description: t('data.catalog.fields.fieldTypeHelp'),
        required: true,
        placeholder: 'string',
      },
      { name: 'nullable', kind: 'switch', label: t('data.catalog.fields.nullable') },
    ];
  return [];
}

export function createFields(level: CatalogLevel, t: TFunction): FieldSpec[] {
  return [
    {
      name: 'technicalName',
      kind: 'text',
      label: t('data.catalog.fields.technicalName'),
      description: t('data.catalog.fields.technicalNameHelp'),
      required: true,
      placeholder:
        level === 'layer' ? 'curated' : level === 'database' ? 'energie_demo' : 'conso_temperature',
    },
    {
      name: 'name',
      kind: 'text',
      label: t('data.catalog.fields.name'),
      description: t('data.catalog.fields.nameHelp'),
    },
    {
      name: 'description',
      kind: 'textarea',
      label: t('data.catalog.fields.description'),
      rows: 2,
      wide: true,
    },
    ...levelFields(level, t),
  ];
}

export function editFields(level: CatalogLevel, t: TFunction): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('data.catalog.fields.name'),
      description: t('data.catalog.fields.nameHelp'),
    },
    {
      name: 'description',
      kind: 'textarea',
      label: t('data.catalog.fields.description'),
      rows: 2,
      wide: true,
    },
    ...levelFields(level, t),
  ];
}

export function createDefaults(level: CatalogLevel): FormValues {
  const base: FormValues = { technicalName: '', name: '', description: '' };
  if (level === 'table') return { ...base, uri: '', tableType: 'file', format: 'parquet' };
  if (level === 'field') return { ...base, fieldType: '', nullable: true };
  return base;
}

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/** Valeurs du formulaire de création → corps `Layer` / `Database` / `Table1` / `Field`. */
export function toCreatePayload(level: CatalogLevel, values: FormValues): Record<string, unknown> {
  const technical = text(values['technicalName']);
  const description = text(values['description']);
  return {
    technical_name: technical,
    name: text(values['name']) || technical,
    ...(description ? { description } : {}),
    ...levelPayload(level, values),
  };
}

function levelPayload(level: CatalogLevel, values: FormValues): Record<string, unknown> {
  if (level === 'table') {
    const uri = text(values['uri']);
    const type = text(values['tableType']);
    const format = text(values['format']);
    return { ...(uri ? { uri } : {}), ...(type ? { type } : {}), ...(format ? { format } : {}) };
  }
  if (level === 'field') return { type: text(values['fieldType']), nullable: values['nullable'] !== false };
  return {};
}

/** Valeurs initiales de l'onglet Définition, lues sur l'entrée du contrat. */
export function editDefaults(
  level: CatalogLevel,
  entry: ContractCatalogTable & ContractCatalogField,
): FormValues {
  const base: FormValues = { name: entry.name ?? '', description: entry.description ?? '' };
  if (level === 'table')
    return { ...base, uri: entry.uri ?? '', tableType: entry.type ?? '', format: entry.format ?? '' };
  if (level === 'field') return { ...base, fieldType: entry.type ?? '', nullable: entry.nullable !== false };
  return base;
}

/**
 * Objet COMPLET édité : `toJsonPatch` compare à l'original, il ne doit pas voir disparaître les
 * clés non éditées (`id`, `technical_name`, `created`…). Un champ vidé est retiré, pas mis à `''`.
 */
export function toEditPayload(
  level: CatalogLevel,
  entry: Record<string, unknown>,
  values: FormValues,
): Record<string, unknown> {
  const next: Record<string, unknown> = { ...entry };
  const assign = (key: string, value: unknown) => {
    if (value === '' || value === undefined) delete next[key];
    else next[key] = value;
  };
  assign('name', text(values['name']) || entry['technical_name']);
  assign('description', text(values['description']));
  if (level === 'table') {
    assign('uri', text(values['uri']));
    assign('type', text(values['tableType']));
    assign('format', text(values['format']));
  }
  if (level === 'field') {
    assign('type', text(values['fieldType']));
    next['nullable'] = values['nullable'] !== false;
  }
  return next;
}
