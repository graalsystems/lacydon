// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Retours de Vincent du 2026-11-06 sur la prod (jobs dlt `c360-extract-*`, projet client360) :
 *   1. Résumé : les « Connexions réseau » par leur NOM (lien), plus celles qu'une liaison ouvre ; l'image d'un
 *      job sans `docker_image` dit « Image fournie par graal (dlt) » ; l'icône dlt est un pictogramme carré ;
 *      la courbe des mesures propose d'abord les mesures DÉCLARÉES par le run, et marque son point unique ;
 *   2. Définition : `options.connections` se choisit dans les connexions du projet, par leur nom (JSON Patch) ;
 *   3. Runs : sans numéro, la première colonne montre le nom du run, sinon l'identifiant court — un lien ;
 *   4. Métriques d'un run : barres par table / par phase au-dessus du tableau, tuiles pour les scalaires ;
 *   5. Rapport d'un run en échec sans rapport : l'état vide renvoie aux Logs.
 * Mock : `job_dlt1` et ses deux runs sans `metadata.number` (`mocks/db.ts`). Captures `job-run-retours-*.png` ;
 * aucune erreur de console.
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

test('1 — Résumé d’un job dlt : connexions nommées, image de graal, icône lisible, mesures déclarées d’abord', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, JOB);
  const heading = page.getByRole('heading', { name: 'c360-extract-contrats' });
  await expect(heading).toBeVisible();

  // Icône : un pictogramme carré, à la taille des autres types (16 px), plus le logotype dltHub écrasé.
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
  // La base liée (destination) ouvre aussi la sortie réseau : nommée, marquée « par liaison ».
  const bound = network.locator('[data-bound]');
  await expect(bound).toHaveCount(1);
  await expect(bound.getByRole('link', { name: 'referentiel-pg' })).toBeVisible();
  await expect(bound).toContainText('par liaison');
  await expect(network).not.toContainText('cnx_');

  await expect(summary.getByTestId('job-option-dockerImage')).toContainText('Image fournie par graal (dlt)');

  // Courbe des mesures : celles que le run déclare (dlt.*) avant celles de la plateforme (run.*).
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
  // Un seul run a déclaré la mesure : un point, et un repère visible (plus une ligne plate sans rien).
  await expect(curve.getByTestId('run-metric-marker')).toHaveCount(1);
  await expect(curve).toContainText('26');

  await shoot(page, 'job-run-retours-resume');
  expect(errors).toEqual([]);
});

test('2 — Définition : les connexions réseau se choisissent par leur nom, et partent en JSON Patch', async ({
  page,
}) => {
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
  await shoot(page, 'job-run-retours-definition');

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

test('3 — Runs d’un job : nom du run, sinon identifiant court, toujours un lien ; jamais « #— »', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, JOB);
  await page.getByTestId('tab-runs').click();
  const runs = page.getByTestId('job-runs');
  await expect(runs.getByRole('link', { name: 'c360-extract-contrats-x7k2p' })).toHaveAttribute(
    'href',
    `${JOB}/runs/${RUN_OK}`,
  );
  const short = runs.getByRole('link', { name: 'c41e9b07', exact: true });
  await expect(short).toHaveAttribute('href', `${JOB}/runs/${RUN_KO}`);
  await expect(short.locator('[data-run-label="id"]')).toHaveClass(/font-mono/u);
  await expect(runs).not.toContainText('#—');
  await shoot(page, 'job-run-retours-runs');

  // Liste des jobs : le dernier run, sans numéro, ne montre pas « #0 ».
  await page.goto(`${PROJECT}/jobs`);
  await expect(page.getByTestId('last-run-link-job_dlt1')).toBeVisible();
  await expect(page.getByTestId('last-run-link-job_dlt1')).not.toContainText('#');
  expect(errors).toEqual([]);
});

test('4 — Métriques d’un run : barres par table et par phase, tuiles pour les scalaires, tableau dessous', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${JOB}/runs/${RUN_OK}`);
  await expect(page.getByRole('heading', { name: 'Run c360-extract-contrats-x7k2p' })).toBeVisible();
  await page.getByTestId('tab-measures').click();

  const rows = page.getByTestId('run-measure-chart-dlt.rows_loaded');
  await expect(rows).toContainText('dlt.rows_loaded par table');
  await expect(rows).toContainText('pipeline=contrats');
  // Triées de la plus grande à la plus petite, valeur en texte.
  await expect(rows.getByTestId('run-measure-bar')).toHaveText([
    /^contrats.*18\s?432 lignes$/u,
    /^avenants.*6\s?120 lignes$/u,
    /^clients.*2\s?304 lignes$/u,
    /^_dlt_loads.*1 lignes$/u,
  ]);
  await expect(page.getByTestId('run-measure-chart-dlt.phase_seconds')).toContainText(
    'dlt.phase_seconds par phase',
  );
  await expect(page.getByTestId('run-measure-tile-dlt.load_packages')).toContainText('1 nombre');
  await expect(page.getByTestId('run-measure-tile-run.duration_seconds')).toContainText('95 secondes');
  // Le tableau reste la vue complète.
  await expect(page.getByTestId('run-measures')).toContainText('table=avenants');
  await shoot(page, 'job-run-retours-metriques');
  expect(errors).toEqual([]);
});

test('5 — Rapport d’un run en échec sans rapport : l’état vide renvoie aux Logs', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${JOB}/runs/${RUN_KO}`);
  await expect(page.getByRole('heading', { name: 'Run c41e9b07' })).toBeVisible();
  await page.getByTestId('tab-report').click();
  await expect(page.getByTestId('resource-state-empty')).toContainText('la cause est dans son journal');
  await shoot(page, 'job-run-retours-rapport-echec');
  await page.getByTestId('run-report-show-logs').click();
  await expect(page).toHaveURL(/tab=logs/u);
  await expect(page.getByTestId('tab-logs')).toHaveAttribute('aria-selected', 'true');
  expect(errors).toEqual([]);
});
