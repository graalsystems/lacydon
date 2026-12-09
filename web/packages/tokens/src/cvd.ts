// SPDX-License-Identifier: Apache-2.0
/**
 * Simulation des daltonismes dichromates et distance perceptuelle OKLab (sans dépendance).
 *
 * Simulation : matrices de Machado, Oliveira et Fernandes (2009), « A Physiologically-based Model
 * for Simulation of Color Vision Deficiency », IEEE TVCG 15(6), sévérité 1,0 — appliquées en sRGB
 * LINÉAIRE, comme le prescrivent les auteurs. Distance : euclidienne dans OKLab (Ottosson, 2020),
 * multipliée par 100 (ΔE « oklab × 100 », du même ordre de grandeur que ΔE 2000 : ~2 = juste
 * perceptible, ≥ 10 = deux séries qu'on ne confond pas d'un coup d'œil).
 */
import type { Rgb } from './contrast';

export type Vision = 'normal' | 'deuteranopia' | 'protanopia' | 'tritanopia';
export const VISIONS: readonly Vision[] = ['normal', 'deuteranopia', 'protanopia', 'tritanopia'];

type Matrix = readonly [Rgb, Rgb, Rgb];

/** Machado 2009, tableau des sévérités, ligne 1,0. */
export const MACHADO_2009: Record<Exclude<Vision, 'normal'>, Matrix> = {
  protanopia: [
    [0.152286, 1.052583, -0.204868],
    [0.114503, 0.786281, 0.099216],
    [-0.003882, -0.048116, 1.051998],
  ],
  deuteranopia: [
    [0.367322, 0.860646, -0.227968],
    [0.280085, 0.672501, 0.047413],
    [-0.01182, 0.04294, 0.968881],
  ],
  tritanopia: [
    [1.255528, -0.076749, -0.178779],
    [-0.078411, 0.930809, 0.147602],
    [0.004733, 0.691367, 0.3039],
  ],
};

const clamp01 = (v: number) => Math.min(1, Math.max(0, v));

export function srgbToLinear(rgb: Rgb): Rgb {
  return rgb.map((v) => {
    const c = clamp01(v);
    return c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
  }) as Rgb;
}

export function linearToSrgb(rgb: Rgb): Rgb {
  return rgb.map((v) => {
    const c = clamp01(v);
    return c <= 0.0031308 ? 12.92 * c : 1.055 * c ** (1 / 2.4) - 0.055;
  }) as Rgb;
}

const apply = (m: Matrix, [r, g, b]: Rgb): Rgb => m.map((row) => row[0] * r + row[1] * g + row[2] * b) as Rgb;

/** Couleur sRGB encodée (gamma) telle que la perçoit un œil `vision` ; bornée au gamut. */
export function simulate(rgb: Rgb, vision: Vision): Rgb {
  if (vision === 'normal') return rgb.map(clamp01) as Rgb;
  return linearToSrgb(apply(MACHADO_2009[vision], srgbToLinear(rgb)));
}

/** sRGB encodé → OKLab `[L, a, b]` (matrices d'Ottosson, reprises par CSS Color 4). */
export function srgbToOklab(rgb: Rgb): Rgb {
  const [r, g, b] = srgbToLinear(rgb);
  const l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
  const m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
  const s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
  return [
    0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
    1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
    0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s,
  ];
}

/** ΔE OKLab × 100 entre deux couleurs sRGB encodées, vues par un œil `vision`. */
export function deltaE(a: Rgb, b: Rgb, vision: Vision = 'normal'): number {
  const [l1, a1, b1] = srgbToOklab(simulate(a, vision));
  const [l2, a2, b2] = srgbToOklab(simulate(b, vision));
  return 100 * Math.hypot(l1 - l2, a1 - a2, b1 - b2);
}

export type PairDistance = { i: number; j: number; vision: Vision; delta: number };

/** Toutes les paires d'une série, pour chaque vision : la matière du test et du rapport. */
export function pairDistances(colors: readonly Rgb[], visions: readonly Vision[] = VISIONS): PairDistance[] {
  const out: PairDistance[] = [];
  for (const vision of visions) {
    for (let i = 0; i < colors.length; i++) {
      for (let j = i + 1; j < colors.length; j++) {
        out.push({ i, j, vision, delta: deltaE(colors[i]!, colors[j]!, vision) });
      }
    }
  }
  return out;
}
