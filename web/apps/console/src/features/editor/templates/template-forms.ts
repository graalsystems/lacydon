// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import type { TemplateParameter } from './template-api';

/**
 * Le formulaire « Partir d'un gabarit » : les paramètres d'une version (`findTemplateMetadata`)
 * deviennent des `FieldSpec` — aucun `<input>` écrit à la main. Pur, testé par
 * `template-forms.test.ts`.
 *
 * Correspondance des types de `metadata.json` : `string` → texte, `integer`/`number` → nombre,
 * `boolean` → interrupteur, `array`/`object` (une `structure` de colonnes…) → JSON dans une zone de
 * texte, validé avant l'envoi. Chaque champ part prérempli de l'`example` du gabarit. Le backend
 * EXIGE toute valeur déclarée et refuse toute valeur inconnue ou mal typée (400
 * `TEMPLATE_INVALID_VALUES`) : on vérifie la même chose avant d'envoyer.
 *
 * Le nom du graphe créé (`graphName`) suit la règle de `graph-form.tsx`.
 */
export const GRAPH_NAME = /^[a-z0-9][a-z0-9-]{1,62}$/u;
const PREFIX = 'p_';
export const fieldName = (parameter: string) => `${PREFIX}${parameter}`;

const kindOf = (type: string | undefined): 'json' | 'number' | 'boolean' | 'text' =>
  type === 'array' || type === 'object'
    ? 'json'
    : type === 'integer' || type === 'number'
      ? 'number'
      : type === 'boolean'
        ? 'boolean'
        : 'text';

/** `filtrer-parquet-s3` → `filtrer-parquet-s3-1` : un nom de graphe valide, proposé d'office. */
export const suggestedGraphName = (template: string) =>
  `${
    template
      .toLowerCase()
      .replace(/[^a-z0-9-]+/gu, '-')
      .replace(/^-+/u, '')
      .slice(0, 58) || 'gabarit'
  }-1`;

export function templateFields(t: TFunction, parameters: TemplateParameter[]): FieldSpec[] {
  return [
    {
      name: 'graphName',
      kind: 'text',
      label: t('gallery.form.graphName'),
      description: t('gallery.form.graphNameHelp'),
      required: true,
      wide: true,
    },
    ...parameters.map((parameter): FieldSpec => {
      const kind = kindOf(parameter.type);
      // La description de chaque paramètre est dans le tableau juste au-dessus du formulaire
      // (`template-pages.tsx`) : le champ ne la répète pas.
      const base = {
        name: fieldName(parameter.name),
        label: parameter.name,
        required: kind !== 'boolean',
      };
      if (kind === 'json')
        return {
          ...base,
          kind: 'textarea',
          rows: 4,
          wide: true,
          placeholder: t('gallery.form.jsonPlaceholder'),
        };
      if (kind === 'number') return { ...base, kind: 'number' };
      if (kind === 'boolean') return { ...base, kind: 'switch' };
      return { ...base, kind: 'text' };
    }),
  ];
}

export function templateDefaults(template: string, parameters: TemplateParameter[]): FormValues {
  const values: FormValues = { graphName: suggestedGraphName(template) };
  for (const parameter of parameters) {
    const kind = kindOf(parameter.type);
    const example = parameter.example;
    values[fieldName(parameter.name)] =
      kind === 'json'
        ? example === undefined
          ? ''
          : JSON.stringify(example)
        : kind === 'boolean'
          ? example === true
          : kind === 'number'
            ? typeof example === 'number'
              ? example
              : undefined
            : typeof example === 'string'
              ? example
              : '';
  }
  return values;
}

const parseJson = (value: unknown): unknown => {
  if (typeof value !== 'string' || value.trim() === '') return undefined;
  try {
    return JSON.parse(value) as unknown;
  } catch {
    return undefined;
  }
};

export function templateSchema(t: TFunction, parameters: TemplateParameter[]) {
  const shape: Record<string, z.ZodType> = {
    graphName: z.custom<string>(
      (value) => typeof value === 'string' && GRAPH_NAME.test(value.trim()),
      'invalidName',
    ),
  };
  for (const parameter of parameters) {
    const kind = kindOf(parameter.type);
    const name = fieldName(parameter.name);
    if (kind === 'boolean') shape[name] = z.boolean().optional();
    else if (kind === 'number')
      shape[name] = z.custom<number>(
        (value) =>
          typeof value === 'number' &&
          Number.isFinite(value) &&
          (parameter.type !== 'integer' || Number.isInteger(value)),
        'required',
      );
    else if (kind === 'json')
      shape[name] = z
        .custom<string>((value) => typeof value === 'string' && value.trim() !== '', 'required')
        .refine(
          (value) => {
            const parsed = parseJson(value);
            return parameter.type === 'array'
              ? Array.isArray(parsed)
              : typeof parsed === 'object' && parsed !== null && !Array.isArray(parsed);
          },
          t(parameter.type === 'array' ? 'gallery.form.errors.array' : 'gallery.form.errors.object'),
        );
    else
      shape[name] = z.custom<string>((value) => typeof value === 'string' && value.trim() !== '', 'required');
  }
  return z.object(shape);
}

/** Ce que reçoit `GenerateTemplate` : une valeur par paramètre DÉCLARÉ, typée, rien d'autre. */
export function toTemplateValues(
  parameters: TemplateParameter[],
  values: FormValues,
): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const parameter of parameters) {
    const raw = values[fieldName(parameter.name)];
    const kind = kindOf(parameter.type);
    out[parameter.name] =
      kind === 'json'
        ? parseJson(raw)
        : kind === 'boolean'
          ? raw === true
          : kind === 'number'
            ? raw
            : typeof raw === 'string'
              ? raw.trim()
              : '';
  }
  return out;
}
