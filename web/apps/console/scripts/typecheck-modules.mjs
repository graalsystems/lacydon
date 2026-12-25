// SPDX-License-Identifier: Apache-2.0
// Type check of a console built with add-on modules: GRAAL_CONSOLE_MODULES=/abs/installed.ts
// pnpm typecheck:modules. `tsc` cannot read a variable, so the paths are written for it.
import { execFileSync } from 'node:child_process';
import { mkdirSync, rmSync, writeFileSync } from 'node:fs';
import { createRequire } from 'node:module';
import { dirname } from 'node:path';
import { fileURLToPath, URL } from 'node:url';
import { modulesFile, SHARED_PACKAGES, SHARED_TEST_PACKAGES } from '../modules.config.ts';

const file = modulesFile();
if (!file) throw new Error('GRAAL_CONSOLE_MODULES is not set');

const root = fileURLToPath(new URL('..', import.meta.url));
const shared = Object.fromEntries(
  [...SHARED_PACKAGES, ...SHARED_TEST_PACKAGES].flatMap((name) => {
    // `@types/x` first: the package itself may carry no type.
    const paths = [`${root}node_modules/@types/${name}`, `${root}node_modules/${name}`];
    return name === '@graal/api'
      ? [[name, [`${root}../../packages/api/src/index.ts`]]]
      : [
          [name, paths],
          [`${name}/*`, paths.map((path) => `${path}/*`)],
        ];
  }),
);
const folder = dirname(file);
// One per run: two modules checked at the same time do not read each other's.
const config = `${root}node_modules/.tmp/tsconfig.modules.${process.pid}.json`;
mkdirSync(`${root}node_modules/.tmp`, { recursive: true });
writeFileSync(
  config,
  JSON.stringify({
    extends: `${root}tsconfig.app.json`,
    compilerOptions: {
      incremental: false,
      paths: { '@/modules/installed': [file], '@/*': [`${root}src/*`], ...shared },
    },
    // The folder of the module too: its tests are reached from nowhere. Not its browser tests, which run in Node.
    include: [`${root}src`, folder],
    exclude: [`${folder}/e2e`, `${folder}/node_modules`],
  }),
);
try {
  execFileSync(
    process.execPath,
    [createRequire(import.meta.url).resolve('typescript/bin/tsc'), '-p', config],
    {
      stdio: 'inherit',
    },
  );
} finally {
  rmSync(config, { force: true });
}
