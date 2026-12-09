// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { en } from './locales/en';
import { fr } from './locales/fr';

function keys(tree: object, prefix = ''): string[] {
  return Object.entries(tree).flatMap(([key, value]) =>
    typeof value === 'string' ? [`${prefix}${key}`] : keys(value as object, `${prefix}${key}.`),
  );
}

function interpolations(tree: object): Record<string, string[]> {
  const out: Record<string, string[]> = {};
  const walk = (node: object, prefix: string) => {
    for (const [key, value] of Object.entries(node)) {
      if (typeof value === 'string')
        out[`${prefix}${key}`] = [...value.matchAll(/{{(\w+)(?:,[^}]*)?}}/g)].map((m) => m[1] ?? '').sort();
      else walk(value as object, `${prefix}${key}.`);
    }
  };
  walk(tree, '');
  return out;
}

describe('i18n', () => {
  it('fr et en ont les mêmes clés', () => {
    expect(keys(en).sort()).toEqual(keys(fr).sort());
  });

  it('les variables interpolées sont identiques', () => {
    expect(interpolations(en)).toEqual(interpolations(fr));
  });

  it('aucune traduction vide', () => {
    const values = (tree: object): string[] =>
      Object.values(tree).flatMap((v) => (typeof v === 'string' ? [v] : values(v as object)));
    expect([...values(fr), ...values(en)].filter((v) => v.trim().length === 0)).toEqual([]);
  });
});
