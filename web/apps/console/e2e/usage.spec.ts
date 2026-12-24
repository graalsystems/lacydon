// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke test of the "Use" tab (ADR 0053): CPU and memory over the last hour of a workspace
 * and of an endpoint (`getMetricsForWorkspace`, `getMetricsForEndpoint`, MSW `usage-handlers.ts`);
 * no console error. Captures in `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('usage: CPU and memory of a workspace then of an endpoint', async ({ page }) => {
  const errors = watchConsole(page);
  const workspace = `/${TENANT}/workspaces/wks-jupyter-conso`;
  await signIn(page, workspace);
  await page.goto(`${workspace}?tab=usage`);
  const panel = page.getByTestId('usage-panel');
  // First render of the tab (route loaded on demand): the loaded Tekton CI exceeded the default 5 s
  // (two failures in a row on c28a8d37, green on the workstation).
  await expect(panel).toBeVisible({ timeout: 15_000 });
  await expect(panel.getByTestId('run-metric')).toHaveCount(2);
  await expect(panel.getByRole('img', { name: /CPU/u })).toBeVisible();
  await shoot(page, 'usage-space');

  await page.goto(`/${TENANT}/projects/prj_conso/endpoints/ept_prevision_conso?tab=usage`);
  await expect(page.getByTestId('usage-panel').getByTestId('run-metric')).toHaveCount(2);
  await shoot(page, 'usage-endpoint');
  expect(errors).toEqual([]);
});
