// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { formatSpan } from './format';

// Espaces insécables d'Intl ramenés à une espace : le test lit le texte, pas la typographie.
const plain = (value: string) => value.replace(/\s/gu, ' ');

describe('formatSpan', () => {
  it('écrit une durée configurée sans unité nulle', () => {
    expect(plain(formatSpan(300, 'fr'))).toBe('5 min');
    expect(plain(formatSpan(5_400, 'fr'))).toBe('1 h 30 min');
    expect(plain(formatSpan(90, 'fr'))).toBe('1 min 30 s');
    expect(plain(formatSpan(86_400, 'fr'))).toBe('1 j');
    expect(plain(formatSpan(300, 'en'))).toBe('5 min');
  });

  it('zéro reste lisible', () => {
    expect(plain(formatSpan(0, 'fr'))).toBe('0 s');
  });
});
