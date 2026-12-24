// SPDX-License-Identifier: Apache-2.0
import { resolve } from 'node:path';
import { defineConfig, devices } from '@playwright/test';

/**
 * Rehearsal of the demo against a DEPLOYED environment (dev by default): no Vite
 * server, no mock, video recorded. See `docs/handoff/demo-repetitions-j10.md`.
 *
 *   GRAAL_DEMO_PASSWORD=… LD_LIBRARY_PATH=~/.cache/graal-playwright-libs/usr/lib/x86_64-linux-gnu \
 *     pnpm -C web/apps/console exec playwright test -c playwright.demo.config.ts
 *
 * Videos go under `dev/data/` (gitignored): never commit them.
 */
const OUT = resolve(import.meta.dirname, '../../../dev/data/demo-video');

export default defineConfig({
  testDir: './e2e/demo',
  outputDir: OUT,
  fullyParallel: false,
  workers: 1,
  retries: 0,
  reporter: [['list']],
  timeout: 10 * 60_000,
  use: {
    viewport: { width: 1440, height: 900 },
    deviceScaleFactor: 1,
    locale: 'fr-FR',
    timezoneId: 'Europe/Paris',
    colorScheme: 'dark',
    video: { mode: 'on', size: { width: 1440, height: 900 } },
    screenshot: 'off',
  },
  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'], viewport: { width: 1440, height: 900 } } },
  ],
});
