// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot **L07 — connecteurs et données** (console) : connexions d'un projet (liste,
 * création avec un secret créé et lié, test, épinglage de l'empreinte SFTP, exploration), recherche
 * du catalogue et badge qualité, lignage (jeux, graphe, lignage colonne), onglets Qualité et Lignage
 * d'un run, aperçu d'une étape d'un job low-code. Tout passe par MSW.
 *
 * Definition of done : chaque route se rend **sans une seule erreur de console**, et laisse une
 * capture `l07-*.png` dans `docs/design/routes/`.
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

/** Connexion (fournisseur local du mode mock) ; une cible avec query est ouverte APRÈS. */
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
  test('Connexions (sous le projet) et Lignage (locataire) sont des entrées routées', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog`);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Lignage' })).toHaveAttribute('href', `/${TENANT}/lineage`);
    // Hors projet, la barre latérale ne liste pas les entrées du projet (bloc « Projet », 2026-11-04) :
    // la palette ⌘K les garde, et « Connexions de données » y rouvre le dernier projet.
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

test.describe('connexions', () => {
  test('liste des connexions du projet', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, CONNECTIONS);
    const list = page.getByTestId('connections-list');
    await expect(list.getByRole('link', { name: 'pg-conso', exact: true })).toBeVisible();
    await expect(list.getByRole('link', { name: 'sftp-meteo', exact: true })).toBeVisible();
    await expect(list.getByText('pg-conso.energie-demo.internal:5432')).toBeVisible();
    await shoot(page, 'l07-connexions');
    expect(errors).toEqual([]);
  });

  test('créer une connexion PostgreSQL et son secret, lié au projet et à la destination', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/new`);
    await page.locator('#field-name').fill('pg-reseau');
    await page.locator('#field-host').fill('pg-reseau.energie-demo.internal');
    await page.locator('#field-database').fill('reseau');
    await page.locator('#field-username').fill('lecteur');
    await choose(page, 'sslMode', 'Chiffré et vérifié');
    // Un secret du projet lié à une AUTRE destination est refusé avant l'envoi.
    await choose(page, 'secretId', 'PG_CONSO_LECTEUR — pg-conso.energie-demo.internal:5432');
    await page.getByTestId('connection-form-submit').click();
    await expect(page.locator('#field-secretId')).toHaveAttribute('aria-invalid', 'true');
    // Le créer ici : il part avec les labels du projet et de `lowcode-host`.
    await choose(page, 'secretMode', 'Créer le secret ici');
    await page.locator('#field-secretName').fill('PG_RESEAU_PASSWORD');
    await page.locator('#field-secretValue').fill('valeur-de-test-e2e');
    await shoot(page, 'l07-connexion-nouvelle');
    await page.getByTestId('connection-form-submit').click();
    await page.waitForURL((url) => /\/connections\/cnx_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('connection-summary')).toContainText(
      'pg-reseau.energie-demo.internal:5432',
    );
    // Le secret est nommé et lié à sa page (`EntityRef`), plus affiché par son identifiant.
    await expect(page.getByTestId('connection-summary')).toContainText('PG_RESEAU_PASSWORD');
    await expect(page.getByTestId('connection-summary').locator('[data-reference="secret"]')).toHaveAttribute(
      'href',
      `/${TENANT}/secrets/sec_pg_reseau_password`,
    );
    expect(errors).toEqual([]);
  });

  test('créer un métastore Hive 4.x : la version part au contrat et se relit', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/new`);
    await page.locator('#field-name').fill('hms-lac');
    await choose(page, 'type', 'Métastore Hive');
    await page.locator('#field-host').fill('hms.energie-demo.internal');
    await choose(page, 'hiveVersion', 'Hive 4.x');
    await shoot(page, 'l07-connexion-hive4');
    await page.getByTestId('connection-form-submit').click();
    await page.waitForURL((url) => /\/connections\/cnx_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('connection-hive-version')).toHaveText('Hive 4.x');
    expect(errors).toEqual([]);
  });

  test('tester un SFTP sans empreinte, puis l’épingler', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/cnx_sftp_meteo?tab=test`);
    await page.getByTestId('connection-test-run').click();
    await expect(page.getByTestId('connection-host-key-observed')).toContainText('SHA256:');
    await expect(page.getByTestId('connection-test-result')).toContainText('Injoignable');
    await shoot(page, 'l07-connexion-test-sftp');
    await page.getByTestId('connection-host-key-pin').click();
    await expect(page.getByTestId('connection-host-key-observed')).toHaveCount(0);
    await page.getByTestId('connection-test-run').click();
    await expect(page.getByTestId('connection-test-result')).toContainText('Joignable');
    await expect(page.getByTestId('connection-test-result')).toContainText('OpenSSH');
    expect(errors).toEqual([]);
  });

  test('explorer une base : tables, puis colonnes et premières lignes', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/cnx_pg_conso?tab=explore`);
    const objects = page.getByTestId('connection-objects');
    await expect(objects.getByText('public.v_conso_mensuelle')).toBeVisible();
    await objects.getByText('public.consommation_horaire').click();
    await expect(page.getByTestId('connection-schema')).toContainText('consommation_mw');
    await expect(page.getByTestId('connection-preview')).toContainText('Consolidées');
    await expect(page.getByTestId('connection-preview-meta')).toContainText('50 lignes');
    await shoot(page, 'l07-connexion-explorer-table');
    expect(errors).toEqual([]);
  });

  test('explorer un SFTP : dossier, puis fichier CSV', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/cnx_sftp_meteo?tab=explore`);
    await page.getByTestId('connection-objects').getByText('normales/').click();
    await page.getByTestId('connection-objects').getByText('normales_1991_2020.csv').click();
    await expect(page.getByTestId('connection-object')).toContainText('Format : csv');
    await expect(page.getByTestId('connection-preview')).toContainText('PARIS-MONTSOURIS');
    await shoot(page, 'l07-connexion-explorer-fichier');
    await page.getByTestId('connection-explore-up').click();
    await expect(page.getByTestId('connection-objects')).toContainText('stations.json');
    expect(errors).toEqual([]);
  });
});

