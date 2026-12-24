// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { glossaryDefaults, glossarySchema, toGlossaryEditPayload, toGlossaryInput } from './glossary-forms';

describe('glossary forms', () => {
  it('creation: only the set fields', () => {
    expect(toGlossaryInput({ ...glossaryDefaults(), name: '  PDL ' })).toEqual({ name: 'PDL' });
    expect(
      toGlossaryInput({
        name: 'Point de livraison',
        description: 'Counter',
        synonyms: ['PDL', '', 'PDL', 'PRM'],
        owner: 'group:grp_data_team',
      }),
    ).toEqual({
      name: 'Point de livraison',
      description: 'Counter',
      synonyms: ['PDL', 'PRM'],
      owner: { type: 'group', id: 'grp_data_team' },
    });
  });

  it('editing: minimal JSON Patch, nothing without changes', () => {
    const term = { id: 'g', name: 'Région', synonyms: ['INSEE'], created: '2026-10-01T00:00:00Z' };
    expect(toJsonPatch(term, toGlossaryEditPayload(term, glossaryDefaults(term)))).toEqual([]);
    expect(
      toJsonPatch(
        term,
        toGlossaryEditPayload(term, { ...glossaryDefaults(term), synonyms: [], description: 'x' }),
      ),
    ).toEqual([
      { op: 'remove', path: '/synonyms' },
      { op: 'add', path: '/description', value: 'x' },
    ]);
  });

  it('a name is mandatory', () => {
    expect(glossarySchema.safeParse({ ...glossaryDefaults(), name: ' ' }).success).toBe(false);
    expect(glossarySchema.safeParse({ ...glossaryDefaults(), name: 'Région' }).success).toBe(true);
  });
});
