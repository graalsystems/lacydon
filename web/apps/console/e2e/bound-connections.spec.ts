// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * ADR 0109 (2026-11-05) — a job BINDS the connections of its project (`options.connection_bindings`), and the
 * console finally shows it:
 *   1. Summary of a job: each binding by the NAME of its connection (link), its role, its prefix and the
 *      run variables; Definition: the "Bound connections" field, refusal before sending, JSON Patch;
 *   2. the wizard: the same field at the Options step, the binding goes out in the POST;
 *   3. a connection’s page: "Used by", the jobs that bind it (one request: the job list);
 *   4. a workflow graph: the connections of the jobs around their steps, read-only, outside
 *      the definition sent.
 * Mock: `job_4b91` (sources pg-conso, api-odre) and `job_9c13` (destinations s3-energie, referentiel-pg),
 * steps of the workflow `wf_conso_hebdo`. Screenshots `connections-liees-*.png`; no console error.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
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

/** The JSON bodies of the `method` requests to an address that contains `fragment`, in order. */
function watchBodies(page: Page, method: string, fragment: RegExp) {
  const bodies: unknown[] = [];
  page.on('request', (request) => {
    if (request.method() === method && fragment.test(new URL(request.url()).pathname))
      bodies.push(JSON.parse(request.postData() ?? 'null'));
  });
  return bodies;
}

/** The GETs to the API, path only. */
function watchReads(page: Page) {
  const reads: string[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (request.method() === 'GET' && url.pathname.startsWith('/api/v1/')) reads.push(url.pathname);
  });
  return reads;
}

async function choose(scope: Locator, page: Page, label: string, option: string | RegExp) {
  await scope.getByRole('combobox', { name: label }).click();
  await page.getByRole('option', { name: option }).first().click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('1 — job: bindings read in the Summary by name, edited in Definition (refusal before sending, JSON Patch)', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const patches = watchBodies(page, 'PATCH', /\/jobs\/job_9c13$/u);
  await signIn(page, `${PROJECT}/jobs/job_9c13`);
  await expect(page.getByRole('heading', { name: 'export-parquet-curated' })).toBeVisible();

  const bindings = page.getByTestId('job-bindings');
  const lake = bindings.getByTestId('job-binding-LAKE');
  await expect(lake.getByRole('link', { name: 's3-energie' })).toHaveAttribute(
    'href',
    `${PROJECT}/connections/cnx_s3_energie`,
  );
  await expect(lake).toContainText('Destination');
  await expect(lake).toContainText('LAKE_SECRET_ACCESS_KEY');
  const dwh = bindings.getByTestId('job-binding-DESTINATION__POSTGRES');
  await expect(dwh.getByRole('link', { name: 'referentiel-pg' })).toBeVisible();
  // The dlt convention: "__" in the prefix, the DSN under DESTINATION__POSTGRES__CREDENTIALS.
  await expect(dwh).toContainText('DESTINATION__POSTGRES__CREDENTIALS');
  await expect(dwh).toContainText('Secret du run');
  // No more list of identifiers in JSON.
  await expect(page.getByTestId('job-option-raw-connection_bindings')).toHaveCount(0);
  await expect(bindings).not.toContainText('cnx_');
  await bindings.scrollIntoViewIfNeeded();
  await shoot(page, 'connections-bound-job-summary');

  await page.getByTestId('tab-definition').click();
  const form = page.getByTestId('job-definition-form');
  const field = form.getByTestId('rows-connectionBindings');
  await expect(
    field.locator('[data-testid^="rows-connectionBindings-"][data-testid$="-remove"]'),
  ).toHaveCount(2);
  await expect(field.getByRole('combobox', { name: 'Connexion, ligne 1' })).toContainText('s3-energie');

  // A third binding: a reserved prefix is refused BEFORE sending, no request.
  await field.getByTestId('rows-connectionBindings-add').click();
  await choose(field, page, 'Connexion, ligne 3', /^pg-conso/u);
  await field.getByLabel('Préfixe, ligne 3').fill('AWS_PG');
  await page.getByTestId('job-definition-form-submit').click();
  await expect(form.locator('#field-connectionBindings-error')).toContainText(
    'Liaison 3 : le préfixe AWS_PG est réservé',
  );
  expect(patches).toHaveLength(0);
  // A prefix that extends LAKE is refused too.
  await field.getByLabel('Préfixe, ligne 3').fill('LAKE_PG');
  await page.getByTestId('job-definition-form-submit').click();
  await expect(form.locator('#field-connectionBindings-error')).toContainText('LAKE');
  expect(patches).toHaveLength(0);
  await field.getByLabel('Préfixe, ligne 3').fill('SOURCE_PG');
  await choose(field, page, 'Rôle, ligne 3', 'Source');
  await shoot(page, 'connections-bound-job-definition');

  await page.getByTestId('job-definition-form-submit').click();
  await expect.poll(() => patches.length).toBe(1);
  // One operation on the bindings; the rest of the options does not move. The second is an existing
  // behavior of the tab: a scheduled job without infrastructure receives the only usable one.
  expect(patches[0]).toEqual([
    {
      op: 'replace',
      path: '/options/connection_bindings',
      value: [
        { connection_id: 'cnx_s3_energie', role: 'destination', prefix: 'LAKE' },
        { connection_id: 'cnx_pg_referentiel', role: 'destination', prefix: 'DESTINATION__POSTGRES' },
        { connection_id: 'cnx_pg_conso', role: 'source', prefix: 'SOURCE_PG' },
      ],
    },
    { op: 'add', path: '/schedule/infrastructure_id', value: 'inf_graal_run' },
  ]);
  await expect(page.getByText('Job enregistré.')).toBeVisible();
  await page.getByTestId('tab-summary').click();
  await expect(
    page.getByTestId('job-binding-SOURCE_PG').getByRole('link', { name: 'pg-conso' }),
  ).toBeVisible();
  expect(errors).toEqual([]);
});

