// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of lot **L07 — connectors and data** (console): a project's connections (list,
 * creation with a secret created and bound, test, pinning of the SFTP fingerprint, exploration), catalog
 * search and quality badge, lineage (datasets, graph, column lineage), Quality and Lineage tabs
 * of a run, preview of a step of a low-code job. Everything goes through MSW.
 *
 * Definition of done: every route renders **without a single console error**, and leaves an
 * `l07-*.png` capture in `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const CONNECTIONS = `${PROJECT}/connections`;
const LOWCODE_JOB = `${PROJECT}/jobs/job_2e44`;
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

/** Sign-in (mock mode local provider); a target with a query is opened AFTERWARDS. */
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

async function choose(page: Page, field: string, option: string) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option, exact: true }).click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('navigation', () => {
  test('Connections (under the project) and Lineage (tenant) are routed entries', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog`);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Lignage' })).toHaveAttribute('href', `/${TENANT}/lineage`);
    // Outside a project, the sidebar does not list the project entries ("Project" block, 2026-11-04):
    // the ⌘K palette keeps them, and "Data connections" reopens the last project there.
    await expect(nav.getByRole('link', { name: 'Connexions de données' })).toHaveCount(0);
    await page.keyboard.press('Control+k');
    await page.getByRole('dialog').getByTestId('palette-nav-connections').click();
    await page.waitForURL(
      (url) => url.pathname.endsWith('/connections') && url.pathname.includes('/projects/'),
    );
    await expect(page.getByTestId('connections-list')).toBeVisible();
    await nav.getByRole('link', { name: 'Lignage' }).click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/lineage`);
    await expect(page.getByTestId('lineage-datasets')).toBeVisible();
    expect(errors).toEqual([]);
  });
});

test.describe('connections', () => {
  test('list of the project’s connections', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, CONNECTIONS);
    const list = page.getByTestId('connections-list');
    await expect(list.getByRole('link', { name: 'pg-conso', exact: true })).toBeVisible();
    await expect(list.getByRole('link', { name: 'sftp-meteo', exact: true })).toBeVisible();
    await expect(list.getByText('pg-conso.energie-demo.internal:5432')).toBeVisible();
    await shoot(page, 'l07-connections');
    expect(errors).toEqual([]);
  });

  test('create a PostgreSQL connection and its secret, bound to the project and the destination', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/new`);
    await page.locator('#field-name').fill('pg-reseau');
    await page.locator('#field-host').fill('pg-reseau.energie-demo.internal');
    await page.locator('#field-database').fill('reseau');
    await page.locator('#field-username').fill('reader');
    await choose(page, 'sslMode', 'Chiffré et vérifié');
    // A project secret bound to ANOTHER destination is refused before sending.
    await choose(page, 'secretId', 'PG_CONSO_READER — pg-conso.energie-demo.internal:5432');
    await page.getByTestId('connection-form-submit').click();
    await expect(page.locator('#field-secretId')).toHaveAttribute('aria-invalid', 'true');
    // Create it here: it goes with the project and `lowcode-host` labels.
    await choose(page, 'secretMode', 'Créer le secret ici');
    await page.locator('#field-secretName').fill('PG_RESEAU_PASSWORD');
    await page.locator('#field-secretValue').fill('e2e-test-value');
    await shoot(page, 'l07-connection-new');
    await page.getByTestId('connection-form-submit').click();
    await page.waitForURL((url) => /\/connections\/cnx_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('connection-summary')).toContainText(
      'pg-reseau.energie-demo.internal:5432',
    );
    // The secret is named and linked to its page (`EntityRef`), no longer shown by its id.
    await expect(page.getByTestId('connection-summary')).toContainText('PG_RESEAU_PASSWORD');
    await expect(page.getByTestId('connection-summary').locator('[data-reference="secret"]')).toHaveAttribute(
      'href',
      `/${TENANT}/secrets/sec_pg_reseau_password`,
    );
    expect(errors).toEqual([]);
  });

  test('create a Hive 4.x metastore: the version goes to the contract and is read back', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/new`);
    await page.locator('#field-name').fill('hms-lac');
    await choose(page, 'type', 'Métastore Hive');
    await page.locator('#field-host').fill('hms.energie-demo.internal');
    await choose(page, 'hiveVersion', 'Hive 4.x');
    await shoot(page, 'l07-connection-hive4');
    await page.getByTestId('connection-form-submit').click();
    await page.waitForURL((url) => /\/connections\/cnx_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('connection-hive-version')).toHaveText('Hive 4.x');
    expect(errors).toEqual([]);
  });

  test('test an SFTP without a fingerprint, then pin it', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/cnx_sftp_meteo?tab=test`);
    await page.getByTestId('connection-test-run').click();
    await expect(page.getByTestId('connection-host-key-observed')).toContainText('SHA256:');
    await expect(page.getByTestId('connection-test-result')).toContainText('Injoignable');
    await shoot(page, 'l07-connection-test-sftp');
    await page.getByTestId('connection-host-key-pin').click();
    await expect(page.getByTestId('connection-host-key-observed')).toHaveCount(0);
    await page.getByTestId('connection-test-run').click();
    await expect(page.getByTestId('connection-test-result')).toContainText('Joignable');
    await expect(page.getByTestId('connection-test-result')).toContainText('OpenSSH');
    expect(errors).toEqual([]);
  });

  test('explore a database: tables, then columns and first rows', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/cnx_pg_conso?tab=explore`);
    const objects = page.getByTestId('connection-objects');
    await expect(objects.getByText('public.v_conso_monthly')).toBeVisible();
    await objects.getByText('public.consommation_hourly').click();
    await expect(page.getByTestId('connection-schema')).toContainText('consommation_mw');
    await expect(page.getByTestId('connection-preview')).toContainText('Consolidated');
    await expect(page.getByTestId('connection-preview-meta')).toContainText('50 lignes');
    await shoot(page, 'l07-connection-explorer-table');
    expect(errors).toEqual([]);
  });

  test('explore an SFTP: folder, then CSV file', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/cnx_sftp_meteo?tab=explore`);
    await page.getByTestId('connection-objects').getByText('normales/').click();
    await page.getByTestId('connection-objects').getByText('normales_1991_2020.csv').click();
    await expect(page.getByTestId('connection-object')).toContainText('Format : csv');
    await expect(page.getByTestId('connection-preview')).toContainText('PARIS-MONTSOURIS');
    await shoot(page, 'l07-connection-explorer-file');
    await page.getByTestId('connection-explore-up').click();
    await expect(page.getByTestId('connection-objects')).toContainText('stations.json');
    expect(errors).toEqual([]);
  });
});

