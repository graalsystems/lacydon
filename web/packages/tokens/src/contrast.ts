// SPDX-License-Identifier: Apache-2.0
/**
 * Outils de contraste WCAG 2.x pour les tokens OKLCH (sans dépendance).
 * OKLCH → OKLab → sRGB linéaire (matrices de Björn Ottosson, reprises par CSS Color 4).
 */

export type Oklch = { l: number; c: number; h: number; alpha: number };
export type Rgb = [number, number, number];

const OKLCH_RE = /^oklch\(\s*([\d.]+)\s+([\d.]+)\s+([\d.]+)\s*(?:\/\s*([\d.]+))?\s*\)$/;

export function parseOklch(value: string): Oklch {
  const match = OKLCH_RE.exec(value.trim());
  if (!match) throw new Error(`Valeur OKLCH invalide : ${value}`);
  const [, l, c, h, alpha] = match;
  return { l: Number(l), c: Number(c), h: Number(h), alpha: alpha === undefined ? 1 : Number(alpha) };
}

/** sRGB encodé (gamma), non borné : une composante hors [0, 1] signifie hors gamut. */
export function oklchToSrgb({ l, c, h }: Oklch): Rgb {
  const hr = (h * Math.PI) / 180;
  const a = c * Math.cos(hr);
  const b = c * Math.sin(hr);
  const l_ = l + 0.3963377774 * a + 0.2158037573 * b;
  const m_ = l - 0.1055613458 * a - 0.0638541728 * b;
  const s_ = l - 0.0894841775 * a - 1.291485548 * b;
  const L = l_ ** 3;
  const M = m_ ** 3;
  const S = s_ ** 3;
  const linear: Rgb = [
    4.0767416621 * L - 3.3077115913 * M + 0.2309699292 * S,
    -1.2684380046 * L + 2.6097574011 * M - 0.3413193965 * S,
    -0.0041960863 * L - 0.7034186147 * M + 1.707614701 * S,
  ];
  return linear.map((v) => {
    const sign = v < 0 ? -1 : 1;
    const abs = Math.abs(v);
    return sign * (abs <= 0.0031308 ? 12.92 * abs : 1.055 * abs ** (1 / 2.4) - 0.055);
  }) as Rgb;
}

export function isInSrgbGamut(color: Oklch, epsilon = 0.0005): boolean {
  return oklchToSrgb(color).every((v) => v >= -epsilon && v <= 1 + epsilon);
}

const clamp01 = (v: number) => Math.min(1, Math.max(0, v));

/** Compose une couleur semi-transparente sur un fond opaque (dans l'espace sRGB encodé, comme les navigateurs). */
export function composite(fg: Oklch, bg: Oklch): Rgb {
  const top = oklchToSrgb(fg).map(clamp01);
  const bottom = oklchToSrgb(bg).map(clamp01);
  return top.map((v, i) => fg.alpha * v + (1 - fg.alpha) * (bottom[i] ?? 0)) as Rgb;
}

export function relativeLuminance(rgb: Rgb): number {
  const [r, g, b] = rgb.map((v) => {
    const c = clamp01(v);
    return c <= 0.04045 ? c / 12.92 : ((c + 0.055) / 1.055) ** 2.4;
  }) as Rgb;
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
}

export function contrastRatio(a: Rgb, b: Rgb): number {
  const la = relativeLuminance(a);
  const lb = relativeLuminance(b);
  const [hi, lo] = la > lb ? [la, lb] : [lb, la];
  return (hi + 0.05) / (lo + 0.05);
}

/**
 * Contraste d'un texte opaque `fg` sur un fond `bg`. Si `bg` est translucide (fond teinté de badge),
 * il est d'abord composé sur `base` (la surface qui le porte).
 */
export function textContrast(fg: Oklch, bg: Oklch, base?: Oklch): number {
  if (fg.alpha < 1) throw new Error('Les tokens de texte doivent être opaques.');
  if (bg.alpha < 1 && !base) throw new Error('Fond translucide : préciser la surface porteuse.');
  const background = bg.alpha < 1 && base ? composite(bg, base) : oklchToSrgb(bg);
  return contrastRatio(oklchToSrgb(fg), background);
}

export function toHex(rgb: Rgb): string {
  return `#${rgb
    .map((v) =>
      Math.round(clamp01(v) * 255)
        .toString(16)
        .padStart(2, '0'),
    )
    .join('')
    .toUpperCase()}`;
}
