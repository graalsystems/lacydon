// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des alertes d'un job (chantier P2 « alertes produit », 2026-10-19) : onglet Alertes de la
 * page du job — ajout d'un webhook (JSON Patch `add /notifications`), secret de signature affiché
 * UNE fois avec le bouton Copier, signature notée « Signé » à la relecture (sans secret), derniers
 * envois avec leur issue. Sans une seule erreur de console ; captures `alertes-*.png` dans
 * `docs/design/routes/`. Tout passe par MSW (`alerts-handlers.ts`).
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const JOB = `/${TENANT}/projects/prj_conso/jobs/job_8f2c`;
const NAV = 'Navigation principale';

test.use({ permissions: ['clipboard-read', 'clipboard-write'] });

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

test('onglet Alertes : webhook ajouté, secret affiché une fois et copié, derniers envois', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `${JOB}?tab=notifications`);

  const deliveries = page.getByTestId('job-alert-deliveries');
  await expect(deliveries).toBeVisible();
  await expect(deliveries.locator('[data-outcome="failed"]')).toContainText('échec');
  await expect(deliveries).toContainText('HTTP 503');
  await expect(page.getByTestId('job-alerts')).toContainText('Aucune alerte');

  await page.getByRole('button', { name: 'Ajouter une alerte' }).first().click();
  const dialog = page.getByTestId('alert-dialog');
  await expect(dialog).toBeVisible();
  await dialog.getByLabel('URL du webhook').fill('https://hooks.example.com/graal?token=jeton-factice');
  await dialog.getByRole('switch').click();
  await shoot(page, 'alertes-ajout-webhook');
  await dialog.getByRole('button', { name: 'Ajouter une alerte' }).click();

  const reveal = page.getByTestId('alert-secret-dialog');
  await expect(reveal).toBeVisible();
  const secret = (await reveal.getByTestId('alert-secret-value').textContent()) ?? '';
  expect(secret).toMatch(/^[0-9a-f]{64}$/u);
  await expect(reveal).not.toContainText('jeton-factice');
  await shoot(page, 'alertes-secret-une-fois');
  await reveal.getByTestId('alert-secret-copy').click();
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(secret);
  await reveal.getByTestId('alert-secret-done').click();
  await expect(reveal).toHaveCount(0);

  const alerts = page.getByTestId('job-alerts');
  await expect(alerts.getByTestId('alert-signed')).toBeVisible();
  await expect(alerts).toContainText('https://hooks.example.com/graal');
  await expect(alerts).not.toContainText('jeton-factice');
  await expect(page.getByText(secret)).toHaveCount(0);
  await shoot(page, 'alertes-onglet-job');

  await alerts.getByTestId('alert-remove').click();
  await expect(alerts).toContainText('Aucune alerte');
  expect(errors).toEqual([]);
});