test('2 — wizard: a connection bound at the Options step, sent in the POST', async ({ page }) => {
  const errors = watchConsole(page);
  const posted = watchBodies(page, 'POST', /\/projects\/prj_conso\/jobs$/u);
  await signIn(page, `${PROJECT}/jobs/new`);
  const next = () => page.getByTestId('job-wizard-next').click();
  const step = (id: string) => expect(page.getByTestId('job-wizard')).toHaveAttribute('data-step', id);
  await next();
  await step('basics');
  await page.locator('#field-name').fill('ingestion-liee');
  await next();
  await step('options');
  await page.locator('#field-module').fill('ingest');
  const field = page.getByTestId('rows-connectionBindings');
  await field.getByTestId('rows-connectionBindings-add').click();
  // Only BINDABLE connections are offered: databases, http, s3 (not sftp, not hdfs).
  await field.getByRole('combobox', { name: 'Connexion, ligne 1' }).click();
  await expect(page.getByRole('option', { name: /sftp-meteo/u })).toHaveCount(0);
  await expect(page.getByRole('option', { name: /hdfs-lac/u })).toHaveCount(0);
  await page.getByRole('option', { name: /^api-odre/u }).click();
  await field.getByLabel('Préfixe, ligne 1').fill('odre');
  await next();
  await step('options');
  await expect(page.locator('#field-connectionBindings-error')).toContainText(
    'Liaison 1 : préfixe en majuscules',
  );
  await field.getByLabel('Préfixe, ligne 1').fill('ODRE');
  await shoot(page, 'connections-bound-assistant');
  await next();
  await step('schedule');
  await next();
  await step('advanced');
  await next();
  await step('review');
  await expect(page.getByTestId('job-review')).toContainText('api-odre (Source, ODRE)');
  await page.getByTestId('job-wizard-finish').click();
  await page.waitForURL(new RegExp(`${PROJECT}/jobs/job_[a-z0-9]+`, 'u'));
  await expect(page.getByRole('heading', { name: 'ingestion-liee' })).toBeVisible();
  expect(posted).toHaveLength(1);
  expect(posted[0]).toMatchObject({
    name: 'ingestion-liee',
    options: {
      type: 'python',
      module: 'ingest',
      connection_bindings: [{ connection_id: 'cnx_api_odre', role: 'source', prefix: 'ODRE' }],
    },
  });
  await expect(page.getByTestId('job-binding-ODRE').getByRole('link', { name: 'api-odre' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('3 — connection: “Used by”, the jobs that bind it, a single list request', async ({ page }) => {
  const errors = watchConsole(page);
  const reads = watchReads(page);
  await signIn(page, `${PROJECT}/connections/cnx_pg_conso`);
  const usedBy = page.getByTestId('connection-used-by');
  const row = usedBy.locator('tbody tr').filter({ hasText: 'regional-temperatures' });
  await expect(row).toContainText('Source');
  await expect(row).toContainText('SOURCE_PG');
  await expect(usedBy.locator('tbody tr')).toHaveCount(1);
  await usedBy.scrollIntoViewIfNeeded();
  await shoot(page, 'bound-connections-used-by');
  // No N+1: the project’s job list as many times as the connection detail itself (in
  // mock mode, each read is seen twice — StrictMode and MSW service worker, measured on 2026-11-05),
  // and no job detail.
  const count = (path: string) => reads.filter((read) => read === path).length;
  expect(count('/api/v1/projects/prj_conso/connections/cnx_pg_conso')).toBeGreaterThan(0);
  expect(count('/api/v1/projects/prj_conso/jobs')).toBe(
    count('/api/v1/projects/prj_conso/connections/cnx_pg_conso'),
  );
  expect(reads.filter((path) => /^\/api\/v1\/jobs\/[^/]+$/u.test(path))).toEqual([]);
  await row.getByRole('link', { name: 'regional-temperatures' }).click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/jobs/job_4b91`);

  // The bucket, bound as destination by the export.
  await page.goto(`${PROJECT}/connections/cnx_s3_energie`);
  const lake = page.getByTestId('connection-used-by').locator('tbody tr');
  await expect(lake).toHaveCount(1);
  await expect(lake).toContainText('export-parquet-curated');
  await expect(lake).toContainText('Destination');
  // A connection that nobody binds: the empty state of the pattern.
  await page.goto(`${PROJECT}/connections/cnx_sftp_meteo`);
  await expect(page.getByTestId('connection-used-by')).toContainText(
    'Aucun job du projet ne lie cette connexion.',
  );
  expect(errors).toEqual([]);
});

test('4 — workflow graph: bound connections as pills on job cards, read-only, outside the definition', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_hebdo`);
  // Redesign of 2026-11-08: no more connection node; inputs and outputs are chips.
  await expect(page.locator('.react-flow__node-connection')).toHaveCount(0);
  const consolidation = page.getByTestId('step-node-consolidation');
  const exportStep = page.getByTestId('step-node-export');
  await expect(consolidation.locator('[data-testid^="io-pill-source-"]')).toHaveCount(2);
  await expect(consolidation.getByTestId('io-pill-source-cnx_pg_conso')).toHaveAttribute(
    'href',
    `${PROJECT}/connections/cnx_pg_conso`,
  );
  await expect(consolidation.getByTestId('io-pill-source-cnx_pg_conso')).toContainText('pg-conso');
  await expect(exportStep.getByTestId('io-pill-destination-cnx_s3_energie')).toBeVisible();
  // Two chips on the row: label cut IN THE MIDDLE (the end distinguishes), full name in the accessible name.
  const referentiel = exportStep.getByTestId('io-pill-destination-cnx_pg_referentiel');
  await expect(referentiel).toHaveText('referen…pg');
  await expect(referentiel).toHaveAttribute('aria-label', /^referentiel-pg,/);
  // The control flow alone: two links (start → consolidation → export).
  await expect(page.locator('.react-flow__edge')).toHaveCount(2);
  await shoot(page, 'connections-bound-graph-summary');

  // The editor: the same chips; the definition (JSON) carries none.
  await page.getByTestId('workflow-edit-graph').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_hebdo/editor'));
  await expect(page.locator('.react-flow__node-step')).toHaveCount(3);
  await expect(page.locator('.react-flow__node-connection')).toHaveCount(0);
  await expect(page.locator('.react-flow__edge')).toHaveCount(2);
  await expect(
    page.getByTestId('step-node-export').getByTestId('io-pill-destination-cnx_s3_energie'),
  ).toBeVisible();
  // The chip opens in a new tab: the editor loses nothing of what is not saved.
  await expect(
    page.getByTestId('step-node-export').getByTestId('io-pill-destination-cnx_s3_energie'),
  ).toHaveAttribute('target', '_blank');
  await expect(page.getByTestId('workflow-settings-panel')).toBeVisible();
  await shoot(page, 'connections-bound-graph-editor');
  await page.getByTestId('workflow-editor-tab-json').click();
  const json = page.getByTestId('workflow-editor-json').locator('textarea');
  await expect(json).toHaveValue(/"ref": "job_9c13"/u);
  await expect(json).not.toHaveValue(/cnx_|SOURCE_PG|connection_bindings/u);
  expect(errors).toEqual([]);
});
