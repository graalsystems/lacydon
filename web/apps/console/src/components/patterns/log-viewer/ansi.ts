// SPDX-License-Identifier: Apache-2.0
/**
 * Parseur ANSI SGR minimal pour le LogViewer : couleurs 16 teintes (+ 256 couleurs ramenées aux 16),
 * gras, atténué, italique, souligné. Les autres séquences (curseur, effacement) sont ignorées.
 * Les couleurs sont rendues via les tokens --color-ansi-* : aucune valeur RGB ici.
 */

export const ANSI_COLORS = [
  'black',
  'red',
  'green',
  'yellow',
  'blue',
  'magenta',
  'cyan',
  'white',
  'bright-black',
  'bright-red',
  'bright-green',
  'bright-yellow',
  'bright-blue',
  'bright-magenta',
  'bright-cyan',
  'bright-white',
] as const;
export type AnsiColor = (typeof ANSI_COLORS)[number];

export type AnsiStyle = {
  fg?: AnsiColor;
  bg?: AnsiColor;
  bold?: boolean;
  dim?: boolean;
  italic?: boolean;
  underline?: boolean;
};

export type AnsiSegment = { text: string; style: AnsiStyle };

const ESC = '\u001b';
const SEQUENCE = new RegExp(`${ESC}\\[([0-9;]*)([A-Za-z])`, 'g');

function color256(n: number): AnsiColor | undefined {
  if (n >= 0 && n < 16) return ANSI_COLORS[n];
  return undefined; // palette 216 couleurs / niveaux de gris : ignorés (restent en couleur par défaut)
}

function applySgr(params: number[], style: AnsiStyle): AnsiStyle {
  let next: AnsiStyle = { ...style };
  for (let i = 0; i < params.length; i++) {
    const code = params[i] ?? 0;
    if (code === 0) next = {};
    else if (code === 1) next.bold = true;
    else if (code === 2) next.dim = true;
    else if (code === 3) next.italic = true;
    else if (code === 4) next.underline = true;
    else if (code === 22) {
      next.bold = false;
      next.dim = false;
    } else if (code === 23) next.italic = false;
    else if (code === 24) next.underline = false;
    else if (code >= 30 && code <= 37) next.fg = ANSI_COLORS[code - 30];
    else if (code === 39) delete next.fg;
    else if (code >= 40 && code <= 47) next.bg = ANSI_COLORS[code - 40];
    else if (code === 49) delete next.bg;
    else if (code >= 90 && code <= 97) next.fg = ANSI_COLORS[code - 90 + 8];
    else if (code >= 100 && code <= 107) next.bg = ANSI_COLORS[code - 100 + 8];
    else if (code === 38 || code === 48) {
      const mode = params[i + 1];
      if (mode === 5) {
        const mapped = color256(params[i + 2] ?? -1);
        if (mapped) next[code === 38 ? 'fg' : 'bg'] = mapped;
        i += 2;
      } else if (mode === 2) {
        i += 4; // truecolor : ignoré (pas de couleur hors tokens)
      }
    }
  }
  return next;
}

/** Découpe une ligne en segments stylés. `state` permet de propager un style ouvert d'une ligne à l'autre. */
export function parseAnsi(
  line: string,
  state: AnsiStyle = {},
): { segments: AnsiSegment[]; state: AnsiStyle } {
  const segments: AnsiSegment[] = [];
  let style = state;
  let last = 0;
  SEQUENCE.lastIndex = 0;
  for (let match = SEQUENCE.exec(line); match; match = SEQUENCE.exec(line)) {
    if (match.index > last) segments.push({ text: line.slice(last, match.index), style });
    if (match[2] === 'm') {
      const params = (match[1] ?? '').split(';').map((p) => (p === '' ? 0 : Number(p)));
      style = applySgr(params, style);
    }
    last = match.index + match[0].length;
  }
  if (last < line.length) segments.push({ text: line.slice(last), style });
  return { segments, state: style };
}

export function stripAnsi(line: string): string {
  return line.replace(SEQUENCE, '');
}

const FG: Record<AnsiColor, string> = {
  black: 'text-ansi-black',
  red: 'text-ansi-red',
  green: 'text-ansi-green',
  yellow: 'text-ansi-yellow',
  blue: 'text-ansi-blue',
  magenta: 'text-ansi-magenta',
  cyan: 'text-ansi-cyan',
  white: 'text-ansi-white',
  'bright-black': 'text-ansi-bright-black',
  'bright-red': 'text-ansi-bright-red',
  'bright-green': 'text-ansi-bright-green',
  'bright-yellow': 'text-ansi-bright-yellow',
  'bright-blue': 'text-ansi-bright-blue',
  'bright-magenta': 'text-ansi-bright-magenta',
  'bright-cyan': 'text-ansi-bright-cyan',
  'bright-white': 'text-ansi-bright-white',
};

const BG: Record<AnsiColor, string> = {
  black: 'bg-ansi-black/25',
  red: 'bg-ansi-red/25',
  green: 'bg-ansi-green/25',
  yellow: 'bg-ansi-yellow/25',
  blue: 'bg-ansi-blue/25',
  magenta: 'bg-ansi-magenta/25',
  cyan: 'bg-ansi-cyan/25',
  white: 'bg-ansi-white/25',
  'bright-black': 'bg-ansi-bright-black/25',
  'bright-red': 'bg-ansi-bright-red/25',
  'bright-green': 'bg-ansi-bright-green/25',
  'bright-yellow': 'bg-ansi-bright-yellow/25',
  'bright-blue': 'bg-ansi-bright-blue/25',
  'bright-magenta': 'bg-ansi-bright-magenta/25',
  'bright-cyan': 'bg-ansi-bright-cyan/25',
  'bright-white': 'bg-ansi-bright-white/25',
};

/** Classes Tailwind (tokens) pour un style ANSI. */
export function ansiClassName(style: AnsiStyle): string {
  const classes: string[] = [];
  if (style.fg) classes.push(FG[style.fg]);
  if (style.bg) classes.push(BG[style.bg]);
  if (style.bold) classes.push('font-semibold');
  if (style.dim) classes.push('opacity-70');
  if (style.italic) classes.push('italic');
  if (style.underline) classes.push('underline');
  return classes.join(' ');
}
