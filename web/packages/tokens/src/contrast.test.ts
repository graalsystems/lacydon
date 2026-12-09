// SPDX-License-Identifier: Apache-2.0
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { isInSrgbGamut, oklchToSrgb, parseOklch, textContrast, toHex } from './contrast';
import { pairDistances, VISIONS, type Vision } from './cvd';
import { declarationsFor, effectiveColors, parseTokens } from './parse-tokens';
import { MODES, THEMES } from './themes';

const css = readFileSync(fileURLToPath(new URL('./tokens.css', import.meta.url)), 'utf8');
const parsed = parseTokens(css);

type Check = { fg: string; bg: string; base?: string; min: number; note?: string };

const NEUTRAL_SURFACES = ['background', 'surface-1', 'surface-2'];
const TEXT_TOKENS = [
  'primary-text',
  'signal-text',
  'agent-text',
  'success-text',
  'info-text',
  'warning-text',
  'danger-text',
  'scheduled-text',
];

/** Séries de graphiques : l'ordre compte (les comparaisons de runs prennent 1, 2, 3). */
const CHART_SERIES = ['chart-1', 'chart-2', 'chart-3', 'chart-4', 'chart-5'];
/**
 * DA-6 : ΔE OKLab × 100 minimal entre DEUX séries quelconques, pour chaque vision simulée
 * (Machado 2009, sévérité 1). Toutes les paires, pas seulement les voisines : un graphique de trois
 * runs peut montrer chart-1 à côté de chart-3.
 */
const MIN_SERIES_DELTA = 10;

const VISION_LABEL: Record<Vision, string> = {
  normal: 'normale',
  deuteranopia: 'deutéranopie',
  protanopia: 'protanopie',
  tritanopia: 'tritanopie',
};

/** Paires vérifiées. AA = 4.5:1 pour le texte ; 3:1 pour le non-textuel (anneau de focus) et les placeholders. */
function checks(): Check[] {
  const list: Check[] = [];
  for (const bg of [...NEUTRAL_SURFACES, 'surface-3', 'popover', 'sidebar']) {
    list.push({ fg: 'foreground', bg, min: 4.5 });
    list.push({ fg: 'muted-foreground', bg, min: 4.5 });
  }
  for (const fg of TEXT_TOKENS) for (const bg of NEUTRAL_SURFACES) list.push({ fg, bg, min: 4.5 });
  for (const hue of ['primary', 'signal', 'agent', 'success', 'info', 'warning', 'danger', 'scheduled']) {
    for (const base of ['background', 'surface-1']) {
      list.push({ fg: `${hue}-text`, bg: `${hue}-subtle`, base, min: 4.5, note: 'badge teinté' });
    }
  }
  list.push({ fg: 'foreground', bg: 'primary-subtle', base: 'surface-1', min: 4.5, note: 'élément actif' });
  list.push({
    fg: 'foreground',
    bg: 'signal-subtle',
    base: 'surface-1',
    min: 4.5,
    note: 'ligne sélectionnée',
  });
  list.push({ fg: 'primary-foreground', bg: 'primary', min: 4.5, note: 'bouton principal' });
  list.push({ fg: 'signal-foreground', bg: 'signal', min: 4.5, note: 'bouton / aplat signal' });
  list.push({ fg: 'agent-foreground', bg: 'agent', min: 4.5, note: 'bouton agent' });
  list.push({ fg: 'danger-foreground', bg: 'danger', min: 4.5, note: 'bouton destructif' });
  for (const bg of NEUTRAL_SURFACES) {
    list.push({ fg: 'subtle-foreground', bg, min: 3, note: 'placeholders uniquement' });
  }
  for (const bg of ['background', 'surface-1']) {
    list.push({ fg: 'input', bg, min: 3, note: 'bordure de champ (non textuel)' });
  }
  list.push({ fg: 'ring', bg: 'background', min: 3, note: 'focus (non textuel)' });
  list.push({ fg: 'ring', bg: 'surface-1', min: 3, note: 'focus (non textuel)' });
  list.push({ fg: 'ring', bg: 'sidebar', min: 3, note: 'focus (non textuel)' });
  // Pastilles de statut : le point coloré (aplat) doit se voir sur le fond teinté de sa pastille.
  for (const hue of ['info', 'success', 'danger', 'warning', 'scheduled']) {
    list.push({
      fg: hue,
      bg: `${hue}-subtle`,
      base: 'surface-1',
      min: 3,
      note: 'point de pastille (non textuel)',
    });
  }
  // Liseré d'entrée active et texte d'accent sur la barre latérale.
  list.push({ fg: 'signal-text', bg: 'sidebar', min: 4.5, note: 'entrée active (barre latérale)' });
  list.push({ fg: 'signal-text', bg: 'sidebar-accent', min: 4.5, note: 'entrée active (barre latérale)' });
  for (const series of CHART_SERIES) {
    for (const bg of NEUTRAL_SURFACES) {
      list.push({ fg: series, bg, min: 3, note: 'tracé de graphique (non textuel, 1.4.11)' });
    }
  }
  for (const name of ['black', 'red', 'green', 'yellow', 'blue', 'magenta', 'cyan', 'white']) {
    for (const variant of [`ansi-${name}`, `ansi-bright-${name}`]) {
      list.push({ fg: variant, bg: 'background', min: 4.5, note: 'logs' });
      list.push({ fg: variant, bg: 'surface-1', min: 4.5, note: 'logs' });
    }
  }
  return list;
}

