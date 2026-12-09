// SPDX-License-Identifier: Apache-2.0
import { fileURLToPath, URL } from 'node:url';
import react from '@vitejs/plugin-react';
import { searchForWorkspaceRoot } from 'vite';
import { defineConfig } from 'vitest/config';

/**
 * Le contrat qui fait foi vit hors de `web/` (`backend/protocol/src/main/resources`) : les tests
 * de conformité des mocks le lisent en `?raw`. Vite refuse par défaut tout fichier hors de
 * l'espace de travail pnpm — on ouvre CE dossier-là, et lui seul.
 */
const CONTRACT_DIR = fileURLToPath(new URL('../../../backend/protocol/src/main/resources', import.meta.url));
/**
 * ADR 0089 : la grille SaaS versionnée et le catalogue des types d'instance du backend, que les mocks de la page
 * « Tarifs » recopient (`src/mocks/pricing-db.test.ts` les compare). Deux dossiers de DONNÉES, en lecture.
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
  },
});
