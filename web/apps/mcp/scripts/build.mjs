// SPDX-License-Identifier: Apache-2.0
import { readdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join } from 'node:path';
import { build } from 'esbuild';

/**
 * Construit le serveur MCP en un seul fichier exécutable par `node`.
 *
 *   node scripts/build.mjs               → dist/graal-mcp.mjs (le SDK MCP et zod restent externes)
 *   node scripts/build.mjs --standalone  → dist/graal-mcp.standalone.mjs (TOUT est inliné)
 *
 * Pourquoi un bundler plutôt qu'un simple `tsc` : `@graal/api` est consommé **en source TypeScript**
 * (`exports: "./src/index.ts"`) et ses imports relatifs sont sans extension (`./http-error`). Node
 * ne sait pas les résoudre — c'est un choix de `packages/api`, fait pour un front bundlé, et on ne
 * le change pas depuis ici. esbuild inline `@graal/api` et le code de l'app.
 *
 * La forme `--standalone` sert l'image (`Dockerfile`) : un seul fichier, aucun `node_modules`, ni
 * npm ni pnpm dans l'image — donc rien à installer, et rien d'autre à patcher que ce fichier. Elle
 * écrit à côté `dist/graal-mcp.standalone.licenses.txt` : nom, version, licence et texte de chaque
 * paquet inliné, lus dans `node_modules` — le produit est propriétaire, ce qu'il embarque doit
 * rester attribué.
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
  // Forme courante : les dépendances déclarées restent externes ; seul le workspace `@graal/api`
  // est inliné. Forme autonome : rien n'est externe.
  external: standalone ? [] : ['@modelcontextprotocol/sdk', '@modelcontextprotocol/sdk/*', 'zod'],
  // Le shebang est posé ici (et nulle part dans les sources, sinon esbuild en écrirait deux).
  // En autonome, des dépendances CommonJS du SDK appellent `require` sur des modules de Node :
  // un module ESM n'en a pas, on lui en donne un.
  banner: {
    js: standalone
      ? "#!/usr/bin/env node\nimport { createRequire as __graalCreateRequire } from 'node:module';\nconst require = __graalCreateRequire(import.meta.url);"
      : '#!/usr/bin/env node',
  },
  logLevel: 'info',
  metafile: true,
});

/** Racine de paquet d'un chemin d'entrée du bundle, ou `undefined` pour le code du dépôt. */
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
      const text = file
        ? readFileSync(join(root, file), 'utf8').trim()
        : '(aucun fichier de licence dans le paquet)';
      return { id: `${pkg.name}@${pkg.version}`, license: pkg.license ?? '?', text };
    })
    .sort((a, b) => a.id.localeCompare(b.id));
  writeFileSync(
    'dist/graal-mcp.standalone.licenses.txt',
    `Paquets tiers inlinés dans graal-mcp.standalone.mjs (${notices.length})\n\n` +
      notices.map((n) => `== ${n.id} — ${n.license}\n\n${n.text}\n`).join('\n'),
  );
  process.stderr.write(
    `${notices.length} paquets tiers : ${notices.map((n) => `${n.id} (${n.license})`).join(', ')}\n`,
  );
}

const bytes = Object.values(result.metafile.outputs).reduce((total, output) => total + output.bytes, 0);
process.stderr.write(`${outfile} — ${Math.round(bytes / 1024)} Kio (sourcemap compris)\n`);
