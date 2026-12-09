// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes de l'essai et de « toujours une méthode » (2026-11-06) :
 *   - l'administrateur de la PLATEFORME pose un essai sans fin depuis l'écran des moyens de paiement du
 *     locataire, le borne (date, plafond), puis le retire ;
 *   - un administrateur de locataire voit son essai en LECTURE SEULE et ne peut pas en poser ;
 *   - sans moyen de paiement valide, un bandeau persistant le dit sur les écrans de facturation, avec un
 *     appel à l'action.
 *
 * Captures `facturation-trial-*.png` dans `docs/design/routes/`. Tout passe par MSW (`billing-handlers.ts`) :
 * `graal.mock.payment-methods` choisit la graine (`empty`, `invalid`, `trial`), `graal.mock.tenants =
 * forbidden` fait de l'utilisateur un administrateur du locataire qui n'est PAS administrateur de la plateforme.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const BILLING = `/${TENANT}/billing`;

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

function clean(watch: ReturnType<typeof watchConsole>, expected: RegExp[] = []) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources.filter((line) => !expected.some((pattern) => pattern.test(line)))).toEqual([]);
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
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

const atPath = (page: Page, path: string) => page.waitForURL((url) => url.pathname === path);
const seed = (page: Page, mode: string) =>
  page.addInitScript((value) => sessionStorage.setItem('graal.mock.payment-methods', value), mode);

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('aucun moyen de paiement : bandeau, puis la plateforme pose un essai sans fin et le bandeau disparaît', async ({
  page,
}) => {
  await seed(page, 'empty');
  const watch = watchConsole(page);
  await signIn(page, `${BILLING}/invoices`);
  const banner = page.getByTestId('payment-method-banner');
  await expect(banner).toHaveAttribute('data-missing', 'none');
  await expect(banner).toContainText('Aucun moyen de paiement');
  await expect(page.getByTestId('payment-method-banner-add')).toBeEnabled();
  await shoot(page, 'facturation-trial-bandeau');

  await page.getByTestId('payment-method-banner-trial').click();
  await atPath(page, `${BILLING}/payment-methods/new`);
  await expect(page.getByTestId('payment-kind-trial')).toHaveAttribute('aria-checked', 'true');
  await expect(page.getByTestId('trial-create')).toContainText('Réservé à l’administrateur de la plateforme');
  // Sans fin par défaut : ni date ni plafond à saisir.
  await expect(page.locator('#field-expire')).toHaveCount(0);
  await shoot(page, 'facturation-trial-poser');
  await page.getByTestId('trial-form-submit').click();

  await atPath(page, `${BILLING}/payment-methods`);
  const row = page.getByTestId('payment-methods-list').getByRole('row', { name: /Essai/u });
  await expect(row.getByTestId(/^trial-badge-/u)).toHaveText('Essai');
  await expect(row.getByTestId(/^trial-term-/u)).toHaveText('Sans fin, sans plafond');
  await expect(row.getByTestId('payment-method-favorite')).toBeVisible();
  await expect(page.getByTestId('payment-method-banner')).toHaveCount(0);
  await shoot(page, 'facturation-trial-sans-fin');
  clean(watch);
});

test('la plateforme borne l’essai (date, plafond), puis le retire : le favori passe au virement', async ({
  page,
}) => {
  await seed(page, 'trial');
  const watch = watchConsole(page);
  await signIn(page, `${BILLING}/payment-methods`);
  await expect(page.getByTestId('trial-term-pm_essai')).toHaveText('Sans fin, sans plafond');
  await page.getByTestId('trial-edit-pm_essai').click();
  const dialog = page.getByTestId('trial-edit-dialog');
  await expect(dialog).toBeVisible();
  await dialog.locator('#field-unlimited').click();
  await dialog.locator('#field-expire').fill('31/12/2026');
  await dialog.locator('#field-amount').fill('500');
  await dialog.getByTestId('trial-edit-form-submit').click();
  await expect(dialog.getByText('Date invalide : AAAA-MM-JJ.')).toBeVisible();
  await dialog.locator('#field-expire').fill('2026-12-31');
  await dialog.getByTestId('trial-edit-form-submit').click();
  await expect(dialog).toHaveCount(0);
  const term = page.getByTestId('trial-term-pm_essai');
  await expect(term).toHaveAttribute('data-trial', 'bounded');
  await expect(term).toContainText('Jusqu’au 31 déc. 2026');
  await expect(term).toContainText(/Plafond : 500,00/u);
  await shoot(page, 'facturation-trial-borne');

  await page.getByTestId('trial-remove-pm_essai').click();
  await page.getByTestId('trial-remove-dialog-confirm').click();
  await expect(page.getByTestId('trial-term-pm_essai')).toHaveCount(0);
  await expect(
    page
      .getByTestId('payment-methods-list')
      .getByRole('row', { name: /Virement bancaire/u })
      .getByTestId('payment-method-favorite'),
  ).toBeVisible();
  clean(watch);
});

test('administrateur du locataire : son essai en lecture seule, et pas d’essai à poser', async ({ page }) => {
  await seed(page, 'trial');
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
  const watch = watchConsole(page);
  await signIn(page, `${BILLING}/payment-methods`);
  await expect(page.getByTestId('trial-term-pm_essai')).toHaveText('Sans fin, sans plafond');
  await expect(page.getByTestId('trial-readonly-pm_essai')).toHaveText('Lecture seule');
  await expect(page.getByTestId('trial-edit-pm_essai')).toHaveCount(0);
  await expect(page.getByTestId('trial-remove-pm_essai')).toHaveCount(0);
  await shoot(page, 'facturation-trial-lecture-seule');
  await page.getByTestId('resource-list-primary-action').click();
  await atPath(page, `${BILLING}/payment-methods/new`);
  await expect(page.getByTestId('payment-kind-sepa')).toBeVisible();
  await expect(page.getByTestId('payment-kind-trial')).toHaveCount(0);
  clean(watch);
});

test('aucun moyen VALIDE : le bandeau le dit sur les transactions, sans essai à poser pour un locataire', async ({
  page,
}) => {
  await seed(page, 'invalid');
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
  const watch = watchConsole(page);
  await signIn(page, `${BILLING}/transactions`);
  const banner = page.getByTestId('payment-method-banner');
  await expect(banner).toHaveAttribute('data-missing', 'invalid');
  await expect(banner).toContainText('Aucun moyen de paiement valide');
  await expect(page.getByTestId('payment-method-banner-trial')).toHaveCount(0);
  await page.getByTestId('payment-method-banner-add').click();
  await atPath(page, `${BILLING}/payment-methods/new`);
  await expect(page.getByTestId('sepa-mandate')).toBeVisible();
  await shoot(page, 'facturation-trial-bandeau-invalide');
  clean(watch);
});
