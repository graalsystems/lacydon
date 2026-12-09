#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
/*
 * Génère, depuis les tokens, les deux choses du thème qui portent une couleur :
 * 1. resources/img/graal-logo-graphite.svg — le wordmark en foreground, les deux anneaux du sigle
 *    (la ligature « aa ») en signal : une image de fond ne sait pas résoudre `currentColor`, les
 *    couleurs doivent donc être écrites dans le fichier (arbitrage DA-4) ;
 * 2. le bloc de couleurs de graal/login/resources/css/graal.css (entre les marqueurs
 * <graal-tokens> et </graal-tokens>) depuis web/packages/tokens/src/tokens.css, thème par défaut,
 * mode SOMBRE. Avant, onze valeurs étaient recopiées à la main et divergeaient en silence.
 *
 *   node web/tools/keycloak-theme/gen-colors.mjs          # réécrit le bloc
 *   node web/tools/keycloak-theme/gen-colors.mjs --check  # échoue si le bloc diverge (sync-to-chart.sh --check)
 *
 * Node 24 retire les types nativement : parse-tokens.ts et contrast.ts s'importent sans build,
 * comme dans apps/site/scripts/gen-og.mjs.
 */
import { readFileSync, writeFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { oklchToSrgb, parseOklch, toHex } from '../../packages/tokens/src/contrast.ts';
import { effectiveColors, parseTokens } from '../../packages/tokens/src/parse-tokens.ts';
import { LOGO_PARTS, LOGO_VIEWBOX } from '../../packages/tokens/src/logo-paths.ts';
import { DEFAULT_THEME } from '../../packages/tokens/src/themes.ts';

const tokensCss = fileURLToPath(new URL('../../packages/tokens/src/tokens.css', import.meta.url));
const themeCss = fileURLToPath(new URL('./graal/login/resources/css/graal.css', import.meta.url));
const logoSvg = fileURLToPath(
  new URL('./graal/login/resources/img/graal-logo-graphite.svg', import.meta.url),
);

/** Variable du thème Keycloak → token graal. */
const MAPPING = [
  ['background', 'background'],
  ['surface-1', 'surface-1'],
  ['surface-2', 'surface-2'],
  ['surface-3', 'surface-3'],
  ['border', 'border'],
  ['input', 'input'],
  ['foreground', 'foreground'],
  ['muted', 'muted-foreground'],
  ['primary', 'primary'],
  ['primary-foreground', 'primary-foreground'],
  ['ring', 'ring'],
  ['danger', 'danger-text'],
  ['danger-subtle', 'danger-subtle'],
  // Passe « nuit électrique » (2026-10-02) : dégradé du bouton et aurore du fond, comme la console.
  ['signal', 'signal'],
  ['agent', 'agent'],
  ['info', 'info'],
  ['magenta', 'ansi-magenta'],
  ['cyan', 'ansi-cyan'],
];

const colors = effectiveColors(parseTokens(readFileSync(tokensCss, 'utf8')), DEFAULT_THEME, 'dark');
const lines = MAPPING.map(([name, token]) => {
  const value = colors.get(`--color-${token}`);
  if (!value) throw new Error(`gen-colors : --color-${token} absent de tokens.css`);
  // En minuscules : c'est la forme que Prettier écrit, le bloc reste donc stable au formatage.
  return `  --graal-${name}: ${toHex(oklchToSrgb(parseOklch(value))).toLowerCase()};`;
});

const hexOf = (token) => toHex(oklchToSrgb(parseOklch(colors.get(`--color-${token}`) ?? ''))).toLowerCase();
const logo = `<svg xmlns="http://www.w3.org/2000/svg" viewBox="${LOGO_VIEWBOX}" role="img" aria-label="graal">
${LOGO_PARTS.map((p) => `  <path fill="${p.role === 'accent' ? hexOf('signal') : hexOf('foreground')}" transform="${p.transform}" d="${p.d}"/>`).join('\n')}
</svg>
`;

const OPEN = '/* <graal-tokens>';
const CLOSE = '/* </graal-tokens> */';
const css = readFileSync(themeCss, 'utf8');
const start = css.indexOf(OPEN);
const headerEnd = css.indexOf('*/', start) + 2;
const end = css.indexOf(CLOSE);
if (start === -1 || end === -1 || headerEnd < 2 || end < headerEnd) {
  process.stderr.write(`gen-colors : marqueurs <graal-tokens> introuvables dans ${themeCss}\n`);
  process.exit(1);
}
const next = `${css.slice(0, headerEnd)}\n${lines.join('\n')}\n  ${css.slice(end)}`;

if (process.argv.includes('--check')) {
  let currentLogo = '';
  try {
    currentLogo = readFileSync(logoSvg, 'utf8');
  } catch {
    // absent : traité comme une divergence ci-dessous
  }
  if (next !== css || currentLogo !== logo) {
    process.stderr.write(
      'thème Keycloak : graal.css ou graal-logo-graphite.svg diverge de tokens.css — lancer web/tools/keycloak-theme/gen-colors.mjs\n',
    );
    process.exit(1);
  }
  process.stdout.write(`thème Keycloak : ${lines.length} couleurs alignées sur tokens.css\n`);
} else {
  writeFileSync(themeCss, next);
  writeFileSync(logoSvg, logo);
  process.stdout.write(
    `gen-colors : ${lines.length} couleurs écrites dans graal.css, logo graal-logo-graphite.svg\n`,
  );
}
