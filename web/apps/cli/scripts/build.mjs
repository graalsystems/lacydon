// SPDX-License-Identifier: Apache-2.0
import { chmodSync } from 'node:fs';
import { build } from 'esbuild';

/**
 * Builds the CLI as ONE file executable by `node`: dist/graal.mjs.
 *
 * No runtime dependency: the file only contains the CLI code and Node modules
 * (`node:crypto`, `node:child_process`…). No `tsc`: relative imports carry their `.ts`
 * extension (like apps/mcp), which Node runs in development (`node src/bin.ts`) and esbuild resolves here.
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
  // The shebang is set here, nowhere in the sources (otherwise esbuild would write two).
  banner: { js: '#!/usr/bin/env node' },
  logLevel: 'info',
});

chmodSync(outfile, 0o755);
