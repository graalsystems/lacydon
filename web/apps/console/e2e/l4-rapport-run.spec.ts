// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke du lot **L4 — rapport d'exécution d'un run** (ADR 0083 §4) : l'onglet « Rapport » lit
 * `GET …/report`, le rapport DÉCLARÉ par le run quel que soit son outil (ici un script d'extraction
 * du mock, pas dbt). Étapes en échec en tête, issue normalisée. Tout passe par MSW.
 *
 * Definition of done : la route se rend **sans une seule erreur de console**, et laisse une capture
 * `l4-run-rapport.png` dans `docs/design/routes/`.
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

test('run : onglet Rapport, étapes déclarées, échec en tête', async ({ page }) => {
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
  await shoot(page, 'l4-run-rapport');
  expect(errors).toEqual([]);
});
