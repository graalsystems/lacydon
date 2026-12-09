// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import {
  fieldGovernanceDefaults,
  fieldGovernanceSchema,
  governanceDefaults,
  governanceSchema,
  NONE,
  resolveTerms,
  toFieldGovernancePayload,
  toGovernancePayload,
} from './catalog-governance';

const TERMS = [
  { id: 'g1', name: 'Consommation' },
  { id: 'g2', name: 'Région' },
];
const TABLE = {
  id: 't1',
  technical_name: 'conso',
  uri: 's3://b/conso',
  owner: { type: 'user' as const, id: 'usr_camille' },
  tags: ['energie'],
  glossary_terms: [{ id: 'g1', name: 'Consommation' }],
  certification: { status: 'certified' as const, note: 'ok', by: 'camille', at: '2026-10-01T00:00:00Z' },
};

describe('gouvernance d’une table', () => {
  it('valeurs initiales lues sur la table', () => {
    expect(governanceDefaults(TABLE)).toEqual({
      owner: 'user:usr_camille',
      stewards: [],
      tags: ['energie'],
      certification: 'certified',
      certificationNote: 'ok',
      glossary: ['Consommation'],
    });
    expect(governanceDefaults({}).owner).toBe(NONE);
  });

  it('sans modification, aucun JSON Patch', () => {
    expect(toJsonPatch(TABLE, toGovernancePayload(TABLE, governanceDefaults(TABLE), TERMS))).toEqual([]);
  });

  it('propriétaire, tags, termes et certification deviennent des opérations ciblées', () => {
    const after = toGovernancePayload(
      TABLE,
      {
        ...governanceDefaults(TABLE),
        owner: 'group:grp_dsi',
        stewards: ['user:usr_yanis'],
        tags: ['energie', 'rte', 'rte'],
        certification: 'deprecated',
        certificationNote: '',
        glossary: ['consommation', 'Région'],
      },
      TERMS,
    );
    expect(toJsonPatch(TABLE, after)).toEqual([
      { op: 'replace', path: '/owner/type', value: 'group' },
      { op: 'replace', path: '/owner/id', value: 'grp_dsi' },
      { op: 'replace', path: '/tags', value: ['energie', 'rte'] },
      {
        op: 'replace',
        path: '/glossary_terms',
        value: [
          { id: 'g1', name: 'Consommation' },
          { id: 'g2', name: 'Région' },
        ],
      },
      { op: 'replace', path: '/certification/status', value: 'deprecated' },
      { op: 'remove', path: '/certification/note' },
      { op: 'add', path: '/stewards', value: [{ type: 'user', id: 'usr_yanis' }] },
    ]);
  });

  it('retirer propriétaire et tags les retire, une table non certifiée le reste sans bloc vide', () => {
    const bare = { id: 't2', owner: { type: 'user' as const, id: 'u' }, tags: ['a'] };
    expect(
      toJsonPatch(
        bare,
        toGovernancePayload(bare, { ...governanceDefaults(bare), owner: NONE, tags: [] }, TERMS),
      ),
    ).toEqual([
      { op: 'remove', path: '/owner' },
      { op: 'remove', path: '/tags' },
    ]);
  });

  it('un tag, un steward ou un terme inconnu est refusé avant l’envoi', () => {
    const schema = governanceSchema(TERMS);
    const ok = { ...governanceDefaults(TABLE) };
    expect(schema.safeParse(ok).success).toBe(true);
    expect(schema.safeParse({ ...ok, tags: ['Pas Valide'] }).success).toBe(false);
    expect(schema.safeParse({ ...ok, tags: Array.from({ length: 51 }, (_, i) => `t${i}`) }).success).toBe(
      false,
    );
    expect(schema.safeParse({ ...ok, stewards: ['camille'] }).success).toBe(false);
    expect(schema.safeParse({ ...ok, glossary: ['Inconnu'] }).success).toBe(false);
  });

  it('les termes se résolvent par nom, sans doublon', () => {
    expect(resolveTerms(['région', 'Région', 'inconnu'], TERMS)).toEqual([{ id: 'g2', name: 'Région' }]);
  });
});

describe('gouvernance d’une colonne', () => {
  const FIELD = { id: 'f1', technical_name: 'tmoy', description: 'Température', tags: ['mesure'] };

  it('classification, description et tags', () => {
    const after = toFieldGovernancePayload(FIELD, {
      ...fieldGovernanceDefaults(FIELD),
      classification: 'pii',
      description: '',
      tags: [],
    });
    expect(toJsonPatch(FIELD, after)).toEqual([
      { op: 'remove', path: '/description' },
      { op: 'remove', path: '/tags' },
      { op: 'add', path: '/classification', value: 'pii' },
    ]);
  });

  it('« non classée » retire la classification', () => {
    const classified = { ...FIELD, classification: 'internal' as const };
    expect(
      toJsonPatch(
        classified,
        toFieldGovernancePayload(classified, {
          ...fieldGovernanceDefaults(classified),
          classification: NONE,
        }),
      ),
    ).toEqual([{ op: 'remove', path: '/classification' }]);
    expect(fieldGovernanceSchema.safeParse({ ...fieldGovernanceDefaults(FIELD), tags: ['X'] }).success).toBe(
      false,
    );
  });
});
