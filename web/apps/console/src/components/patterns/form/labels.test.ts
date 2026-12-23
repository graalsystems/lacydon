// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { labelsField, labelsPayload, labelsSchema, labelsValue, parseLabels } from './labels';

const t = ((key: string) => key) as unknown as TFunction;

describe('labels', () => {
  it('reads an object of strings with Kubernetes keys, prefix included, empty value included', () => {
    const labels = { domain: 'energie', 'graal.systems/project': 'prj_conso', empty: '' };
    expect(parseLabels(labels)).toEqual(labels);
    expect(parseLabels(undefined)).toEqual({});
  });

  it('refuses an invalid key, a non-text value, a shape that is not an object', () => {
    expect(parseLabels({ 'clé accentuée': '1' })).toBeUndefined();
    expect(parseLabels({ '-dash': '1' })).toBeUndefined();
    expect(parseLabels({ a: 1 })).toBeUndefined();
    expect(parseLabels('a=1')).toBeUndefined();
    expect(parseLabels(['a'])).toBeUndefined();
  });

  it('payload: no label → field absent, never `{}`', () => {
    expect(labelsPayload({})).toBeUndefined();
    expect(labelsPayload(undefined)).toBeUndefined();
    expect(labelsPayload({ a: '1' })).toEqual({ a: '1' });
  });

  it('initial value: copy (the form does not mutate the resource), empty if absent', () => {
    const labels = { a: '1' };
    expect(labelsValue(labels)).toEqual(labels);
    expect(labelsValue(labels)).not.toBe(labels);
    expect(labelsValue(null)).toEqual({});
  });

  it('one field, one rule', () => {
    expect(labelsField(t, 'Étiquettes')).toMatchObject({ name: 'labels', kind: 'keyvalue', wide: true });
    expect(labelsSchema.safeParse({ a: '1' }).success).toBe(true);
    expect(labelsSchema.safeParse({ 'a b': '1' }).success).toBe(false);
  });
});
