// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { labelsField, labelsPayload, labelsSchema, labelsValue, parseLabels } from './labels';

const t = ((key: string) => key) as unknown as TFunction;

describe('étiquettes', () => {
  it('lit un objet de chaînes à clés Kubernetes, préfixe compris, valeur vide comprise', () => {
    const labels = { domaine: 'energie', 'graal.systems/project': 'prj_conso', vide: '' };
    expect(parseLabels(labels)).toEqual(labels);
    expect(parseLabels(undefined)).toEqual({});
  });

  it('refuse une clé invalide, une valeur non textuelle, une forme qui n’est pas un objet', () => {
    expect(parseLabels({ 'clé accentuée': '1' })).toBeUndefined();
    expect(parseLabels({ '-tiret': '1' })).toBeUndefined();
    expect(parseLabels({ a: 1 })).toBeUndefined();
    expect(parseLabels('a=1')).toBeUndefined();
    expect(parseLabels(['a'])).toBeUndefined();
  });

  it('charge utile : aucune étiquette → champ absent, jamais `{}`', () => {
    expect(labelsPayload({})).toBeUndefined();
    expect(labelsPayload(undefined)).toBeUndefined();
    expect(labelsPayload({ a: '1' })).toEqual({ a: '1' });
  });

  it('valeur initiale : copie (le formulaire ne mute pas la ressource), vide si absent', () => {
    const labels = { a: '1' };
    expect(labelsValue(labels)).toEqual(labels);
    expect(labelsValue(labels)).not.toBe(labels);
    expect(labelsValue(null)).toEqual({});
  });

  it('un seul champ, une seule règle', () => {
    expect(labelsField(t, 'Étiquettes')).toMatchObject({ name: 'labels', kind: 'keyvalue', wide: true });
    expect(labelsSchema.safeParse({ a: '1' }).success).toBe(true);
    expect(labelsSchema.safeParse({ 'a b': '1' }).success).toBe(false);
  });
});
