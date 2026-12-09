// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import type { Rgb } from './contrast';
import { deltaE, linearToSrgb, MACHADO_2009, pairDistances, simulate, srgbToOklab, VISIONS } from './cvd';

const close = (actual: readonly number[], expected: readonly number[], digits = 4) =>
  actual.forEach((value, index) => expect(value).toBeCloseTo(expected[index] ?? NaN, digits));

describe('cvd', () => {
  it('chaque matrice de Machado conserve les gris (lignes de somme 1)', () => {
    for (const matrix of Object.values(MACHADO_2009)) {
      for (const row of matrix) expect(row[0] + row[1] + row[2]).toBeCloseTo(1, 4);
    }
    const grey: Rgb = [0.5, 0.5, 0.5];
    for (const vision of VISIONS) close(simulate(grey, vision), grey);
  });

  it('la vision normale rend la couleur telle quelle (bornée au gamut)', () => {
    close(simulate([0.2, 0.4, 0.6], 'normal'), [0.2, 0.4, 0.6]);
    close(simulate([1.2, -0.1, 0.5], 'normal'), [1, 0, 0.5]);
  });

  it('le rouge pur sous protanopie suit la première colonne de la matrice, en sRGB linéaire', () => {
    const column = MACHADO_2009.protanopia.map((row) => row[0]) as unknown as Rgb;
    close(simulate([1, 0, 0], 'protanopia'), linearToSrgb(column));
  });

  it('OKLab : blanc (1, 0, 0), noir (0, 0, 0)', () => {
    close(srgbToOklab([1, 1, 1]), [1, 0, 0], 3);
    close(srgbToOklab([0, 0, 0]), [0, 0, 0], 6);
  });

  it('ΔE : nul pour deux couleurs identiques, symétrique', () => {
    const a: Rgb = [0.1, 0.6, 0.3];
    const b: Rgb = [0.8, 0.2, 0.4];
    for (const vision of VISIONS) {
      expect(deltaE(a, a, vision)).toBe(0);
      expect(deltaE(a, b, vision)).toBeCloseTo(deltaE(b, a, vision), 10);
    }
  });

  it("reproduit le défaut de l'ancienne série : bleu info et violet agent confondus en deutéranopie", () => {
    // info #60A5FA et agent #A78BFA, les chart-2 et chart-3 sombres d'avant DA-6.
    const info: Rgb = [0x60 / 255, 0xa5 / 255, 0xfa / 255];
    const agent: Rgb = [0xa7 / 255, 0x8b / 255, 0xfa / 255];
    expect(deltaE(info, agent, 'normal')).toBeGreaterThan(10);
    expect(deltaE(info, agent, 'deuteranopia')).toBeLessThan(2);
  });

  it('pairDistances : n(n-1)/2 paires par vision', () => {
    const colors: Rgb[] = [
      [1, 0, 0],
      [0, 1, 0],
      [0, 0, 1],
      [1, 1, 0],
    ];
    expect(pairDistances(colors)).toHaveLength(6 * VISIONS.length);
    expect(pairDistances(colors, ['tritanopia'])).toHaveLength(6);
  });
});
