// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Retour de Vincent du 2026-11-06 : « les secrets ne sont pas rattachés aux projets ou aux jobs ». La liste
 * des secrets montre le PROJET (label `graal.systems/project` → nom + lien), la DESTINATION (labels
 * `lowcode-host`, `lowcode-api-host`) et « Utilisé par » (jobs dont `secrets` contient l'id, connexions dont
 * `secret_id` le vise), avec un filtre par projet ; le détail d'un secret dit la même chose.
 *
 * Lectures comptées : `GET /jobs` une fois, les connexions une fois par projet nommé, jamais `?data`, et
 * aucune valeur secrète affichée (règles de l'aire Accès). Captures `secrets-*.png`, clair et sombre.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
/** Toute valeur secrète de la graine est « valeur-factice-… » ; `enc:v1:` est la forme scellée. */
const LEAK = /valeur-factice|enc:v1:|\*{6,}/u;

function watchConsole(page: Page) {
  const errors: string[] = [];
  const resources: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (message.text().startsWith('Failed to load resource')) resources.push(message.text());
    else errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return { errors, resources };
}

function watchApi(page: Page) {
  const calls: string[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (url.pathname.startsWith('/api/v1/'))
      calls.push(`${request.method()} ${url.pathname.slice(7)}${url.search}`);
  });
  return calls;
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
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

async function setMode(page: Page, mode: 'dark' | 'light') {
  await page.evaluate((next) => {
    localStorage.setItem('graal.theme', JSON.stringify({ theme: 'graal', mode: next }));
  }, mode);
  await page.reload();
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

const row = (page: Page, name: string) =>
  page
    .getByTestId('secrets-list')
    .getByRole('row')
    .filter({ has: page.getByText(name, { exact: true }) });

const noLeak = async (page: Page) => expect(await page.locator('body').innerText()).not.toMatch(LEAK);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

for (const [mode, suffix] of [
  ['dark', 'sombre'],
  ['light', 'clair'],
] as const) {
  test(`liste : projet, destination, « utilisé par », filtre par projet (${suffix})`, async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/secrets`);
    await setMode(page, mode);
    const calls = watchApi(page);
    await page.reload();
    // 6 secrets : le secret client OAuth `API_ENTRA_SECRET` (ADR 0112) s'ajoute aux cinq d'avant.
    await expect(page.getByTestId('secrets-list-range')).toContainText('6');

    // Un secret de connexion : son projet (nom + lien), sa destination, la connexion qui le vise.
    const pg = row(page, 'PG_CONSO_LECTEUR');
    await expect(pg.getByRole('link', { name: 'conso-energie', exact: true })).toHaveAttribute(
      'href',
      `/${TENANT}/projects/prj_conso`,
    );
    await expect(pg).toContainText('pg-conso.energie-demo.internal:5432');
    await expect(
      pg.getByTestId('secret-used-by').getByRole('link', { name: 'pg-conso', exact: true }),
    ).toHaveAttribute('href', `/${TENANT}/projects/prj_conso/connections/cnx_pg_conso`);
    // Les labels de rattachement ne sont plus répétés dans les étiquettes brutes.
    await expect(pg).not.toContainText('graal.systems/project=');

    // Un secret sans projet, remis par un job (`Job.secrets`) : le job, par son nom, mène à sa page.
    const legacy = row(page, 'PG_CONSO_PASSWORD');
    await expect(legacy.getByTestId('secret-project')).toHaveText('—');
    await expect(
      legacy
        .getByTestId('secret-used-by')
        .getByRole('link', { name: 'temperatures-regionales', exact: true }),
    ).toHaveAttribute('href', `/${TENANT}/projects/prj_conso/jobs/job_4b91`);
    // Un secret que rien ne nomme le dit.
    await expect(row(page, 'EXPORT_S3_SECRET_KEY').getByTestId('secret-used-by')).toHaveText(
      'Aucun job ni connexion',
    );
    await noLeak(page);
    await shoot(page, `secrets-liste-${suffix}`);

    // Filtre par projet (en mémoire) : le projet, puis « sans projet ».
    await page.getByRole('combobox', { name: 'Projet' }).click();
    await page.getByRole('option', { name: 'conso-energie', exact: true }).click();
    await expect(page.getByTestId('secrets-list-range')).toContainText('3');
    await expect(row(page, 'PG_CONSO_PASSWORD')).toHaveCount(0);
    await shoot(page, `secrets-filtre-projet-${suffix}`);
    await page.getByRole('combobox', { name: 'Projet' }).click();
    await page.getByRole('option', { name: 'Sans projet', exact: true }).click();
    await expect(page.getByTestId('secrets-list-range')).toContainText('3');
    await expect(row(page, 'PG_CONSO_LECTEUR')).toHaveCount(0);

    // Une lecture par sorte : les jobs du locataire une fois, les connexions une fois par projet nommé.
    // Adresses DISTINCTES : le chargement d'après `setMode` peut finir pendant le `reload`, une même liste se
    // compte alors deux fois — c'est une lecture par chargement, pas une par ligne.
    const distinct = (pattern: RegExp) => [...new Set(calls.filter((call) => pattern.test(call)))];
    expect(distinct(/^GET \/jobs\?/u)).toEqual(['GET /jobs?page=0&size=200']);
    expect(distinct(/^GET \/projects\/[^/]+\/connections$/u)).toEqual([
      'GET /projects/prj_conso/connections',
    ]);
    // Aucune lecture de valeur, aucune lecture par secret.
    expect(calls.filter((call) => call.includes('?data') || /^GET \/secrets\/[^/?]+/u.test(call))).toEqual(
      [],
    );
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });

  test(`détail : projet, destination et « utilisé par », sans valeur (${suffix})`, async ({ page }) => {
    const { errors, resources } = watchConsole(page);
    await signIn(page, `/${TENANT}/secrets/pg-conso-lecteur`);
    await setMode(page, mode);
    const calls = watchApi(page);
    await page.reload();
    const summary = page.getByTestId('secret-summary');
    await expect(summary).toBeVisible();
    await expect(
      page.getByTestId('secret-detail-project').getByRole('link', { name: 'conso-energie', exact: true }),
    ).toHaveAttribute('href', `/${TENANT}/projects/prj_conso`);
    await expect(page.getByTestId('secret-detail-destination')).toHaveText(
      'pg-conso.energie-demo.internal:5432',
    );
    await expect(
      page.getByTestId('secret-detail-used-by').getByRole('link', { name: 'pg-conso', exact: true }),
    ).toHaveAttribute('href', `/${TENANT}/projects/prj_conso/connections/cnx_pg_conso`);
    await expect(page.getByTestId('secret-sealed')).toBeVisible();
    await noLeak(page);
    expect(calls.filter((call) => call.includes('?data'))).toEqual([]);
    await shoot(page, `secrets-detail-${suffix}`);

    // La connexion s'ouvre depuis le secret.
    await page
      .getByTestId('secret-detail-used-by')
      .getByRole('link', { name: 'pg-conso', exact: true })
      .click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/projects/prj_conso/connections/cnx_pg_conso`);
    expect(errors).toEqual([]);
    expect(resources).toEqual([]);
  });
}

test('détail d’un secret sans projet : « Sans projet », le job qui le remet', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signIn(page, `/${TENANT}/secrets/sec_pg_conso`);
  await expect(page.getByTestId('secret-detail-project')).toHaveText('Sans projet');
  await expect(page.getByTestId('secret-detail-destination')).toHaveText('—');
  await expect(
    page
      .getByTestId('secret-detail-used-by')
      .getByRole('link', { name: 'temperatures-regionales', exact: true }),
  ).toBeVisible();
  await noLeak(page);
  await shoot(page, 'secrets-detail-sans-projet');
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});