test.describe('catalogue et lignage', () => {
  test('rechercher dans le catalogue, ouvrir la table du lignage, voir son graphe', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/catalog`);
    await page.getByTestId('catalog-search-input').fill('tmoy');
    await page.getByTestId('catalog-search-submit').click();
    const results = page.getByTestId('catalog-search-results');
    await expect(results.getByText('curated/conso_temperature')).toBeVisible();
    await expect(results.locator('[data-quality="warning"]')).toBeVisible();
    await shoot(page, 'l07-catalogue-recherche');
    await results.getByText('curated/conso_temperature').click();
    await expect(page.getByTestId('catalog-quality')).toContainText('Avertissement');
    await page.getByTestId('catalog-view-lineage').click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/lineage/graph`);
    await expect(page.getByTestId('lineage-graph')).toBeVisible();
    expect(errors).toEqual([]);
  });

  test('lignage : jeux, graphe et lignage colonne', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/lineage`);
    const datasets = page.getByTestId('lineage-datasets');
    await expect(datasets.getByText('raw/eco2mix')).toBeVisible();
    await shoot(page, 'l07-lignage');
    await datasets.getByText('curated/conso_temperature').click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/lineage/graph`);
    await expect(page.getByTestId('lineage-node-job')).toHaveCount(1);
    await expect(page.getByTestId('lineage-node-dataset')).toHaveCount(4);
    await expect(page.getByTestId('lineage-graph-count')).toContainText('Jeux : 4 · jobs : 1');
    await expect(page.getByTestId('lineage-columns')).toContainText('AGGREGATION avg');
    await shoot(page, 'l07-lignage-graphe');
    expect(errors).toEqual([]);
  });
});

test.describe('run et job low-code', () => {
  test('run : onglets Qualité (échecs en tête) et Lignage', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${LOWCODE_JOB}/runs/run_2e44_842?tab=quality`);
    await expect(page.getByTestId('run-quality-summary')).toContainText('1 contrôle en échec sur 4');
    await expect(page.getByTestId('run-quality-checks').locator('tbody tr').first()).toContainText('between');
    await shoot(page, 'l07-run-qualite');
    await page.getByTestId('tab-lineage').click();
    await expect(page.getByTestId('run-lineage-inputs')).toContainText('raw/eco2mix');
    await expect(page.getByTestId('run-lineage-outputs')).toContainText('curated/conso_temperature');
    await shoot(page, 'l07-run-lignage');
    expect(errors).toEqual([]);
  });

  test('job low-code : aperçu d’une étape, suivi jusqu’au tableau', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${LOWCODE_JOB}?tab=preview`);
    await choose(page, 'task', 'agregat — aggregation');
    await page.getByTestId('job-preview-form-submit').click();
    await expect(page.getByTestId('job-preview-status')).toBeVisible();
    await expect(page.getByTestId('job-preview-result')).toContainText('consommation_mw', {
      timeout: 15_000,
    });
    await expect(page.getByTestId('job-preview-status').locator('[data-status="succeeded"]')).toBeVisible();
    await shoot(page, 'l07-job-apercu');
    expect(errors).toEqual([]);
  });
});
