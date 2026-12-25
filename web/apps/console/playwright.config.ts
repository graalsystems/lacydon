// SPDX-License-Identifier: Apache-2.0
import { defineConfig, devices } from '@playwright/test';

/**
 * Playwright — design lab captures and route smoke tests.
 * Viewport fixed at 1440×900 (format of the captures delivered in docs/design/lab/).
 *
 * Chromium system dependencies: this machine has neither libnss3 nor libnspr4 installed
 * and no sudo. Unprivileged workaround (see web/CLAUDE.md):
 *   export LD_LIBRARY_PATH=~/.cache/graal-playwright-libs/usr/lib/x86_64-linux-gnu:$LD_LIBRARY_PATH
 * On a machine where you can elevate: `sudo pnpm -C web/apps/console exec playwright install-deps chromium`.
 */
/**
 * Port of the test server: 5173 by default (CI, single-user workstation). `GRAAL_E2E_PORT` moves it when
 * several sessions share the workstation — without it, `reuseExistingServer` would silently reuse
 * the console of ANOTHER worktree already served on 5173, and the smoke tests would test its code.
 */
const PORT = Number(process.env['GRAAL_E2E_PORT'] ?? 5173);

/**
 * `GRAAL_E2E_SERVER=preview`: the smoke tests run on the ALREADY BUILT console (`build:e2e` then
 * `vite preview`), not on `vite dev`. This is the CI mode (`graal-playwright-e2e` task).
 *
 * Why: `vite dev` compiles each module on demand, at the first `goto` of each route and of
 * each worker. Measured on 2026-11-03 on the CI: 1 worker = 1.2 h; 3 workers on
 * `vite dev` (4 CPUs) = 62 failures, almost all `toBeVisible` exceeding 5 s while Vite and
 * three Chromiums were competing for the CPUs. Built
 * once (a few seconds), the bundle has nothing left to compile during the tests.
 *
 * `build:e2e` keeps what the smoke tests prove on `vite dev`: MSW mocks (`GRAAL_MOCKS=1` keeps
 * `mockServiceWorker.js` in the build), design lab (`GRAAL_DESIGN_LAB=1`), and React in a
 * DEVELOPMENT build (`NODE_ENV=development`) — without it, React warnings (keys, DOM
 * nesting…) would no longer go through `console.error` and the "zero console error" criterion would weaken.
 */
const PREVIEW = process.env['GRAAL_E2E_SERVER'] === 'preview';

/**
 * Number of workers: 1 by default (shared workstation). `GRAAL_E2E_WORKERS` sets it — the CI does,
 * in preview mode only. Never `os.cpus()` (Playwright default): in a container it returns
 * the cores of the HOST, not the cgroup limit (OOMKilled measured, see the graal-playwright-e2e task).
 */
const WORKERS = Number(process.env['GRAAL_E2E_WORKERS'] ?? 1);

export default defineConfig({
  testDir: './e2e',
  // They need a console built with the sample module: `playwright.modules.config.ts`.
  testIgnore: ['**/modules/**'],
  outputDir: './test-results',
  fullyParallel: false,
  workers: WORKERS,
  retries: 0,
  reporter: [['list']],
  timeout: 60_000,
  // Under Tekton CI load, the first load of a page (run, workflow) exceeds the default 5 s:
  // a different failure on each build (2026-11-06 and 07: e4-edge, l0-fixes, social-workspaces-templates), green
  // locally. 15 s in CI only; a real display regression remains red.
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
    // `--host 127.0.0.1`: without it, Vite listens on `localhost`, which Node (>= 17, "verbatim"
    // order) resolves to ::1 as soon as /etc/hosts carries "::1 localhost" — GitHub runners,
    // Docker containers, Kubernetes pods. Vite then listens ONLY on [::1]:5173, the probe
    // below (literal IPv4) is refused, and the CI dies with "Timed out waiting 120000ms
    // from config.webServer" while the server is running. The dev workstation (localhost → 127.0.0.1
    // only) did not see it. So the server listens where Playwright looks (baseURL included).
    command: PREVIEW
      ? `pnpm run build:e2e && pnpm exec vite preview --outDir dist-e2e --port ${PORT} --strictPort --host 127.0.0.1`
      : PORT === 5173
        ? 'pnpm run dev --host 127.0.0.1'
        : `pnpm exec vite --port ${PORT} --strictPort --host 127.0.0.1`,
    url: `http://127.0.0.1:${PORT}/login`,
    reuseExistingServer: !process.env['CI'],
    // Preview mode builds first (`build:e2e`): a few more seconds before the probe.
    timeout: 180_000,
    stdout: 'ignore',
    stderr: 'pipe',
  },
});
