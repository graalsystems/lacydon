// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Locator, type Page } from '@playwright/test';

/**
 * ADR 0109 (2026-11-05) — un job LIE les connexions de son projet (`options.connection_bindings`), et la
 * console le montre enfin :
 *   1. Résumé d'un job : chaque liaison par le NOM de sa connexion (lien), son rôle, son préfixe et les
 *      variables du run ; Définition : le champ « Connexions liées », refus avant l'envoi, JSON Patch ;
 *   2. l'assistant : le même champ à l'étape Options, la liaison part dans le POST ;
 *   3. la page d'une connexion : « Utilisée par », les jobs qui la lient (une requête : la liste des jobs) ;
 *   4. le graphe d'un workflow : les connexions des jobs autour de leurs étapes, en lecture seule, hors de
 *      la définition envoyée.
 * Mock : `job_4b91` (sources pg-conso, api-odre) et `job_9c13` (destinations s3-energie, referentiel-pg),
 * étapes du workflow `wf_conso_hebdo`. Captures `connexions-liees-*.png` ; aucune erreur de console.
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

/** Les corps JSON des requêtes `method` vers une adresse qui contient `fragment`, dans l'ordre. */
function watchBodies(page: Page, method: string, fragment: RegExp) {
  const bodies: unknown[] = [];
  page.on('request', (request) => {
    if (request.method() === method && fragment.test(new URL(request.url()).pathname))
      bodies.push(JSON.parse(request.postData() ?? 'null'));
  });
  return bodies;
}

/** Les GET vers l'API, chemin seul. */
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

