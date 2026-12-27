// SPDX-License-Identifier: Apache-2.0
import { fileURLToPath, URL } from 'node:url';
import react from '@vitejs/plugin-react';
import { searchForWorkspaceRoot } from 'vite';
import { configDefaults, defineConfig } from 'vitest/config';
import { consoleModules } from './modules.config.ts';

/**
 * The authoritative contract lives outside `web/` (`backend/protocol/src/main/resources`): the mock
 * conformance tests read it with `?raw`. By default Vite refuses any file outside the pnpm
 * workspace — we open THAT folder, and it alone.
 */
const CONTRACT_DIR = fileURLToPath(new URL('../../../backend/protocol/src/main/resources', import.meta.url));
/**
 * ADR 0089: the versioned SaaS price grid and the backend's catalog of instance types, which the mocks of
 * the "Pricing" page copy (`src/mocks/pricing-db.test.ts` compares them). Two DATA folders, read-only.
 */
const PRICE_GRID_DIR = fileURLToPath(new URL('../../../dev/billing', import.meta.url));
const CHANGELOG_DIR = fileURLToPath(
  new URL('../../../backend/app/src/main/resources/db/changelog', import.meta.url),
);
/**
 * The names of the permissions, where the API declares them: `permission-names.test.ts` compares every
 * name the console asks for with them.
 */
const PERMISSION_DIRS = ['security/rbac', 'iam/domain', 'ai/domain'].map((folder) =>
  fileURLToPath(new URL(`../../../backend/app/src/main/java/graal/systems/${folder}`, import.meta.url)),
);

const modules = consoleModules();

export default defineConfig({
  plugins: [react()],
  define: { __APP_VERSION__: JSON.stringify('0.0.0-test') },
  resolve: { alias: modules.alias, dedupe: modules.dedupe },
  server: {
    fs: {
      allow: [
        searchForWorkspaceRoot(process.cwd()),
        CONTRACT_DIR,
        PRICE_GRID_DIR,
        CHANGELOG_DIR,
        ...PERMISSION_DIRS,
        ...(modules.directory ? [modules.directory] : []),
      ],
    },
  },
  test: {
    environment: 'jsdom',
    // With GRAAL_CONSOLE_MODULES, the tests of the module: those of the console are its repository's business.
    include: modules.directory
      ? [`${modules.directory}/**/*.test.{ts,tsx}`]
      : ['src/**/*.test.{ts,tsx}', 'documentation.test.ts'],
    // The defaults are read from the console's folder: they do not cover the packages of a module kept elsewhere.
    exclude: [
      ...configDefaults.exclude,
      ...(modules.directory ? [`${modules.directory}/**/node_modules/**`] : []),
    ],
    setupFiles: ['./src/test/setup.ts'],
    // Above `asyncUtilTimeout` (setup.ts), or the test would end before its own wait.
    testTimeout: 30_000,
  },
});
