// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Corrections de la console demandées par Vincent le 2026-10-30 (prod `app.graal.systems`, image f3887d95) :
 *
 *  9. le nom d'un job mène au JOB, plus à son dernier run ; la colonne « Dernier run » mène au run ;
 * 10. un logo par technologie (types de job, moteurs d'entrepôt, flux, espaces, endpoints, connexions) ;
 * 12. `/$tenant/streams` se rend : `GET /streams` rend une PAGE, le contrat dit un tableau ;
 * 13. le panneau Agents passe AU-DESSUS de la page (feuille), sans la décaler ;
 * 14. types d'instance : mémoire, stockage et GPU lisibles (le serveur rend des octets, « 536870912B »).
 *
 * Captures `corrections-*.png` dans `docs/design/routes/` ; aucune erreur de console.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const PROJECT = `/${TENANT}/projects/prj_conso`;
const NAV = 'Navigation principale';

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

function clean(watch: ReturnType<typeof watchConsole>) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources).toEqual([]);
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

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('9 + 10 — jobs : le nom mène au job, « Dernier run » au run, un logo par technologie', async ({
  page,
}) => {
  const watch = watchConsole(page);
  await signIn(page, `${PROJECT}/jobs`);
  const row = page.getByRole('row', { name: /conso-regionale-daily/u });
  const name = row.getByRole('link', { name: 'conso-regionale-daily' });
  await expect(name).toHaveAttribute('href', /\/jobs\/[^/]+$/u);
  await expect(row.getByTestId(/^last-run-link-/u)).toHaveAttribute('href', /\/jobs\/[^/]+\/runs\/[^/]+$/u);
  // Logos de technologie (monochromes, tokens) : Spark et Python au moins dans le tableau du mock.
  await expect(page.locator('[data-slot="tech-logo"][data-tech="cib:apache-spark"]').first()).toBeVisible();
  await expect(page.locator('[data-slot="tech-logo"][data-tech="bx:bxl-python"]').first()).toBeVisible();
  await shoot(page, 'corrections-jobs-logos');
  await name.click();
  await page.waitForURL((url) => /\/jobs\/[^/]+$/u.test(url.pathname));
  await expect(page.getByRole('heading', { name: 'conso-regionale-daily' })).toBeVisible();
  clean(watch);
});

test('10 — assistant de job : logos dans le choix du type', async ({ page }) => {
  const watch = watchConsole(page);
  await signIn(page, `${PROJECT}/jobs/new`);
  await expect(
    page.getByTestId('job-type-spark').locator('[data-slot="tech-logo"][data-tech="cib:apache-spark"]'),
  ).toBeVisible();
  await expect(
    page
      .getByTestId('job-type-database-migration')
      .locator('[data-slot="tech-logo"][data-tech="eos-icons:database-migration"]'),
  ).toBeVisible();
  await shoot(page, 'corrections-assistant-job-logos');
  clean(watch);
});

test('10 — entrepôts SQL et espaces de travail : logo du moteur', async ({ page }) => {
  const watch = watchConsole(page);
  await signIn(page, `/${TENANT}/sql`);
  await expect(page.locator('[data-slot="tech-logo"][data-tech="simple-icons:trino"]').first()).toBeVisible();
  await shoot(page, 'corrections-entrepots-logos');
  await page.goto(`/${TENANT}/workspaces`);
  await expect(page.getByTestId('workspaces-list')).toBeVisible();
  await expect(page.locator('[data-slot="tech-logo"][data-tech="cib:jupyter"]').first()).toBeVisible();
  await shoot(page, 'corrections-espaces-logos');
  clean(watch);
});

test('12 — /streams se rend sur la PAGE que rend le backend (prod : écran cassé, API en 200)', async ({
  page,
}) => {
  const watch = watchConsole(page);
  const listed = page.waitForResponse((response) =>
    /\/api\/v1\/streams$/u.test(new URL(response.url()).pathname),
  );
  await signIn(page, `/${TENANT}/streams`);
  const body = (await (await listed).json()) as unknown;
  expect(Array.isArray(body)).toBe(false);
  const list = page.getByTestId('streams-list');
  await expect(list.getByRole('row')).not.toHaveCount(1);
  await expect(
    list.locator('[data-slot="tech-logo"][data-tech="simple-icons:apachekafka"]').first(),
  ).toBeVisible();
  await shoot(page, 'corrections-streams');
  clean(watch);
});

test('13 — le panneau Agents passe au-dessus de la page du projet, sans la décaler', async ({ page }) => {
  const watch = watchConsole(page);
  await signIn(page, PROJECT);
  await expect(page.getByTestId('project-overview')).toBeVisible();
  const main = page.locator('main').first();
  const before = await main.boundingBox();
  await page
    .getByRole('button', { name: /Agents/u })
    .first()
    .click();
  const sheet = page.getByTestId('agents-sheet');
  await expect(sheet).toBeVisible();
  await expect(sheet).toHaveAttribute('role', 'dialog');
  // Aucun décalage : la zone de contenu garde position et largeur (avant : 400 px de moins).
  const after = await main.boundingBox();
  expect([after?.x, after?.width]).toEqual([before?.x, before?.width]);
  // Le focus est piégé dans le panneau.
  await page.keyboard.press('Tab');
  expect(
    await page.evaluate(() => Boolean(document.activeElement?.closest('[data-testid="agents-sheet"]'))),
  ).toBe(true);
  await shoot(page, 'corrections-panneau-agents');
  await page.keyboard.press('Escape');
  await expect(sheet).toHaveCount(0);
  clean(watch);
});

test('14 — types d’instance : mémoire, stockage et GPU lisibles', async ({ page }) => {
  const watch = watchConsole(page);
  await signIn(page, `/${TENANT}/resources/instance-types`);
  const list = page.getByTestId('instance-types-list');
  const gpu = list.getByRole('row', { name: /Standard_GPU_N8_v1/u });
  await expect(gpu).toContainText(/64\sGo/u);
  await expect(gpu).toContainText(/200\sGo/u);
  await expect(gpu).toContainText(/1 GPU · 24\sGo/u);
  await expect(list).not.toContainText(/\d{6,}B/u);
  await shoot(page, 'corrections-types-instance');
  await list.getByRole('link', { name: 'Standard_GPU_N8_v1' }).click();
  await expect(page.getByTestId('instance-type-summary')).toContainText(/64\sGo/u);
  await expect(page.getByTestId('instance-type-summary')).not.toContainText(/\d{6,}B/u);
  await shoot(page, 'corrections-type-instance');
  clean(watch);
});
