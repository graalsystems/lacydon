// SPDX-License-Identifier: Apache-2.0
/**
 * Lecture de tokens.css pour les tests (et pour les scripts qui dérivent des couleurs : image OG
 * du site, thème Keycloak) : reconstitue, pour chaque thème × mode, la table `nom → valeur OKLCH`
 * effectivement appliquée par la cascade (défauts @theme, puis [data-mode], puis
 * [data-theme][data-mode]).
 *
 * AUCUN import à l'exécution (seulement `import type`, effacé) : `apps/site/scripts/gen-og.mjs`
 * charge ce fichier par le retrait de types natif de Node 24, qui exige des extensions explicites
 * — ce que `allowImportingTsExtensions: false` interdit d'écrire ici.
 */
import type { Mode, ThemeId } from './themes';

type Declarations = Map<string, string>;

function stripComments(css: string): string {
  return css.replace(/\/\*[\s\S]*?\*\//g, '');
}

/** Renvoie le contenu entre l'accolade ouvrante située à `openIndex` et sa fermante. */
function blockAt(css: string, openIndex: number): { body: string; end: number } {
  let depth = 0;
  for (let i = openIndex; i < css.length; i++) {
    if (css[i] === '{') depth++;
    else if (css[i] === '}') {
      depth--;
      if (depth === 0) return { body: css.slice(openIndex + 1, i), end: i };
    }
  }
  throw new Error('Accolade non fermée dans tokens.css');
}

function topLevelDeclarations(body: string): Declarations {
  const decls: Declarations = new Map();
  let depth = 0;
  let flat = '';
  for (const ch of body) {
    if (ch === '{') depth++;
    if (depth === 0) flat += ch;
    if (ch === '}') depth--;
  }
  for (const match of flat.matchAll(/(--color-[a-z0-9-]+)\s*:\s*([^;]+);/g)) {
    const [, name, value] = match;
    if (name && value) decls.set(name, value.trim());
  }
  return decls;
}

/** Règles `sélecteur { … }` de premier niveau dans un bloc. */
function rules(body: string): { selector: string; decls: Declarations }[] {
  const found: { selector: string; decls: Declarations }[] = [];
  let cursor = 0;
  while (cursor < body.length) {
    const open = body.indexOf('{', cursor);
    if (open === -1) break;
    const selector = body.slice(cursor, open).trim();
    const { body: inner, end } = blockAt(body, open);
    found.push({ selector, decls: topLevelDeclarations(inner) });
    cursor = end + 1;
  }
  return found;
}

export type ParsedTokens = {
  /** `@theme static` puis `@theme inline` : tout ce qui vaut quand aucun sélecteur ne s'applique. */
  defaults: Declarations;
  /** `@theme static` SEUL : les tokens du mode par défaut (sombre), hors alias shadcn. */
  themeStatic: Declarations;
  blocks: { selector: string; decls: Declarations }[];
};

export function parseTokens(source: string): ParsedTokens {
  const css = stripComments(source);
  const themeStaticAt = css.indexOf('@theme static');
  if (themeStaticAt === -1) throw new Error('@theme static introuvable');
  const themeStatic = topLevelDeclarations(blockAt(css, css.indexOf('{', themeStaticAt)).body);
  const defaults: Declarations = new Map(themeStatic);

  const inline = css.indexOf('@theme inline');
  if (inline !== -1) {
    for (const [name, value] of topLevelDeclarations(blockAt(css, css.indexOf('{', inline)).body)) {
      defaults.set(name, value);
    }
  }

  const layer = css.indexOf('@layer base');
  const blocks = layer === -1 ? [] : rules(blockAt(css, css.indexOf('{', layer)).body);
  return { defaults, themeStatic, blocks };
}

// Les guillemets du sélecteur dépendent du formateur : on compare sans eux.
const unquote = (selector: string) => selector.replace(/["']/g, '');

/** Déclarations de tous les blocs dont l'UN des sélecteurs est exactement `selector`. */
export function declarationsFor(parsed: ParsedTokens, selector: string): Declarations {
  const wanted = unquote(selector);
  const out: Declarations = new Map();
  for (const block of parsed.blocks) {
    if (block.selector.split(',').some((s) => unquote(s.trim()) === wanted)) {
      for (const [name, value] of block.decls) out.set(name, value);
    }
  }
  return out;
}

const VAR_RE = /^var\((--color-[a-z0-9-]+)\)$/;
const OKLCH_OPAQUE_RE = /^oklch\(\s*([\d.]+)\s+([\d.]+)\s+([\d.]+)\s*\)$/;
/**
 * `color-mix(in oklab, var(--color-a) 14%, var(--color-b))` : la seule forme de mélange admise
 * dans tokens.css (les `*-subtle`). Le second pourcentage, s'il est écrit, doit compléter à 100.
 */
const COLOR_MIX_RE =
  /^color-mix\(\s*in\s+oklab\s*,\s*(var\(--color-[a-z0-9-]+\))\s+([\d.]+)%\s*,\s*(var\(--color-[a-z0-9-]+\))(?:\s+([\d.]+)%)?\s*\)$/;

const round = (value: number) => Number(value.toFixed(4));

/**
 * Mélange de deux couleurs OPAQUES dans OKLab, comme `color-mix(in oklab, …)` d'un navigateur :
 * interpolation linéaire de L, a, b — pas de teinte à interpoler, donc pas de virage de teinte.
 */
function mixOklab(first: string, second: string, share: number): string {
  const lab = (value: string) => {
    const match = OKLCH_OPAQUE_RE.exec(value);
    if (!match) throw new Error(`color-mix : opérande non opaque ou non OKLCH (${value})`);
    const [l, c, h] = [Number(match[1]), Number(match[2]), (Number(match[3]) * Math.PI) / 180];
    return [l, c * Math.cos(h), c * Math.sin(h)] as const;
  };
  const [l1, a1, b1] = lab(first);
  const [l2, a2, b2] = lab(second);
  const l = l1 * share + l2 * (1 - share);
  const a = a1 * share + a2 * (1 - share);
  const b = b1 * share + b2 * (1 - share);
  const c = Math.hypot(a, b);
  const h = c < 1e-6 ? 0 : ((Math.atan2(b, a) * 180) / Math.PI + 360) % 360;
  return `oklch(${round(l)} ${round(c)} ${round(h)})`;
}

function resolveValue(value: string, table: Declarations, depth = 0): string {
  if (depth > 8) throw new Error(`Référence circulaire : ${value}`);
  const ref = VAR_RE.exec(value);
  if (ref) {
    const target = table.get(ref[1] ?? '');
    if (!target) throw new Error(`Token inconnu : ${ref[1]}`);
    return resolveValue(target, table, depth + 1);
  }
  const mix = COLOR_MIX_RE.exec(value);
  if (mix) {
    const [, first, percent, second, rest] = mix;
    const share = Number(percent) / 100;
    if (rest !== undefined && Math.abs(Number(rest) / 100 + share - 1) > 1e-9) {
      throw new Error(`color-mix : les deux parts ne font pas 100 % (${value})`);
    }
    return mixOklab(
      resolveValue(first ?? '', table, depth + 1),
      resolveValue(second ?? '', table, depth + 1),
      share,
    );
  }
  if (value.startsWith('color-mix(')) throw new Error(`color-mix non pris en charge : ${value}`);
  return value;
}

/** Table effective `--color-x → oklch(…)` pour un thème × mode (`var()` et `color-mix()` résolus). */
export function effectiveColors(parsed: ParsedTokens, theme: ThemeId, mode: Mode): Map<string, string> {
  const table: Declarations = new Map(parsed.defaults);
  for (const selector of [`[data-mode="${mode}"]`, `[data-theme="${theme}"][data-mode="${mode}"]`]) {
    for (const [name, value] of declarationsFor(parsed, selector)) table.set(name, value);
  }
  const resolved = new Map<string, string>();
  for (const [name, value] of table) resolved.set(name, resolveValue(value, table));
  return resolved;
}
