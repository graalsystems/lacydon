// SPDX-License-Identifier: Apache-2.0
import { chmodSync } from 'node:fs';
import { build } from 'esbuild';

/**
 * Construit la CLI en UN fichier exécutable par `node` : dist/graal.mjs.
 *
 * Aucune dépendance d'exécution : le fichier ne contient que le code de la CLI et les modules de Node
 * (`node:crypto`, `node:child_process`…). Pas de `tsc` : les imports relatifs portent leur extension
 * `.ts` (comme apps/mcp), que Node exécute en développement (`node src/bin.ts`) et qu'esbuild résout ici.
 */
const outfile = 'dist/graal.mjs';

await build({
  entryPoints: ['src/bin.ts'],
  outfile,
  bundle: true,
  platform: 'node',
  format: 'esm',
  target: 'node24',
  sourcemap: false,
  // Le shebang est posé ici, nulle part dans les sources (sinon esbuild en écrirait deux).
  banner: { js: '#!/usr/bin/env node' },
  logLevel: 'info',
});

chmodSync(outfile, 0o755);
