// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import { parsePrincipal, principalKey } from './catalog-api';
import { NONE, type PrincipalOption } from './catalog-governance';
import type { GlossaryTerm } from './glossary-api';

/**
 * Formulaires du glossaire (création et édition, mêmes champs) — purs, testés par
 * `glossary-forms.test.ts`. Le nom est unique dans le locataire : le serveur répond 409
 * `GLOSSARY_TERM_ALREADY_EXISTS`, que l'écran rattache au champ `name`.
 */
export const TERM_NAME_MAX = 128;
export const TERM_DESCRIPTION_MAX = 4_000;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const lines = (value: unknown): string[] =>
  Array.isArray(value) ? value.map((item) => text(item)).filter((item) => item !== '') : [];

export const glossarySchema = z.object({
  name: z
    .custom<string>((value) => text(value) !== '', 'required')
    .refine((value) => text(value).length <= TERM_NAME_MAX, 'tooLong'),
  description: z.custom<unknown>((value) => text(value).length <= TERM_DESCRIPTION_MAX, 'tooLong'),
  synonyms: z.custom<unknown>(
    (value) => lines(value).every((item) => item.length <= TERM_NAME_MAX),
    'tooLong',
  ),
  owner: z.unknown().optional(),
});

export function glossaryFields(t: TFunction, principals: PrincipalOption[]): FieldSpec[] {
  const owners: FieldOption[] = [
    { value: NONE, label: t('catalogTable.governance.noOwner') },
    ...principals.map((principal) => ({ value: principal.key, label: principal.label })),
  ];
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('glossary.fields.name'),
      required: true,
      placeholder: t('glossary.fields.namePlaceholder'),
    },
    {
      name: 'description',
      kind: 'textarea',
      label: t('glossary.fields.description'),
      description: t('glossary.fields.descriptionHelp'),
      rows: 4,
      wide: true,
    },
    {
      name: 'synonyms',
      kind: 'list',
      label: t('glossary.fields.synonyms'),
      description: t('glossary.fields.synonymsHelp'),
    },
    { name: 'owner', kind: 'select', label: t('glossary.fields.owner'), options: owners },
  ];
}

export function glossaryDefaults(term?: GlossaryTerm): FormValues {
  return {
    name: term?.name ?? '',
    description: term?.description ?? '',
    synonyms: [...(term?.synonyms ?? [])],
    owner: term?.owner ? principalKey(term.owner) : NONE,
  };
}

/** Création : seulement les champs posés (le serveur pose `id`, `created`, `updated`). */
export function toGlossaryInput(values: FormValues): GlossaryTerm {
  const description = text(values['description']);
  const synonyms = [...new Set(lines(values['synonyms']))];
  const owner = parsePrincipal(values['owner']);
  return {
    name: text(values['name']),
    ...(description ? { description } : {}),
    ...(synonyms.length ? { synonyms } : {}),
    ...(owner ? { owner } : {}),
  };
}

/** Édition : l'objet COMPLET édité, comparé à l'original par `ResourceForm` (JSON Patch). */
export function toGlossaryEditPayload(term: GlossaryTerm, values: FormValues): Record<string, unknown> {
  const next: Record<string, unknown> = { ...term };
  const input = toGlossaryInput(values);
  for (const key of ['description', 'synonyms', 'owner'] as const) {
    if (input[key] === undefined) delete next[key];
    else next[key] = input[key];
  }
  next['name'] = input.name;
  return next;
}
