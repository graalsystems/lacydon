// SPDX-License-Identifier: Apache-2.0
import { defineConfig, devices } from '@playwright/test';

/**
 * Playwright — captures du design lab et smokes de route.
 * Viewport figé à 1440×900 (format des captures livrées dans docs/design/lab/).
 *
 * Dépendances système de Chromium : cette machine n'a ni libnss3 ni libnspr4 installés
 * et pas de sudo. Contournement sans privilège (voir web/CLAUDE.md) :
 *   export LD_LIBRARY_PATH=~/.cache/graal-playwright-libs/usr/lib/x86_64-linux-gnu:$LD_LIBRARY_PATH
 * Sur une machine où l'on peut élever : `sudo pnpm -C web/apps/console exec playwright install-deps chromium`.
 */
/**
 * Port du serveur de test : 5173 par défaut (CI, poste seul). `GRAAL_E2E_PORT` le déplace quand
 * plusieurs sessions partagent le poste — sans lui, `reuseExistingServer` réutiliserait en silence
 * la console d'un AUTRE worktree déjà servie sur 5173, et les smokes testeraient son code.
 */
const PORT = Number(process.env['GRAAL_E2E_PORT'] ?? 5173);

/**
 * `GRAAL_E2E_SERVER=preview` : les smokes jouent sur la console DÉJÀ CONSTRUITE (`build:e2e` puis
 * `vite preview`), pas sur `vite dev`. C'est le mode de la CI (task `graal-playwright-e2e`).
 *
 * Pourquoi : `vite dev` compile chaque module à la demande, au premier `goto` de chaque route et de
 * chaque worker. Mesuré le 2026-11-03 sur la CI : 1 worker = 1,2 h ; 3 workers sur
 * `vite dev` (4 CPU) = 62 échecs, presque tous des `toBeVisible` à 5 s dépassés pendant que Vite et
 * trois Chromium se disputaient les CPU. Construit
 * une fois (quelques secondes), le bundle n'a plus rien à compiler pendant les tests.
 *
 * `build:e2e` garde ce que les smokes prouvent sur `vite dev` : mocks MSW (`GRAAL_MOCKS=1` garde
 * `mockServiceWorker.js` dans le build), design lab (`GRAAL_DESIGN_LAB=1`), et React en build de
 * DÉVELOPPEMENT (`NODE_ENV=development`) — sans lui, les avertissements React (clés, imbrication
 * DOM…) ne passeraient plus par `console.error` et le critère « zéro erreur de console » mollirait.
 */
const PREVIEW = process.env['GRAAL_E2E_SERVER'] === 'preview';

/**
 * Nombre de workers : 1 par défaut (poste partagé). `GRAAL_E2E_WORKERS` le pose — la CI le fait,
 * en mode preview uniquement. Jamais `os.cpus()` (défaut Playwright) : dans un conteneur il rend
 * les cœurs de l'HÔTE, pas la limite cgroup (OOMKilled mesuré, voir la task graal-playwright-e2e).
 */
const WORKERS = Number(process.env['GRAAL_E2E_WORKERS'] ?? 1);

export default defineConfig({
  testDir: './e2e',
  outputDir: './test-results',
  fullyParallel: false,
  workers: WORKERS,
  retries: 0,
  reporter: [['list']],
  timeout: 60_000,
  // Sous la charge de la CI Tekton, le premier chargement d'une page (run, workflow) dépasse les 5 s par défaut :
  // un rouge différent à chaque build (2026-11-06 et 07 : e4-edge, l0-corrections, social-espaces-gabarits), verts en
  // local. 15 s en CI seulement ; une vraie régression d'affichage reste rouge.
  expect: { timeout: process.env['CI'] ? 15_000 : 5_000 },
  use: {
    baseURL: `http://127.0.0.1:${PORT}`,
    viewport: { width: 1440, height: 900 },
    deviceScaleFactor: 1,
    locale: 'fr-FR',
    timezoneId: 'Europe/Paris',
    colorScheme: 'dark',
  },
  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'], viewport: { width: 1440, height: 900 } } },
  ],
  webServer: {
    // `--host 127.0.0.1` : sans lui, Vite écoute sur `localhost`, que Node (>= 17, ordre
    // « verbatim ») résout en ::1 dès que /etc/hosts porte « ::1 localhost » — runners GitHub,
    // conteneurs Docker, pods Kubernetes. Vite n'écoute alors QUE sur [::1]:5173, la sonde
    // ci-dessous (IPv4 littéral) est refusée, et la CI meurt en « Timed out waiting 120000ms
    // from config.webServer » alors que le serveur tourne. Le poste de dev (localhost → 127.0.0.1
    // seul) ne le voyait pas. Le serveur écoute donc là où Playwright regarde (baseURL compris).
    command: PREVIEW
      ? `pnpm run build:e2e && pnpm exec vite preview --outDir dist-e2e --port ${PORT} --strictPort --host 127.0.0.1`
      : PORT === 5173
        ? 'pnpm run dev --host 127.0.0.1'
        : `pnpm exec vite --port ${PORT} --strictPort --host 127.0.0.1`,
    url: `http://127.0.0.1:${PORT}/login`,
    reuseExistingServer: !process.env['CI'],
    // Le mode preview construit d'abord (`build:e2e`) : quelques secondes de plus avant la sonde.
    timeout: 180_000,
    stdout: 'ignore',
    stderr: 'pipe',
  },
});
