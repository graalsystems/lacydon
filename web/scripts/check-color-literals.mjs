#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
// "Colors only through tokens" guardrail for what ESLint does not see: CSS, HTML, SVG,
// MD(X) and **.astro** under web/apps/**. TS/TSX are covered by ESLint (no-restricted-syntax,
// eslint.config.js) — but ESLint has no astro-eslint-parser here, so the components and pages
// of the marketing site were covered by NEITHER of the two. That is the hole `.astro` closes.
// The color values live in the @graalsystems/tokens and @graalsystems/themes packages (node_modules): no
// file of this repository is allowed to contain any.
// Usage: node scripts/check-color-literals.mjs  (exit code 1 if a hard-coded color is found)
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { extname, join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

const webRoot = fileURLToPath(new URL('..', import.meta.url));
const SCAN_ROOTS = ['apps'];
const EXTENSIONS = new Set(['.astro', '.css', '.html', '.md', '.mdx', '.svg']);
// The CLAUDE.md files QUOTE the rule ("No `#rrggbb`, no `oklch(...)`"): scanning them would make
// the check fail on the documentation of the check itself.
const SKIP_BASENAMES = new Set(['CLAUDE.md']);
const SKIP_DIRS = new Set(['node_modules', 'dist', 'coverage', 'playwright-report', 'test-results', '.vite']);
/**
 * GENERATED and gitignored files: they only exist after a `dev`/`build`, and legitimately
 * contain a color copied from @graalsystems/tokens. Without this list, `pnpm -C web lint`
 * passes on a fresh repository and fails as soon as a build has run — the check was no longer replayable.
 */
const SKIP_FILES = new Set([]);

const COLOR_FN = /\b(?:rgba?|hsla?|hwb|lab|lch|oklab|oklch)\(/;
// Hex in a value (after ":", '= "', "(" or a comma), not an #id selector.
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
    `Hard-coded colors (${problems.length}) — use a token:\n${problems.map((p) => `  ${p}`).join('\n')}\n`,
  );
  process.exit(1);
}
process.stdout.write('check-color-literals: no hard-coded color in web/apps.\n');
