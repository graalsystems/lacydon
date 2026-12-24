// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke test of lot **L4 — execution report of a run** (ADR 0083 §4): the "Report" tab reads
 * `GET …/report`, the report DECLARED by the run whatever its tool (here an extraction script
 * from the mock, not dbt). Failed steps first, normalized outcome. Everything goes through MSW.
 *
 * Definition of done: the route renders **without a single console error**, and leaves a capture
 * `l4-run-report.png` in `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const RUN_PATH = `/${TENANT}/projects/prj_conso/jobs/job_8f2c/runs/run_01J8Z6K4Q2`;
const NAV = 'Navigation principale';

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (!message.text().startsWith('Failed to load resource')) errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function shoot(page: Page, name: string) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('run: Report tab, declared steps, failure first', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto(`/login?returnTo=${encodeURIComponent(RUN_PATH)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === RUN_PATH);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  await page.getByTestId('tab-report').click();
  await expect(page.getByTestId('run-report-summary')).toContainText('extract-conso');
  const first = page.getByTestId('run-report-steps').locator('tbody tr').first();
  await expect(first).toContainText('meteo');
  await expect(first.locator('[data-outcome]')).toHaveAttribute('data-outcome', 'failure');
  await shoot(page, 'l4-run-report');
  expect(errors).toEqual([]);
});
