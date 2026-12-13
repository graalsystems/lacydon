#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
// Garde-fou « couleurs uniquement via tokens » pour ce qu'ESLint ne voit pas : CSS, HTML, SVG,
// MD(X) et **.astro** sous web/apps/**. Les TS/TSX sont couverts par ESLint (no-restricted-syntax,
// eslint.config.js) — mais ESLint n'a pas d'astro-eslint-parser ici, donc les composants et pages
// du site marketing n'étaient couverts par AUCUN des deux. C'est ce trou que `.astro` ferme.
// Les valeurs de couleur vivent dans les paquets @graalsystems/tokens et @graalsystems/themes (node_modules) : aucun
// fichier de ce dépôt n'a le droit d'en contenir.
// Usage : node scripts/check-color-literals.mjs  (code de sortie 1 si une couleur en dur est trouvée)
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { extname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const webRoot = fileURLToPath(new URL('..', import.meta.url));
const SCAN_ROOTS = ['apps'];
const EXTENSIONS = new Set(['.astro', '.css', '.html', '.md', '.mdx', '.svg']);
// Les CLAUDE.md CITENT la règle (« Aucun `#rrggbb`, aucun `oklch(...)` ») : les scanner ferait
// échouer le contrôle sur la documentation du contrôle lui-même.
const SKIP_BASENAMES = new Set(['CLAUDE.md']);
const SKIP_DIRS = new Set(['node_modules', 'dist', 'coverage', 'playwright-report', 'test-results', '.vite']);
/**
 * Fichiers GÉNÉRÉS et gitignorés : ils n'existent qu'après un `dev`/`build`, et contiennent
 * légitimement une couleur copiée depuis @graalsystems/tokens. Sans cette liste, `pnpm -C web lint`
 * passe sur un dépôt frais et échoue dès qu'un build a tourné — le contrôle n'était plus rejouable.
 */
const SKIP_FILES = new Set([]);

const COLOR_FN = /\b(?:rgba?|hsla?|hwb|lab|lch|oklab|oklch)\(/;
// Hex dans une valeur (après « : », « = " », « ( » ou une virgule), pas un sélecteur #id.
const HEX_VALUE = /(?:[:=(,]\s*["']?|\s)#(?:[0-9a-fA-F]{8}|[0-9a-fA-F]{6}|[0-9a-fA-F]{3,4})\b/;
const NAMED_FILL =
  /\b(?:fill|stroke|stop-color|flood-color|lighting-color)\s*[:=]\s*["']?(?!none|currentColor|url|inherit|transparent|var\()[a-z]+/i;

function* walk(dir) {
  for (const entry of readdirSync(dir)) {
    if (SKIP_DIRS.has(entry)) continue;
    const full = join(dir, entry);
    if (statSync(full).isDirectory()) yield* walk(full);
    else if (
      EXTENSIONS.has(extname(entry)) &&
      !SKIP_BASENAMES.has(entry) &&
      !SKIP_FILES.has(relative(webRoot, full))
    )
      yield full;
  }
}

const stripCssComments = (text) => text.replace(/\/\*[\s\S]*?\*\//g, (m) => m.replace(/[^\n]/g, ' '));
const stripHtmlComments = (text) => text.replace(/<!--[\s\S]*?-->/g, (m) => m.replace(/[^\n]/g, ' '));

const problems = [];
for (const root of SCAN_ROOTS) {
  for (const file of walk(join(webRoot, root))) {
    const raw = readFileSync(file, 'utf8');
    const text = extname(file) === '.css' ? stripCssComments(raw) : stripHtmlComments(stripCssComments(raw));
    text.split('\n').forEach((line, index) => {
      const hit =
        COLOR_FN.exec(line) ??
        HEX_VALUE.exec(line) ??
        (extname(file) === '.svg' ? NAMED_FILL.exec(line) : null);
      if (hit) problems.push(`${relative(webRoot, file)}:${index + 1}  ${line.trim().slice(0, 120)}`);
    });
  }
}

if (problems.length > 0) {
  process.stderr.write(
    `Couleurs en dur (${problems.length}) — utiliser un token :\n${problems.map((p) => `  ${p}`).join('\n')}\n`,
  );
  process.exit(1);
}
process.stdout.write('check-color-literals : aucune couleur en dur dans web/apps.\n');
