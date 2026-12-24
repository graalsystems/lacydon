// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Vincent’s feedback of 2026-11-06 on prod (dlt jobs `c360-extract-*`, project client360):
 *   1. Summary: the "Network connections" by their NAME (link), plus those that a binding opens; the image of a
 *      job without `docker_image` says "Image provided by graal (dlt)"; the dlt icon is a square pictogram;
 *      the metrics curve first offers the metrics DECLARED by the run, and marks its single point;
 *   2. Definition: `options.connections` is chosen among the project’s connections, by their name (JSON Patch);
 *   3. Runs: without a number, the first column shows the run name, otherwise the short identifier — a link;
 *   4. Metrics of a run: bars per table / per phase above the table, tiles for scalars;
 *   5. Report of a failed run without a report: the empty state points to the Logs.
 * Mock: `job_dlt1` and its two runs without `metadata.number` (`mocks/db.ts`). Screenshots `job-run-retours-*.png`;
 * no console error.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const JOB = `${PROJECT}/jobs/job_dlt1`;
const RUN_OK = '7f3c2a91-4d5e-4b8a-9c21-0e6f5a3b8d47';
const RUN_KO = 'c41e9b07-2a6d-4f13-8e5b-91d7a0c3f562';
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
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled', fullPage: true });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('1 — Summary of a dlt job: connections named, graal image, readable icon, declared measurements first', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, JOB);
  const heading = page.getByRole('heading', { name: 'c360-extract-contracts' });
  await expect(heading).toBeVisible();

  // Icon: a square pictogram, the size of the other types (16 px), plus the dltHub logotype crushed.
  const icon = heading.locator('svg').first();
  const box = await icon.boundingBox();
  expect(box?.width).toBeGreaterThanOrEqual(15);
  expect(Math.abs((box?.width ?? 0) - (box?.height ?? 0))).toBeLessThan(1);
  await expect(icon).toHaveAttribute('viewBox', '0 0 32 32');

  const summary = page.getByTestId('job-type-summary');
  const network = summary.getByTestId('job-option-dltConnections');
  await expect(network).toContainText('Connexions réseau');
  await expect(network.getByRole('link', { name: 'api-odre' })).toHaveAttribute(
    'href',
    `${PROJECT}/connections/cnx_api_odre`,
  );
  await expect(network.getByRole('link', { name: 's3-energie' })).toBeVisible();
  // The bound database (destination) also opens the network egress: named, marked "by binding".
  const bound = network.locator('[data-bound]');
  await expect(bound).toHaveCount(1);
  await expect(bound.getByRole('link', { name: 'referentiel-pg' })).toBeVisible();
  await expect(bound).toContainText('par liaison');
  await expect(network).not.toContainText('cnx_');

  await expect(summary.getByTestId('job-option-dockerImage')).toContainText('Image fournie par graal (dlt)');

  // Metrics curve: those that the run declares (dlt.*) before those of the platform (run.*).
  const curve = page.getByTestId('job-measure-curve');
  await expect(curve.getByRole('img')).toHaveAccessibleName(/^dlt\./u);
  await curve.getByTestId('job-measure-select').click();
  await expect(page.getByRole('option')).toHaveText([
    'dlt.load_packages',
    'dlt.phase_seconds',
    'dlt.rows_loaded',
    'run.duration_seconds',
    'run.queue_seconds',
  ]);
  await page.getByRole('option', { name: 'dlt.rows_loaded' }).click();
  await expect(curve.getByRole('img')).toHaveAccessibleName(/dlt\.rows_loaded/u);
  // Only one run declared the metric: one point, and a visible marker (no longer a flat line with nothing).
  await expect(curve.getByTestId('run-metric-marker')).toHaveCount(1);
  await expect(curve).toContainText('26');

  await shoot(page, 'job-run-returns-summary');
  expect(errors).toEqual([]);
});