test('1 — job : liaisons lues au Résumé par leur nom, éditées en Définition (refus avant envoi, JSON Patch)', async ({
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
  // La convention dlt : « __ » dans le préfixe, le DSN sous DESTINATION__POSTGRES__CREDENTIALS.
  await expect(dwh).toContainText('DESTINATION__POSTGRES__CREDENTIALS');
  await expect(dwh).toContainText('Secret du run');
  // Plus de liste d'identifiants en JSON.
  await expect(page.getByTestId('job-option-raw-connection_bindings')).toHaveCount(0);
  await expect(bindings).not.toContainText('cnx_');
  await bindings.scrollIntoViewIfNeeded();
  await shoot(page, 'connexions-liees-job-resume');

  await page.getByTestId('tab-definition').click();
  const form = page.getByTestId('job-definition-form');
  const field = form.getByTestId('rows-connectionBindings');
  await expect(
    field.locator('[data-testid^="rows-connectionBindings-"][data-testid$="-remove"]'),
  ).toHaveCount(2);
  await expect(field.getByRole('combobox', { name: 'Connexion, ligne 1' })).toContainText('s3-energie');

  // Une troisième liaison : un préfixe réservé est refusé AVANT l'envoi, aucune requête.
  await field.getByTestId('rows-connectionBindings-add').click();
  await choose(field, page, 'Connexion, ligne 3', /^pg-conso/u);
  await field.getByLabel('Préfixe, ligne 3').fill('AWS_PG');
  await page.getByTestId('job-definition-form-submit').click();
  await expect(form.locator('#field-connectionBindings-error')).toContainText(
    'Liaison 3 : le préfixe AWS_PG est réservé',
  );
  expect(patches).toHaveLength(0);
  // Un préfixe qui prolonge LAKE est refusé lui aussi.
  await field.getByLabel('Préfixe, ligne 3').fill('LAKE_PG');
  await page.getByTestId('job-definition-form-submit').click();
  await expect(form.locator('#field-connectionBindings-error')).toContainText('LAKE');
  expect(patches).toHaveLength(0);
  await field.getByLabel('Préfixe, ligne 3').fill('SOURCE_PG');
  await choose(field, page, 'Rôle, ligne 3', 'Source');
  await shoot(page, 'connexions-liees-job-definition');

  await page.getByTestId('job-definition-form-submit').click();
  await expect.poll(() => patches.length).toBe(1);
  // Une opération sur les liaisons ; le reste des options ne bouge pas. La seconde est un comportement
  // existant de l'onglet : un job planifié sans infrastructure reçoit la seule utilisable.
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

test('2 — assistant : une connexion liée à l’étape Options, envoyée dans le POST', async ({ page }) => {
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
  // Seules les connexions LIABLES sont proposées : bases, http, s3 (pas sftp, pas hdfs).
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
  await shoot(page, 'connexions-liees-assistant');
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

test('3 — connexion : « Utilisée par », les jobs qui la lient, une seule requête de liste', async ({
  page,
}) => {
  const errors = watchConsole(page);
  const reads = watchReads(page);
  await signIn(page, `${PROJECT}/connections/cnx_pg_conso`);
  const usedBy = page.getByTestId('connection-used-by');
  const row = usedBy.locator('tbody tr').filter({ hasText: 'temperatures-regionales' });
  await expect(row).toContainText('Source');
  await expect(row).toContainText('SOURCE_PG');
  await expect(usedBy.locator('tbody tr')).toHaveCount(1);
  await usedBy.scrollIntoViewIfNeeded();
  await shoot(page, 'connexions-liees-utilisee-par');
  // Aucun N+1 : la liste des jobs du projet autant de fois que le détail de la connexion elle-même (en
  // maquette, chaque lecture est vue deux fois — StrictMode et service worker MSW, mesuré le 2026-11-05),
  // et aucun détail de job.
  const count = (path: string) => reads.filter((read) => read === path).length;
  expect(count('/api/v1/projects/prj_conso/connections/cnx_pg_conso')).toBeGreaterThan(0);
  expect(count('/api/v1/projects/prj_conso/jobs')).toBe(
    count('/api/v1/projects/prj_conso/connections/cnx_pg_conso'),
  );
  expect(reads.filter((path) => /^\/api\/v1\/jobs\/[^/]+$/u.test(path))).toEqual([]);
  await row.getByRole('link', { name: 'temperatures-regionales' }).click();
  await page.waitForURL((url) => url.pathname === `${PROJECT}/jobs/job_4b91`);

  // Le bucket, lié en destination par l'export.
  await page.goto(`${PROJECT}/connections/cnx_s3_energie`);
  const lake = page.getByTestId('connection-used-by').locator('tbody tr');
  await expect(lake).toHaveCount(1);
  await expect(lake).toContainText('export-parquet-curated');
  await expect(lake).toContainText('Destination');
  // Une connexion que personne ne lie : l'état vide du pattern.
  await page.goto(`${PROJECT}/connections/cnx_sftp_meteo`);
  await expect(page.getByTestId('connection-used-by')).toContainText(
    'Aucun job du projet ne lie cette connexion.',
  );
  expect(errors).toEqual([]);
});

test('4 — graphe d’un workflow : connexions liées en pastilles sur les cartes job, en lecture seule, hors définition', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_hebdo`);
  // Refonte du 2026-11-08 : plus aucun nœud de connexion ; les entrées et sorties sont des pastilles.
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
  // Deux pastilles sur la rangée : libellé coupé AU MILIEU (la fin distingue), nom entier dans le nom accessible.
  const referentiel = exportStep.getByTestId('io-pill-destination-cnx_pg_referentiel');
  await expect(referentiel).toHaveText('referen…pg');
  await expect(referentiel).toHaveAttribute('aria-label', /^referentiel-pg,/);
  // Le flux de contrôle seul : deux liens (start → consolidation → export).
  await expect(page.locator('.react-flow__edge')).toHaveCount(2);
  await shoot(page, 'connexions-liees-graphe-resume');

  // L'éditeur : les mêmes pastilles ; la définition (JSON) n'en porte aucune.
  await page.getByTestId('workflow-edit-graph').click();
  await page.waitForURL((url) => url.pathname.endsWith('/workflows/wf_conso_hebdo/editor'));
  await expect(page.locator('.react-flow__node-step')).toHaveCount(3);
  await expect(page.locator('.react-flow__node-connection')).toHaveCount(0);
  await expect(page.locator('.react-flow__edge')).toHaveCount(2);
  await expect(
    page.getByTestId('step-node-export').getByTestId('io-pill-destination-cnx_s3_energie'),
  ).toBeVisible();
  // La pastille s'ouvre dans un nouvel onglet : l'éditeur ne perd rien de ce qui n'est pas enregistré.
  await expect(
    page.getByTestId('step-node-export').getByTestId('io-pill-destination-cnx_s3_energie'),
  ).toHaveAttribute('target', '_blank');
  await expect(page.getByTestId('workflow-settings-panel')).toBeVisible();
  await shoot(page, 'connexions-liees-graphe-editeur');
  await page.getByTestId('workflow-editor-tab-json').click();
  const json = page.getByTestId('workflow-editor-json').locator('textarea');
  await expect(json).toHaveValue(/"ref": "job_9c13"/u);
  await expect(json).not.toHaveValue(/cnx_|SOURCE_PG|connection_bindings/u);
  expect(errors).toEqual([]);
});
