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

describe('governance of a table', () => {
  it('initial values read from the table', () => {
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

  it('without changes, no JSON Patch', () => {
    expect(toJsonPatch(TABLE, toGovernancePayload(TABLE, governanceDefaults(TABLE), TERMS))).toEqual([]);
  });

  it('owner, tags, terms and certification become targeted operations', () => {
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

  it('removing owner and tags removes them, an uncertified table stays so without an empty block', () => {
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

  it('an unknown tag, steward or term is refused before sending', () => {
    const schema = governanceSchema(TERMS);
    const ok = { ...governanceDefaults(TABLE) };
    expect(schema.safeParse(ok).success).toBe(true);
    expect(schema.safeParse({ ...ok, tags: ['Pas Valid'] }).success).toBe(false);
    expect(schema.safeParse({ ...ok, tags: Array.from({ length: 51 }, (_, i) => `t${i}`) }).success).toBe(
      false,
    );
    expect(schema.safeParse({ ...ok, stewards: ['camille'] }).success).toBe(false);
    expect(schema.safeParse({ ...ok, glossary: ['Inconnu'] }).success).toBe(false);
  });

  it('terms are resolved by name, without duplicates', () => {
    expect(resolveTerms(['région', 'Région', 'unknown'], TERMS)).toEqual([{ id: 'g2', name: 'Région' }]);
  });
});

describe('governance of a column', () => {
  const FIELD = { id: 'f1', technical_name: 'tmoy', description: 'Température', tags: ['measure'] };

  it('classification, description and tags', () => {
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

  it('“non classée” removes the classification', () => {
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
