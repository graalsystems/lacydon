// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import {
  CERTIFICATIONS,
  CLASSIFICATIONS,
  parsePrincipal,
  principalKey,
  type CatalogPrincipal,
  type ContractCatalogField,
  type ContractCatalogTable,
  type GlossaryTermRef,
} from './catalog-api';
import type { GlossaryTerm } from './glossary-api';

/**
 * Governance forms (2026-10-19): owner, stewards, tags, certification and glossary
 * terms of a table; description, classification and tags of a column. Pure and tested
 * (`catalog-governance.test.ts`): zod schemas, `FieldSpec`, and the COMPLETE edited object that
 * `ResourceForm` compares with the original to produce the JSON Patch (rule 5 of `web/CLAUDE.md`).
 *
 * Constraints taken from the contract (`Table1.tags`): lowercase, `[a-z0-9_.:-]`, at most 64
 * characters, at most 50 tags. Glossary terms are written by id; the form enters them
 * by NAME (readable) and resolves them against the tenant's glossary.
 */
export const TAG_PATTERN = /^[a-z0-9_.:-]{1,64}$/u;
export const MAX_TAGS = 50;
/** "None" value of a `select` (a `SelectItem` does not accept the empty string). */
export const NONE = 'none';

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const lines = (value: unknown): string[] =>
  Array.isArray(value) ? value.map((item) => text(item)).filter((item) => item !== '') : [];

const tagList = z.custom<unknown>((value) => {
  const tags = lines(value);
  return tags.length <= MAX_TAGS && tags.every((tag) => TAG_PATTERN.test(tag));
}, 'invalid');

// --- table -------------------------------------------------------------------

export function governanceSchema(terms: GlossaryTerm[]) {
  const known = new Set(terms.map((term) => (term.name ?? '').toLowerCase()));
  return z.object({
    owner: z.unknown().optional(),
    stewards: z.custom<unknown>((value) => lines(value).every((item) => parsePrincipal(item)), 'invalid'),
    tags: tagList,
    certification: z.unknown().optional(),
    certificationNote: z.custom<unknown>((value) => text(value).length <= 500, 'tooLong'),
    glossary: z.custom<unknown>(
      (value) => lines(value).every((name) => known.has(name.toLowerCase())),
      'invalid',
    ),
  });
}

/** Label of a principal: its name when known, otherwise `type:id`. */
export type PrincipalOption = { key: string; label: string };

export function governanceFields(
  t: TFunction,
  principals: PrincipalOption[],
  terms: GlossaryTerm[],
): FieldSpec[] {
  const ownerOptions: FieldOption[] = [
    { value: NONE, label: t('catalogTable.governance.noOwner') },
    ...principals.map((principal) => ({ value: principal.key, label: principal.label })),
  ];
  const termNames = terms
    .map((term) => term.name)
    .filter(Boolean)
    .join(', ');
  return [
    {
      name: 'owner',
      kind: 'select',
      label: t('catalogTable.governance.owner'),
      description: t('catalogTable.governance.ownerHelp'),
      options: ownerOptions,
    },
    {
      name: 'certification',
      kind: 'select',
      label: t('catalogTable.governance.certification'),
      options: CERTIFICATIONS.map((status) => ({
        value: status,
        label: t(`catalogTable.certification.${status}`),
      })),
    },
    {
      name: 'certificationNote',
      kind: 'text',
      label: t('catalogTable.governance.certificationNote'),
      wide: true,
    },
    {
      name: 'tags',
      kind: 'list',
      label: t('catalogTable.governance.tags'),
      description: t('catalogTable.governance.tagsHelp', { max: MAX_TAGS }),
    },
    {
      name: 'stewards',
      kind: 'list',
      label: t('catalogTable.governance.stewards'),
      description: t('catalogTable.governance.stewardsHelp'),
    },
    {
      name: 'glossary',
      kind: 'list',
      label: t('catalogTable.governance.glossary'),
      description: termNames
        ? t('catalogTable.governance.glossaryHelp', { terms: termNames })
        : t('catalogTable.governance.glossaryEmpty'),
      wide: true,
    },
  ];
}