test.describe('catalog and lineage', () => {
  test('search the catalog, open the lineage table, view its graph', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog`);
    await page.getByTestId('catalog-search-input').fill('tmoy');
    await page.getByTestId('catalog-search-submit').click();
    const results = page.getByTestId('catalog-search-results');
    await expect(results.getByText('curated/conso_temperature')).toBeVisible();
    await expect(results.locator('[data-quality="warning"]')).toBeVisible();
    await shoot(page, 'l07-catalog-search');
    await results.getByText('curated/conso_temperature').click();
    await expect(page.getByTestId('catalog-quality')).toContainText('Avertissement');
    await page.getByTestId('catalog-view-lineage').click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/lineage/graph`);
    await expect(page.getByTestId('lineage-graph')).toBeVisible();
    expect(errors).toEqual([]);
  });

  test('lineage: datasets, graph and column lineage', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/lineage`);
    const datasets = page.getByTestId('lineage-datasets');
    await expect(datasets.getByText('raw/eco2mix')).toBeVisible();
    await shoot(page, 'l07-lineage');
    await datasets.getByText('curated/conso_temperature').click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/lineage/graph`);
    await expect(page.getByTestId('lineage-node-job')).toHaveCount(1);
    await expect(page.getByTestId('lineage-node-dataset')).toHaveCount(4);
    await expect(page.getByTestId('lineage-graph-count')).toContainText('Jeux : 4 · jobs : 1');
    await expect(page.getByTestId('lineage-columns')).toContainText('AGGREGATION avg');
    await shoot(page, 'l07-lineage-graph');
    expect(errors).toEqual([]);
  });
});

test.describe('run and low-code job', () => {
  test('run: Quality (failures first) and Lineage tabs', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${LOWCODE_JOB}/runs/run_2e44_842?tab=quality`);
    await expect(page.getByTestId('run-quality-summary')).toContainText('1 contrôle en échec sur 4');
    await expect(page.getByTestId('run-quality-checks').locator('tbody tr').first()).toContainText('between');
    await shoot(page, 'l07-run-quality');
    await page.getByTestId('tab-lineage').click();
    await expect(page.getByTestId('run-lineage-inputs')).toContainText('raw/eco2mix');
    await expect(page.getByTestId('run-lineage-outputs')).toContainText('curated/conso_temperature');
    await shoot(page, 'l07-run-lineage');
    expect(errors).toEqual([]);
  });

  test('low-code job: preview of a step, followed up to the table', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${LOWCODE_JOB}?tab=preview`);
    await choose(page, 'task', 'agregat — aggregation');
    await page.getByTestId('job-preview-form-submit').click();
    await expect(page.getByTestId('job-preview-status')).toBeVisible();
    await expect(page.getByTestId('job-preview-result')).toContainText('consommation_mw', {
      timeout: 15_000,
    });
    await expect(page.getByTestId('job-preview-status').locator('[data-status="succeeded"]')).toBeVisible();
    await shoot(page, 'l07-job-preview');
    expect(errors).toEqual([]);
  });
});
