// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes de l'orchestration (2026-10-10, ADR 0046) sur mocks (`orchestration-handlers.ts`) :
 *   - les tentatives d'étape d'un run de workflow (une étape reprise) ;
 *   - l'onglet « Backfills » d'un workflow planifié : liste, progression, création, annulation ;
 *   - l'écran « Déclencheurs » d'un projet : liste, création d'un webhook (secret affiché UNE fois,
 *     URL publique, exemple signé), journal des événements, activation.
 * Chaque route se rend sans erreur de console et laisse une capture dans `docs/design/routes/`.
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

test('run de workflow : les tentatives d’étape, dont une reprise', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_daily/runs/wfr_conso_42`);
  const attempts = page.getByTestId('workflow-run-attempts');
  await expect(attempts).toBeVisible();
  await expect(attempts).toContainText('ingest');
  await expect(attempts).toContainText('job run failed');
  // Une condition fausse (2026-10-19) : étape « Ignoré », sans run.
  await expect(attempts.locator('[data-status="skipped"]')).toHaveCount(1);
  await expect(attempts).toContainText('Ignoré');
  await shoot(page, 'orchestration-workflow-run-tentatives');
  expect(errors).toEqual([]);
});

test('workflow planifié : onglet Backfills — progression, création, annulation', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/workflows/wf_conso_daily?tab=backfills`);
  const list = page.getByTestId('workflow-backfills');
  await expect(list).toBeVisible();
  await expect(page.getByTestId('backfill-progress-bf_conso_sept')).toContainText('2');
  await shoot(page, 'orchestration-workflow-backfills');
  await page.getByTestId('backfill-cancel-bf_conso_sept').click();
  await expect(page.getByTestId('backfill-cancel-bf_conso_sept')).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('déclencheurs du projet : liste, webhook créé (secret une fois), journal, activation', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT}/triggers`);
  const list = page.getByTestId('project-triggers');
  await expect(list).toBeVisible();
  await expect(list).toContainText('apres-ingestion');
  await expect(list).toContainText('ci-deploiement');
  await shoot(page, 'orchestration-declencheurs');

  // Journal des événements d'un déclencheur.
  await page.getByTestId('trigger-events-trg_apres_ingestion').click();
  await expect(page.getByTestId('trigger-events-dialog')).toContainText('run:run_conso_118');
  await shoot(page, 'orchestration-declencheur-journal');
  await page.keyboard.press('Escape');

  // Activer le webhook coupé.
  await page.getByTestId('trigger-toggle-trg_ci').click();
  await expect(page.getByTestId('trigger-toggle-trg_ci')).toContainText(/Désactiver|Disable/u);

  // Créer un webhook : le secret et l'URL publique s'affichent, une seule fois.
  await page.getByRole('button', { name: 'Nouveau déclencheur' }).first().click();
  const form = page.getByTestId('trigger-form');
  await form.locator('#field-name').fill('ci-nouveau');
  await form.getByRole('combobox', { name: 'Événement' }).click();
  await page.getByRole('option', { name: 'Webhook signé' }).click();
  await form.getByRole('combobox', { name: 'Job lancé' }).click();
  await page.getByRole('option').first().click();
  await form.getByTestId('trigger-form-submit').click();
  const secret = page.getByTestId('trigger-secret-dialog');
  await expect(secret).toBeVisible();
  await expect(secret.getByTestId('trigger-secret')).toBeVisible();
  await expect(secret.getByTestId('trigger-webhook-url')).toContainText('/api/v1/triggers/');
  await shoot(page, 'orchestration-declencheur-webhook-secret');
  await page.getByTestId('trigger-secret-done').click();
  await expect(list).toContainText('ci-nouveau');
  expect(errors).toEqual([]);
});
