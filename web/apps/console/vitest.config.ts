// SPDX-License-Identifier: Apache-2.0
import { fileURLToPath, URL } from 'node:url';
import react from '@vitejs/plugin-react';
import { searchForWorkspaceRoot } from 'vite';
import { defineConfig } from 'vitest/config';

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

export default defineConfig({
  plugins: [react()],
  define: { __APP_VERSION__: JSON.stringify('0.0.0-test') },
  resolve: {
    alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) },
  },
  server: {
    fs: { allow: [searchForWorkspaceRoot(process.cwd()), CONTRACT_DIR, PRICE_GRID_DIR, CHANGELOG_DIR] },
  },
  test: {
    environment: 'jsdom',
    include: ['src/**/*.test.{ts,tsx}'],
    setupFiles: ['./src/test/setup.ts'],
    // Above `asyncUtilTimeout` (setup.ts), or the test would end before its own wait.
    testTimeout: 30_000,
  },
});
