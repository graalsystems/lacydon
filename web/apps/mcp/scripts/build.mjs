// SPDX-License-Identifier: Apache-2.0
import { readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { build } from 'esbuild';

/**
 * Builds the MCP server into a single file executable by `node`.
 *
 *   node scripts/build.mjs               → dist/graal-mcp.mjs (the MCP SDK and zod stay external)
 *   node scripts/build.mjs --standalone  → dist/graal-mcp.standalone.mjs (EVERYTHING is inlined)
 *
 * Why a bundler rather than a plain `tsc`: `@graal/api` is consumed **as TypeScript source**
 * (`exports: "./src/index.ts"`) and its relative imports have no extension (`./http-error`). Node
 * cannot resolve them — it is a choice of `packages/api`, made for a bundled front end, and we do
 * not change it from here. esbuild inlines `@graal/api` and the app's code.
 *
 * The `--standalone` form serves the image (`Dockerfile`): a single file, no `node_modules`, neither
 * npm nor pnpm in the image — so nothing to install, and nothing else to patch than this file. It
 * writes `dist/graal-mcp.standalone.licenses.txt` alongside: name, version, license and text of each
 * inlined package, read from `node_modules` — the product is proprietary, what it ships must
 * remain attributed.
 */
const standalone = process.argv.includes('--standalone');
const outfile = standalone ? 'dist/graal-mcp.standalone.mjs' : 'dist/graal-mcp.mjs';

const result = await build({
  entryPoints: ['src/bin.ts'],
  outfile,
  bundle: true,
  platform: 'node',
  format: 'esm',
  target: 'node24',
  sourcemap: true,
  // Current form: the declared dependencies stay external; only the `@graal/api` workspace is
  // inlined. Standalone form: nothing is external.
  external: standalone ? [] : ['@modelcontextprotocol/sdk', '@modelcontextprotocol/sdk/*', 'zod'],
  // The shebang is set here (and nowhere in the sources, otherwise esbuild would write two).
  // In standalone mode, CommonJS dependencies of the SDK call `require` on Node modules:
  // an ESM module has none, so we give it one.
  banner: {
    js: standalone
      ? "#!/usr/bin/env node\nimport { createRequire as __graalCreateRequire } from 'node:module';\nconst require = __graalCreateRequire(import.meta.url);"
      : '#!/usr/bin/env node',
  },
  logLevel: 'info',
  metafile: true,
});

/** Package root of a bundle input path, or `undefined` for the repository's code. */
function packageRoot(input) {
  const match = /^(.*node_modules\/(?:@[^/]+\/)?[^/]+)\//.exec(input);
  return match?.[1];
}

if (standalone) {
  const roots = [...new Set(Object.keys(result.metafile.inputs).map(packageRoot).filter(Boolean))];
  const notices = roots
    .map((root) => {
      const pkg = JSON.parse(readFileSync(join(root, 'package.json'), 'utf8'));
      const file = readdirSync(root).find((name) => /^(licen[cs]e|copying)/i.test(name));
      const text = file ? readFileSync(join(root, file), 'utf8').trim() : '(no license file in the package)';
      return { id: `${pkg.name}@${pkg.version}`, license: pkg.license ?? '?', text };
    })
    .sort((a, b) => a.id.localeCompare(b.id));
  writeFileSync(
    'dist/graal-mcp.standalone.licenses.txt',
    `Third-party packages inlined in graal-mcp.standalone.mjs (${notices.length})\n\n` +
      notices.map((n) => `== ${n.id} — ${n.license}\n\n${n.text}\n`).join('\n'),
  );
  process.stderr.write(
    `${notices.length} third-party packages: ${notices.map((n) => `${n.id} (${n.license})`).join(', ')}\n`,
  );
}

const bytes = Object.values(result.metafile.outputs).reduce((total, output) => total + output.bytes, 0);
process.stderr.write(`${outfile} — ${Math.round(bytes / 1024)} KiB (sourcemap included)\n`);
