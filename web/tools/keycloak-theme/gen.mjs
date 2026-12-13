#!/usr/bin/env node
// SPDX-License-Identifier: Apache-2.0
/*
 * Génère le thème de connexion Keycloak `graal` avec `graal-outputs keycloak` (@graalsystems/outputs) :
 * graal.css (bloc <graal-tokens>), theme.properties, les logos (dont graal-logo-graphite.svg), Geist,
 * puis les messages de ./graal/login/messages. Thème : graal-night (direction « nuit électrique »), mode sombre.
 *
 *   node web/tools/keycloak-theme/gen.mjs          # réécrit ./graal
 *   node web/tools/keycloak-theme/gen.mjs --check  # échoue si ./graal diverge (sync-to-chart.sh --check)
 *
 * Le binaire est celui de `web/node_modules/.bin/graal-outputs` (devDependency `@graalsystems/outputs` de
 * web/package.json) ; GRAAL_OUTPUTS_BIN le remplace (poste sans `pnpm install`).
 */
import { spawnSync } from 'node:child_process';
import { existsSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

const ici = fileURLToPath(new URL('.', import.meta.url));
const bin =
  process.env.GRAAL_OUTPUTS_BIN ??
  fileURLToPath(new URL('../../node_modules/.bin/graal-outputs', import.meta.url));
if (!existsSync(bin)) {
  process.stderr.write(
    `gen : ${bin} introuvable — lancer \`pnpm -C web install\` (ou fixer GRAAL_OUTPUTS_BIN)\n`,
  );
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
const r = spawnSync(bin, args, { cwd: ici, stdio: 'inherit' });
if (r.error) throw r.error;
if (check && r.status !== 0) {
  process.stderr.write(
    'thème Keycloak : ./graal diverge de graal-outputs — lancer web/tools/keycloak-theme/gen.mjs\n',
  );
}
process.exit(r.status ?? 1);
