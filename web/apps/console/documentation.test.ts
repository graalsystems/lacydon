// @vitest-environment node
// SPDX-License-Identifier: Apache-2.0
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { build } from 'vite';
import { afterEach, beforeEach, describe, expect, it } from 'vitest';
import {
  consoleNames,
  DOCUMENTATION_FILE,
  productDocumentation,
  serveDocumentation,
} from './documentation.ts';

let folder = '';
beforeEach(() => {
  folder = mkdtempSync(join(tmpdir(), 'graal-documentation-'));
});
afterEach(() => rmSync(folder, { recursive: true, force: true }));

const page = (path: string, text: string) => {
  mkdirSync(join(folder, path, '..'), { recursive: true });
  writeFileSync(join(folder, path), text);
};

/** The files a build with this plugin writes, by name. */
async function built(directory: string): Promise<Map<string, string>> {
  const entry = join(folder, 'entry.js');
  writeFileSync(entry, 'export default 1;');
  const result = await build({
    configFile: false,
    logLevel: 'silent',
    root: folder,
    plugins: [serveDocumentation(directory)],
    build: { write: false, lib: { entry, formats: ['es'], fileName: 'entry' } },
  });
  const outputs = Array.isArray(result) ? result : [result];
  return new Map(
    outputs.flatMap((o) =>
      'output' in o
        ? o.output.map((f) => [f.fileName, f.type === 'asset' ? String(f.source) : f.code] as const)
        : [],
    ),
  );
}

describe('the documentation the console serves (ADR 0144)', () => {
  it('holds the pages of docs/site/en, as written', () => {
    const { pages, format, url } = productDocumentation();
    const paths = pages.map((p) => p.path);
    expect(format).toBe('product-documentation/1');
    expect(url).toBe('https://graal.systems/en/docs/data-platform');
    expect(paths).toContain('index.md');
    expect(paths).toContain('guides/csv-to-sql.md');
    const written = readFileSync(
      new URL('../../../docs/site/en/guides/csv-to-sql.md', import.meta.url),
      'utf8',
    );
    expect(pages.find((p) => p.path === 'guides/csv-to-sql.md')?.markdown).toBe(written);
  });

  it('keeps its revision for the same text, and changes it with a word', () => {
    page('docs/index.md', '# One');
    page('docs/guides/b.md', '# Two');
    page('docs/picture.png', 'not a page');
    const docs = join(folder, 'docs');
    const first = productDocumentation(docs);
    expect(first.pages.map((p) => p.path)).toEqual(['guides/b.md', 'index.md']);
    expect(productDocumentation(docs).revision).toBe(first.revision);
    page('docs/index.md', '# Other');
    expect(productDocumentation(docs).revision).not.toBe(first.revision);
  });

  it('is written by the build, and left out of a build that has no documentation', async () => {
    page('docs/index.md', '# One');
    const written = (await built(join(folder, 'docs'))).get(DOCUMENTATION_FILE);
    expect(JSON.parse(written ?? '{}')).toMatchObject({ pages: [{ path: 'index.md', markdown: '# One' }] });
    expect((await built(join(folder, 'absent'))).has(DOCUMENTATION_FILE)).toBe(false);
  });

  it('gives the French names of what the pages put in bold, and of nothing else', () => {
    const english = {
      nav: { members: 'Members', jobs: 'Jobs' },
      a: { save: 'Save' },
      b: { save: 'Save' },
      k: 'Kafka',
    };
    const french = {
      nav: { members: 'Membres', jobs: 'Travaux' },
      a: { save: 'Enregistrer' },
      b: { save: 'Garder' },
      k: 'Kafka',
    };
    const text = 'Open **Settings › Members**, press **Save** then **Kafka**. Jobs run.';
    expect(consoleNames(text, english, french)).toEqual({
      Members: ['Membres'],
      Save: ['Enregistrer', 'Garder'],
    });
    const { names } = productDocumentation();
    expect(names.language).toBe('French');
    expect(names.names['New connection']).toEqual(['Nouvelle connexion']);
  });

  it('refuses an empty folder: it is a mistake, not a choice', () => {
    mkdirSync(join(folder, 'empty'));
    expect(() => productDocumentation(join(folder, 'empty'))).toThrow(/no page/);
  });
});
