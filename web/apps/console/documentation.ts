// SPDX-License-Identifier: Apache-2.0
/**
 * The public documentation of the version installed, served by the console at `/documentation.json` (ADR 0144):
 * an assistant that reads it answers for what runs here, not for the latest release. The pages are those of
 * `docs/site/en`, as written; the file is made by the build and lives in the image.
 */
import { createHash } from 'node:crypto';
import { existsSync, readdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';
import { fileURLToPath, URL } from 'node:url';
import type { Plugin } from 'vite';
import { en } from './src/i18n/locales/en.ts';
import { fr } from './src/i18n/locales/fr.ts';

export const DOCUMENTATION_DIR = fileURLToPath(new URL('../../../docs/site/en', import.meta.url));
export const DOCUMENTATION_FILE = 'documentation.json';

export interface ProductDocumentation {
  /** Changes only if a reader of version 1 would no longer understand the file. */
  format: 'product-documentation/1';
  title: string;
  language: string;
  /** Where the same pages are published: `<url>/<path without .md>`. */
  url: string;
  /** Digest of the pages and of the names: the same text gives the same revision. */
  revision: string;
  pages: { path: string; markdown: string }[];
  /**
   * What a console in French shows where the pages, in English, name a screen or a button: a reader that
   * answers in French names what the person sees. Taken from the texts of this console.
   */
  names: { language: string; names: Record<string, string[]> };
}

/** Longer than any button or menu: a sentence of the console is not a name. */
const LONGEST_NAME = 60;
/** One English name may have several translations: the most used ones. */
const VARIANTS = 3;

type Texts = { readonly [key: string]: string | Texts };

const flat = (texts: Texts, prefix = ''): [string, string][] =>
  Object.entries(texts).flatMap(([key, value]) =>
    typeof value === 'string' ? [[prefix + key, value] as [string, string]] : flat(value, `${prefix}${key}.`),
  );

/** The names written in bold in the pages (`**Settings › Members**`) that the French console calls otherwise. */
export function consoleNames(markdown: string, english: Texts = en, french: Texts = fr) {
  const said = new Set(
    [...markdown.matchAll(/\*\*([^*`]+)\*\*/g)]
      .flatMap((found) => (found[1] ?? '').split('›'))
      .map((name) => name.replace(/\s+/g, ' ').replace(/^[ .:,]+|[ .:,]+$/g, '')),
  );
  const translated = new Map(flat(french));
  const shown = new Map<string, Map<string, number>>();
  for (const [key, name] of flat(english)) {
    const other = translated.get(key);
    if (other === undefined || name.length > LONGEST_NAME || !said.has(name)) continue;
    const counts = shown.get(name) ?? new Map<string, number>();
    counts.set(other, (counts.get(other) ?? 0) + 1);
    shown.set(name, counts);
  }
  return Object.fromEntries(
    [...shown]
      .filter(([name, counts]) => counts.size > 1 || !counts.has(name))
      .map(([name, counts]): [string, string[]] => [
        name,
        [...counts]
          .sort((a, b) => b[1] - a[1])
          .slice(0, VARIANTS)
          .map(([other]) => other),
      ])
      .sort(([a], [b]) => (a < b ? -1 : 1)),
  );
}

export function productDocumentation(directory = DOCUMENTATION_DIR): ProductDocumentation {
  const pages = readdirSync(directory, { recursive: true, withFileTypes: true })
    .filter((entry) => entry.isFile() && /\.mdx?$/.test(entry.name))
    .map((entry) => join(entry.parentPath, entry.name))
    .map((file) => ({
      path: file.slice(directory.length + 1).replaceAll('\\', '/'),
      markdown: readFileSync(file, 'utf8'),
    }))
    .sort((a, b) => (a.path < b.path ? -1 : 1));
  if (pages.length === 0) throw new Error(`no page of documentation in ${directory}`);
  const names = { language: 'French', names: consoleNames(pages.map((p) => p.markdown).join('\n')) };
  return {
    format: 'product-documentation/1',
    title: 'graal Data Platform (Lacydon)',
    language: 'en',
    url: 'https://graal.systems/en/docs/data-platform',
    revision: createHash('sha256')
      .update(JSON.stringify([pages, names]))
      .digest('hex')
      .slice(0, 12),
    pages,
    names,
  };
}

/**
 * A build that only has `web/` (`dev/app/console.Dockerfile`) has no documentation to serve: it says so and
 * goes on, and the address answers 404. `documentation.test.ts` refuses that in CI.
 */
export const serveDocumentation = (directory = DOCUMENTATION_DIR): Plugin => ({
  name: 'graal-product-documentation',
  apply: 'build',
  generateBundle() {
    if (!existsSync(directory)) {
      this.warn(`no ${directory}: this console will not serve /${DOCUMENTATION_FILE}`);
      return;
    }
    this.emitFile({
      type: 'asset',
      fileName: DOCUMENTATION_FILE,
      source: JSON.stringify(productDocumentation(directory)),
    });
  },
});
