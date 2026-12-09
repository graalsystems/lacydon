// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { toJsonPatch } from './json-patch';

describe('toJsonPatch', () => {
  it('ne produit aucune opération quand rien ne change', () => {
    expect(toJsonPatch({ name: 'a' }, { name: 'a' })).toEqual([]);
  });

  it('remplace une valeur scalaire modifiée', () => {
    expect(toJsonPatch({ name: 'a' }, { name: 'b' })).toEqual([{ op: 'replace', path: '/name', value: 'b' }]);
  });

  it('ajoute et retire des clés', () => {
    const patch = toJsonPatch({ a: 1, b: 2 }, { a: 1, c: 3 });
    expect(patch).toContainEqual({ op: 'remove', path: '/b' });
    expect(patch).toContainEqual({ op: 'add', path: '/c', value: 3 });
    expect(patch).toHaveLength(2);
  });

  it('descend dans les objets imbriqués', () => {
    expect(toJsonPatch({ spec: { cpu: 2, mem: 4 } }, { spec: { cpu: 4, mem: 4 } })).toEqual([
      { op: 'replace', path: '/spec/cpu', value: 4 },
    ]);
  });

  it('remplace un tableau en bloc', () => {
    expect(toJsonPatch({ tags: ['a'] }, { tags: ['a', 'b'] })).toEqual([
      { op: 'replace', path: '/tags', value: ['a', 'b'] },
    ]);
  });

  it('échappe ~ et / dans les segments de chemin (RFC 6901)', () => {
    expect(toJsonPatch({ 'a/b': 1 }, { 'a/b': 2 })).toEqual([{ op: 'replace', path: '/a~1b', value: 2 }]);
    expect(toJsonPatch({ 'a~b': 1 }, { 'a~b': 2 })).toEqual([{ op: 'replace', path: '/a~0b', value: 2 }]);
  });
});