export function governanceDefaults(table: ContractCatalogTable): FormValues {
  return {
    owner: table.owner ? principalKey(table.owner) : NONE,
    stewards: (table.stewards ?? []).map(principalKey),
    tags: [...(table.tags ?? [])],
    certification: table.certification?.status ?? 'none',
    certificationNote: table.certification?.note ?? '',
    glossary: (table.glossary_terms ?? []).map((term) => term.name ?? term.id ?? '').filter(Boolean),
  };
}

/** Terms entered by name → `{id, name}` references of the glossary (unknown ones are rejected earlier). */
export function resolveTerms(names: string[], terms: GlossaryTerm[]): GlossaryTermRef[] {
  const byName = new Map(terms.map((term) => [(term.name ?? '').toLowerCase(), term]));
  const seen = new Set<string>();
  const refs: GlossaryTermRef[] = [];
  for (const name of names) {
    const term = byName.get(name.toLowerCase());
    if (!term?.id || seen.has(term.id)) continue;
    seen.add(term.id);
    refs.push({ id: term.id, name: term.name ?? name });
  }
  return refs;
}

/**
 * The COMPLETE edited object: the ungoverned keys (`id`, `uri`, `engine`…) stay as they are;
 * an emptied list is removed, certification keeps `by`/`at` (set by the server, which rewrites
 * them on status change).
 */
export function toGovernancePayload(
  table: ContractCatalogTable,
  values: FormValues,
  terms: GlossaryTerm[],
): Record<string, unknown> {
  const next: Record<string, unknown> = { ...table };
  const assignList = (key: string, list: unknown[]) => {
    if (list.length === 0) delete next[key];
    else next[key] = list;
  };
  const owner = parsePrincipal(values['owner']);
  if (owner) next['owner'] = owner;
  else delete next['owner'];
  assignList(
    'stewards',
    lines(values['stewards'])
      .map(parsePrincipal)
      .filter((principal): principal is CatalogPrincipal => principal !== undefined),
  );
  assignList('tags', [...new Set(lines(values['tags']))]);
  // Terms unchanged: the original reference (`{id, name}`) is reused as is, without a diff.
  const original = new Map((table.glossary_terms ?? []).map((term) => [term.id, term]));
  assignList(
    'glossary_terms',
    resolveTerms(lines(values['glossary']), terms).map((ref) => original.get(ref.id) ?? ref),
  );
  const status = text(values['certification']) || 'none';
  const note = text(values['certificationNote']);
  if (status === 'none' && !note && !table.certification) delete next['certification'];
  else {
    const certification: Record<string, unknown> = { ...(table.certification ?? {}), status };
    if (note) certification['note'] = note;
    else delete certification['note'];
    next['certification'] = certification;
  }
  return next;
}

// --- column -------------------------------------------------------------------

export const fieldGovernanceSchema = z.object({
  description: z.custom<unknown>((value) => text(value).length <= 2_000, 'tooLong'),
  classification: z.unknown().optional(),
  tags: tagList,
});

export function fieldGovernanceFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'description',
      kind: 'textarea',
      label: t('catalogTable.columns.description'),
      rows: 3,
      wide: true,
    },
    {
      name: 'classification',
      kind: 'select',
      label: t('catalogTable.columns.classification'),
      description: t('catalogTable.governance.classificationHelp'),
      options: [
        { value: NONE, label: t('catalogTable.classification.none') },
        ...CLASSIFICATIONS.map((value) => ({ value, label: t(`catalogTable.classification.${value}`) })),
      ],
    },
    {
      name: 'tags',
      kind: 'list',
      label: t('catalogTable.governance.tags'),
      description: t('catalogTable.governance.tagsHelp', { max: MAX_TAGS }),
    },
  ];
}

export function fieldGovernanceDefaults(field: ContractCatalogField): FormValues {
  return {
    description: field.description ?? '',
    classification: field.classification ?? NONE,
    tags: [...(field.tags ?? [])],
  };
}

export function toFieldGovernancePayload(
  field: ContractCatalogField,
  values: FormValues,
): Record<string, unknown> {
  const next: Record<string, unknown> = { ...field };
  const description = text(values['description']);
  if (description) next['description'] = description;
  else delete next['description'];
  const classification = text(values['classification']);
  if (classification && classification !== NONE) next['classification'] = classification;
  else delete next['classification'];
  const tags = [...new Set(lines(values['tags']))];
  if (tags.length > 0) next['tags'] = tags;
  else delete next['tags'];
  return next;
}
