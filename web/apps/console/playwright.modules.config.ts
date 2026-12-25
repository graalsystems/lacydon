// SPDX-License-Identifier: Apache-2.0
import { fileURLToPath, URL } from 'node:url';
import { defineConfig, devices } from '@playwright/test';

/**
 * A console BUILT with the sample add-on module (ADR 0130), served as built, mocks on:
 * `pnpm e2e:modules`. Separate from the main suite, which runs on a console without any module.
 */
const PORT = Number(process.env['GRAAL_E2E_PORT'] ?? 5173);
const SAMPLE = fileURLToPath(new URL('./e2e/fixtures/console-module/installed.ts', import.meta.url));

export default defineConfig({
  testDir: './e2e/modules',
  outputDir: './test-results',
  workers: 1,
  reporter: [['list']],
  timeout: 60_000,
  expect: { timeout: process.env['CI'] ? 15_000 : 5_000 },
  use: { baseURL: `http://127.0.0.1:${PORT}`, locale: 'fr-FR', colorScheme: 'dark' },
  projects: [
    { name: 'chromium', use: { ...devices['Desktop Chrome'], viewport: { width: 1440, height: 900 } } },
  ],
  webServer: {
    // Under `dist/`: ignored by git and by the linter, emptied by the next ordinary build.
    command: `pnpm run build:e2e --outDir dist/modules && pnpm exec vite preview --outDir dist/modules --port ${PORT} --strictPort --host 127.0.0.1`,
    env: { GRAAL_CONSOLE_MODULES: SAMPLE },
    url: `http://127.0.0.1:${PORT}/login`,
    reuseExistingServer: false,
    timeout: 300_000,
    stdout: 'ignore',
    stderr: 'pipe',
  },
});