test('2 — Definition: network connections are chosen by name, and sent as JSON Patch', async ({ page }) => {
  const errors = watchConsole(page);
  const patches: unknown[] = [];
  page.on('request', (request) => {
    if (request.method() === 'PATCH' && new URL(request.url()).pathname.endsWith('/jobs/job_dlt1'))
      patches.push(JSON.parse(request.postData() ?? 'null'));
  });
  await signIn(page, JOB);
  await page.getByTestId('tab-definition').click();
  const form = page.getByTestId('job-definition-form');
  const field = form.locator('#field-dltConnections-help').locator('..');
  const choices = field.getByRole('combobox', { name: 'Connexions réseau' });
  await expect(choices).toHaveCount(2);
  await expect(choices.nth(0)).toContainText('api-odre');
  await expect(choices.nth(1)).toContainText('s3-energie');
  await expect(field).not.toContainText('cnx_');

  await field.getByRole('button', { name: 'Ajouter' }).click();
  await choices.nth(2).click();
  await page.getByRole('option', { name: /^sftp-meteo/u }).click();
  await expect(choices.nth(2)).toContainText('sftp-meteo');
  await field.scrollIntoViewIfNeeded();
  await shoot(page, 'job-run-returns-definition');

  await page.getByTestId('job-definition-form-submit').click();
  await expect(page.getByText('Job enregistré.')).toBeVisible();
  expect(patches).toEqual([
    [
      {
        op: 'replace',
        path: '/options/connections',
        value: ['cnx_api_odre', 'cnx_s3_energie', 'cnx_sftp_meteo'],
      },
    ],
  ]);
  expect(errors).toEqual([]);
});

test('3 — Runs of a job: run name, otherwise short id, always a link; never “#—”', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, JOB);
  await page.getByTestId('tab-runs').click();
  const runs = page.getByTestId('job-runs');
  await expect(runs.getByRole('link', { name: 'c360-extract-contracts-x7k2p' })).toHaveAttribute(
    'href',
    `${JOB}/runs/${RUN_OK}`,
  );
  const short = runs.getByRole('link', { name: 'c41e9b07', exact: true });
  await expect(short).toHaveAttribute('href', `${JOB}/runs/${RUN_KO}`);
  await expect(short.locator('[data-run-label="id"]')).toHaveClass(/font-mono/u);
  await expect(runs).not.toContainText('#—');
  await shoot(page, 'job-run-returns-runs');

  // Job list: the last run, without a number, does not show "#0".
  await page.goto(`${PROJECT}/jobs`);
  await expect(page.getByTestId('last-run-link-job_dlt1')).toBeVisible();
  await expect(page.getByTestId('last-run-link-job_dlt1')).not.toContainText('#');
  expect(errors).toEqual([]);
});

test('4 — Metrics of a run: bars per table and per phase, tiles for scalars, table below', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${JOB}/runs/${RUN_OK}`);
  await expect(page.getByRole('heading', { name: 'Run c360-extract-contracts-x7k2p' })).toBeVisible();
  await page.getByTestId('tab-measures').click();

  const rows = page.getByTestId('run-measure-chart-dlt.rows_loaded');
  await expect(rows).toContainText('dlt.rows_loaded par table');
  await expect(rows).toContainText('pipeline=contracts');
  // Sorted from largest to smallest, value as text.
  await expect(rows.getByTestId('run-measure-bar')).toHaveText([
    /^contracts.*18\s?432 lignes$/u,
    /^avenants.*6\s?120 lignes$/u,
    /^clients.*2\s?304 lignes$/u,
    /^_dlt_loads.*1 lignes$/u,
  ]);
  await expect(page.getByTestId('run-measure-chart-dlt.phase_seconds')).toContainText(
    'dlt.phase_seconds par phase',
  );
  await expect(page.getByTestId('run-measure-tile-dlt.load_packages')).toContainText('1 nombre');
  await expect(page.getByTestId('run-measure-tile-run.duration_seconds')).toContainText('95 secondes');
  // The table remains the complete view.
  await expect(page.getByTestId('run-measures')).toContainText('table=avenants');
  await shoot(page, 'job-run-returns-metrics');
  expect(errors).toEqual([]);
});

test('5 — Report of a failed run without a report: the empty state points to Logs', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${JOB}/runs/${RUN_KO}`);
  await expect(page.getByRole('heading', { name: 'Run c41e9b07' })).toBeVisible();
  await page.getByTestId('tab-report').click();
  await expect(page.getByTestId('resource-state-empty')).toContainText('la cause est dans son journal');
  await shoot(page, 'job-run-returns-report-failure');
  await page.getByTestId('run-report-show-logs').click();
  await expect(page).toHaveURL(/tab=logs/u);
  await expect(page.getByTestId('tab-logs')).toHaveAttribute('aria-selected', 'true');
  expect(errors).toEqual([]);
});
