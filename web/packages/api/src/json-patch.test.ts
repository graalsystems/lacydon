// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { toJsonPatch } from './json-patch';

describe('toJsonPatch', () => {
  it('produces no operation when nothing changes', () => {
    expect(toJsonPatch({ name: 'a' }, { name: 'a' })).toEqual([]);
  });

  it('replaces a modified scalar value', () => {
    expect(toJsonPatch({ name: 'a' }, { name: 'b' })).toEqual([{ op: 'replace', path: '/name', value: 'b' }]);
  });

  it('adds and removes keys', () => {
    const patch = toJsonPatch({ a: 1, b: 2 }, { a: 1, c: 3 });
    expect(patch).toContainEqual({ op: 'remove', path: '/b' });
    expect(patch).toContainEqual({ op: 'add', path: '/c', value: 3 });
    expect(patch).toHaveLength(2);
  });

  it('descends into nested objects', () => {
    expect(toJsonPatch({ spec: { cpu: 2, mem: 4 } }, { spec: { cpu: 4, mem: 4 } })).toEqual([
      { op: 'replace', path: '/spec/cpu', value: 4 },
    ]);
  });

  it('replaces an array as a whole', () => {
    expect(toJsonPatch({ tags: ['a'] }, { tags: ['a', 'b'] })).toEqual([
      { op: 'replace', path: '/tags', value: ['a', 'b'] },
    ]);
  });

  it('escapes ~ and / in path segments (RFC 6901)', () => {
    expect(toJsonPatch({ 'a/b': 1 }, { 'a/b': 2 })).toEqual([{ op: 'replace', path: '/a~1b', value: 2 }]);
    expect(toJsonPatch({ 'a~b': 1 }, { 'a~b': 2 })).toEqual([{ op: 'replace', path: '/a~0b', value: 2 }]);
  });
});
