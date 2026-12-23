#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
/*
 * Generates the `graal` Keycloak login theme with `graal-outputs keycloak` (@graalsystems/outputs):
 * graal.css (<graal-tokens> block), theme.properties, the logos (including graal-logo-graphite.svg), Geist,
 * then the messages of ./graal/login/messages. Theme: graal-night ("electric night" direction), dark mode.
 *
 *   node web/tools/keycloak-theme/gen.mjs          # rewrites ./graal
 *   node web/tools/keycloak-theme/gen.mjs --check  # fails if ./graal diverges (sync-to-chart.sh --check)
 *
 * The binary is that of `web/node_modules/.bin/graal-outputs` (devDependency `@graalsystems/outputs` of
 * web/package.json); GRAAL_OUTPUTS_BIN replaces it (workstation without `pnpm install`).
 */
import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const here = fileURLToPath(new URL('.', import.meta.url));
const bin =
  process.env.GRAAL_OUTPUTS_BIN ??
  fileURLToPath(new URL('../../node_modules/.bin/graal-outputs', import.meta.url));
if (!existsSync(bin)) {
  process.stderr.write(`gen : ${bin} not found — run \`pnpm -C web install\` (or set GRAAL_OUTPUTS_BIN)\n`);
  process.exit(1);
}
const check = process.argv.includes('--check');
const args = [
  'keycloak',
  '--theme',
  'graal-night',
  '--name',
  'graal',
  '--messages',
  'graal/login/messages',
  '--locales',
  'fr,en',
  '--out',
  '.',
  ...(check ? ['--check'] : []),
];
const r = spawnSync(bin, args, { cwd: here, stdio: 'inherit' });
if (r.error) throw r.error;
if (check && r.status !== 0) {
  process.stderr.write(
    'Keycloak theme: ./graal diverges from graal-outputs — run web/tools/keycloak-theme/gen.mjs\n',
  );
}
process.exit(r.status ?? 1);
