// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des métriques de run (ADR 0111, 2026-11-05) : section « Métriques déclarées » du run (mesures
 * de la plateforme `run.*` et celles d'un job dbt), onglet « Ressources » (ex-« Métriques »), durée p50 /
 * p95 et taux d'échec du job, courbe sur 30 jours d'une mesure choisie, colonne épinglable de la liste des
 * runs. Sans une seule erreur de console ; captures `metriques-run-*.png` dans `docs/design/routes/`.
 * Tout passe par MSW (`db.runMeasures`, `jobMeasureNames`, `jobMeasureSeries`).
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const JOB = `/${TENANT}/projects/prj_conso/jobs/job_1a7e`; // un run terminé (job_8f2c n'a que le run en cours)
const RUN = `/${TENANT}/projects/prj_conso/jobs/job_8f2c/runs/run_01J8Z6K4Q2`;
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

async function signIn(page: Page, target: string) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (query) {
    await page.goto(target);
    await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  }
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('run : les métriques déclarées (plateforme et dbt), puis les ressources', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${RUN}?tab=measures`);

  const table = page.getByTestId('run-measures');
  await expect(table).toBeVisible();
  await expect(table).toContainText('Métriques déclarées');
  await expect(table).toContainText('dbt.rows_affected');
  await expect(table).toContainText('command=run, status=success');
  await expect(table).toContainText('run.duration_seconds');
  // L'unité est traduite, jamais la clé brute.
  await expect(table).toContainText('lignes');
  await expect(table).not.toContainText('run.measures.units');
  await shoot(page, 'metriques-run-declarees');

  await page.getByRole('tab', { name: 'Ressources' }).click();
  await expect(page.getByRole('tab', { name: 'Ressources' })).toHaveAttribute('aria-selected', 'true');
  await shoot(page, 'metriques-run-ressources');

  expect(errors).toEqual([]);
});

test('job : durée p50 / p95, taux d’échec et courbe d’une mesure choisie', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, JOB);

  const stats = page.getByTestId('job-duration-stats');
  await expect(stats).toBeVisible();
  await expect(stats).toContainText('Durée médiane (p50)');
  await expect(stats).toContainText('Durée p95');
  await expect(stats).toContainText('Taux d’échec (30 j)');
  await expect(stats).not.toContainText('—');

  const curve = page.getByTestId('job-measure-curve');
  await expect(curve).toBeVisible();
  await expect(curve.getByRole('img').first()).toBeVisible();
  await page.getByTestId('job-measure-select').click();
  await page.getByRole('option', { name: 'dbt.rows_affected' }).click();
  await expect(curve.getByRole('img').first()).toHaveAttribute('aria-label', /dbt\.rows_affected/u);
  await shoot(page, 'metriques-run-job-courbe');

  expect(errors).toEqual([]);
});

test('liste des runs : une colonne épinglée sur une mesure', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${JOB}?tab=runs`);

  const runs = page.getByTestId('job-runs');
  await expect(runs).toBeVisible();
  await expect(runs).not.toContainText('dbt.rows_affected');
  await page.getByTestId('job-runs-pin').click();
  await page.getByRole('option', { name: 'dbt.rows_affected' }).click();
  await expect(runs.getByRole('columnheader', { name: /dbt\.rows_affected/u })).toBeVisible();
  await shoot(page, 'metriques-run-colonne-epinglee');

  expect(errors).toEqual([]);
});