const combos = THEMES.flatMap((theme) => MODES.map((mode) => ({ theme, mode })));

function colorsFor(themeId: (typeof THEMES)[number]['id'], mode: (typeof MODES)[number]) {
  const table = effectiveColors(parsed, themeId, mode);
  return (name: string) => {
    const value = table.get(`--color-${name}`);
    if (!value) throw new Error(`--color-${name} absent pour ${themeId}/${mode}`);
    return parseOklch(value);
  };
}

describe('tokens.css', () => {
  it.each(combos)('$theme.id/$mode : toutes les couleurs sont dans le gamut sRGB', ({ theme, mode }) => {
    const table = effectiveColors(parsed, theme.id, mode);
    const outOfGamut = [...table]
      .filter(([, value]) => value.startsWith('oklch('))
      .filter(([, value]) => !isInSrgbGamut(parseOklch(value)))
      .map(([name]) => name);
    expect(outOfGamut).toEqual([]);
  });

  it.each(combos)('$theme.id/$mode : contrastes WCAG AA', ({ theme, mode }) => {
    const color = colorsFor(theme.id, mode);
    const failures = checks()
      .map((check) => {
        const ratio = textContrast(
          color(check.fg),
          color(check.bg),
          check.base ? color(check.base) : undefined,
        );
        return { ...check, ratio };
      })
      .filter((result) => result.ratio < result.min)
      .map(
        (r) => `${r.fg} sur ${r.bg}${r.base ? ` (sur ${r.base})` : ''} = ${r.ratio.toFixed(2)} < ${r.min}`,
      );
    expect(failures).toEqual([]);
  });

  it.each(combos)(
    '$theme.id/$mode : séries chart-1..5 distinctes sous daltonisme (ΔE ≥ 10)',
    ({ theme, mode }) => {
      const color = colorsFor(theme.id, mode);
      const series = CHART_SERIES.map((name) => oklchToSrgb(color(name)));
      const ambiguous = pairDistances(series)
        .filter((pair) => pair.delta < MIN_SERIES_DELTA)
        .map(
          (pair) =>
            `${CHART_SERIES[pair.i]} / ${CHART_SERIES[pair.j]} en ${VISION_LABEL[pair.vision]} : ΔE ${pair.delta.toFixed(1)}`,
        );
      expect(ambiguous).toEqual([]);
    },
  );

  /*
   * T1 du plan Graphite : les valeurs sombres sont les défauts `@theme static`, et un token que le
   * bloc clair oublie HÉRITE EN SILENCE de sa valeur sombre (texte sombre sur fond clair, etc.).
   * Chaque token des défauts doit donc être redéclaré dans [data-mode="light"], sauf ceux de cette
   * liste, communs aux deux modes PAR DÉCISION — chacun avec sa raison.
   */
  // Vide depuis la passe du 2026-09-30 : l'aplat indigo a sa valeur claire (l'ancien lime était commun).
  const COMMON_TO_BOTH_MODES: Record<string, string> = {};

  it('chaque token sombre est redéclaré en clair (hors liste blanche commentée)', () => {
    const light = declarationsFor(parsed, '[data-mode="light"]');
    const missing = [...parsed.themeStatic.keys()].filter(
      (name) => !light.has(name) && !(name in COMMON_TO_BOTH_MODES),
    );
    expect(missing, 'tokens sombres sans valeur claire').toEqual([]);
    // La liste blanche ne ment pas : un token « commun » qui serait redéclaré, ou qui n'existe plus,
    // n'a rien à y faire.
    const stale = Object.keys(COMMON_TO_BOTH_MODES).filter(
      (name) => light.has(name) || !parsed.themeStatic.has(name),
    );
    expect(stale, 'liste blanche périmée').toEqual([]);
    // Et l'inverse : un token qui n'existerait qu'en clair serait INDÉFINI en sombre.
    const lightOnly = [...light.keys()].filter((name) => !parsed.defaults.has(name));
    expect(lightOnly, 'tokens définis seulement en clair').toEqual([]);
  });

  it('rapport de contraste à jour (CONTRAST.md)', async () => {
    const lines: string[] = [
      '# Contrastes WCAG des tokens',
      '',
      'Généré par `src/contrast.test.ts` (mise à jour : `pnpm -C web/packages/tokens test -u`).',
      'Seuils : 4.5:1 texte (AA) ; 3:1 anneau de focus et placeholders (`subtle-foreground`, jamais pour du contenu).',
      '',
    ];
    for (const { theme, mode } of combos) {
      const color = colorsFor(theme.id, mode);
      lines.push(`## ${theme.letter} « ${theme.name} » — ${mode === 'dark' ? 'sombre' : 'clair'}`, '');
      lines.push('| Texte | Fond | Ratio | Seuil | Note |', '|---|---|---:|---:|---|');
      for (const check of checks()) {
        const ratio = textContrast(
          color(check.fg),
          color(check.bg),
          check.base ? color(check.base) : undefined,
        );
        const bg = check.base ? `${check.bg} / ${check.base}` : check.bg;
        const fgHex = toHex(oklchToSrgb(color(check.fg)));
        lines.push(
          `| ${check.fg} \`${fgHex}\` | ${bg} | ${ratio.toFixed(2)} | ${check.min} | ${ratio >= check.min ? 'ok' : 'ÉCHEC'}${check.note ? ` · ${check.note}` : ''} |`,
        );
      }
      lines.push('');
    }
    lines.push(
      '## Séries de graphiques sous daltonisme',
      '',
      `ΔE OKLab × 100 entre chaque paire de séries, par vision simulée (matrices de Machado 2009, sévérité 1, en sRGB linéaire — \`src/cvd.ts\`). Seuil : ${MIN_SERIES_DELTA} pour TOUTES les paires. La couleur n'est jamais seule dans un graphique (forme de repère, tirets, libellés directs — WCAG 1.4.1).`,
      '',
    );
    for (const { theme, mode } of combos) {
      const color = colorsFor(theme.id, mode);
      const series = CHART_SERIES.map((name) => oklchToSrgb(color(name)));
      lines.push(`### ${theme.letter} « ${theme.name} » — ${mode === 'dark' ? 'sombre' : 'clair'}`, '');
      lines.push(
        `Série : ${CHART_SERIES.map((name, index) => `${name} \`${toHex(series[index]!)}\``).join(' · ')}`,
        '',
      );
      lines.push(
        `| Paire | ${VISIONS.map((vision) => VISION_LABEL[vision]).join(' | ')} |`,
        `|---|${VISIONS.map(() => '---:').join('|')}|`,
      );
      const distances = pairDistances(series);
      for (let i = 0; i < CHART_SERIES.length; i++) {
        for (let j = i + 1; j < CHART_SERIES.length; j++) {
          const cells = VISIONS.map((vision) => {
            const delta = distances.find((p) => p.i === i && p.j === j && p.vision === vision)!.delta;
            return `${delta.toFixed(1)}${delta < MIN_SERIES_DELTA ? ' ÉCHEC' : ''}`;
          });
          lines.push(`| ${CHART_SERIES[i]} / ${CHART_SERIES[j]} | ${cells.join(' | ')} |`);
        }
      }
      const minimum = Math.min(...distances.map((pair) => pair.delta));
      lines.push('', `Minimum : ${minimum.toFixed(1)} (seuil ${MIN_SERIES_DELTA}).`, '');
    }
    await expect(lines.join('\n')).toMatchFileSnapshot('../CONTRAST.md');
  });
});
