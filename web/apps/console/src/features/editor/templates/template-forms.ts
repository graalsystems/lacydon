// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import type { TemplateParameter } from './template-api';

/**
 * The "Start from a template" form: the parameters of a version (`findTemplateMetadata`)
 * become `FieldSpec`s — no hand-written `<input>`. Pure, tested by
 * `template-forms.test.ts`.
 *
 * Mapping of the `metadata.json` types: `string` → text, `integer`/`number` → number,
 * `boolean` → switch, `array`/`object` (a column `structure`…) → JSON in a text
 * area, validated before sending. Each field starts prefilled with the template's `example`. The backend
 * REQUIRES every declared value and rejects any unknown or mistyped value (400
 * `TEMPLATE_INVALID_VALUES`): we check the same thing before sending.
 *
 * The name of the created graph (`graphName`) follows the rule of `graph-form.tsx`.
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

/** `filter-parquet-s3` → `filter-parquet-s3-1`: a valid graph name, offered automatically. */
export const suggestedGraphName = (template: string) =>
  `${
    template
      .toLowerCase()
      .replace(/[^a-z0-9-]+/gu, '-')
      .replace(/^-+/u, '')
      .slice(0, 58) || 'template'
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
      // The description of each parameter is in the table just above the form
      // (`template-pages.tsx`): the field does not repeat it.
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

/** What `GenerateTemplate` receives: one value per DECLARED parameter, typed, nothing else. */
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
