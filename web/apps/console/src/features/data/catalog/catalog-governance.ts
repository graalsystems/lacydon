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
 * Formulaires de gouvernance (2026-10-19) : propriétaire, stewards, tags, certification et termes
 * de glossaire d'une table ; description, classification et tags d'une colonne. Pur et testé
 * (`catalog-governance.test.ts`) : schémas zod, `FieldSpec`, et l'objet COMPLET édité que
 * `ResourceForm` compare à l'original pour produire le JSON Patch (règle 5 de `web/CLAUDE.md`).
 *
 * Contraintes reprises du contrat (`Table1.tags`) : minuscules, `[a-z0-9_.:-]`, 64 caractères au
 * plus, 50 tags au plus. Les termes de glossaire s'écrivent par identifiant ; le formulaire les
 * saisit par NOM (lisible) et les résout sur le glossaire du locataire.
 */
export const TAG_PATTERN = /^[a-z0-9_.:-]{1,64}$/u;
export const MAX_TAGS = 50;
/** Valeur « aucun » d'un `select` (un `SelectItem` n'accepte pas la chaîne vide). */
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

/** Libellé d'un principal : son nom quand on le connaît, sinon `type:id`. */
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

/** Termes saisis par nom → références `{id, name}` du glossaire (les inconnus sont refusés plus haut). */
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
 * L'objet COMPLET édité : les clés non gouvernées (`id`, `uri`, `engine`…) restent telles quelles ;
 * une liste vidée est retirée, la certification garde `by`/`at` (posés par le serveur, qui les
 * réécrit au changement de statut).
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
  // Termes inchangés : la référence d'origine (`{id, name}`) est reprise telle quelle, sans diff.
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

// --- colonne -------------------------------------------------------------------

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
