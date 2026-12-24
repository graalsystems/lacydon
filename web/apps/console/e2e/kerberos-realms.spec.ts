// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of the "Realms" tab of `/$tenant/kerberos` (ADR 0114, lot K2; PR 4 of plan K2/K3): the tenant’s declared
 * realms and the projection of the managed KDC’s realm (read-only, link to the "Managed KDC" tab), declare (refusal
 * before sending), edit with JSON Patch, delete (confirmed; 409 `KERBEROS_REALM_IN_USE` translated), and the EXPLICIT 501
 * `kerberos.realms` that the backend serves until PR 2 is merged. Everything goes through MSW
 * (`kerberos-k2-handlers.ts`, scenarios `graal.mock.kerberos-k2` and `graal.mock.kerberos`).
 *
 * Definition of done: no console error (the mock’s INTENDED 4xx/5xx are counted separately, `expected`), and
 * screenshots `k2-realms-*.png` in `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const PAGE = `/${TENANT}/kerberos`;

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

function clean(watch: ReturnType<typeof watchConsole>, expected = 0) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources).toHaveLength(expected);
}

async function shoot(page: Page, name: string, overlay = false) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  if (!overlay) await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled', fullPage: !overlay });
}

async function signIn(page: Page, path: string, search = '') {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (search) {
    await page.goto(`${path}${search}`);
    await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  }
}

async function scenario(page: Page, values: Record<string, string>) {
  await page.addInitScript((entries) => {
    for (const [key, value] of Object.entries(entries)) sessionStorage.setItem(key, value);
  }, values);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('Kerberos: tenant realms (ADR 0114, lot K2)', () => {
  test('list, projection of the managed KDC, declare, edit, delete (409 translated)', async ({ page }) => {
    await scenario(page, { 'graal.mock.kerberos': 'demo', 'graal.mock.kerberos-k2': 'demo' });
    const watch = watchConsole(page);
    await signIn(page, PAGE, '?tab=realms');

    await expect(page.getByTestId('tab-realms')).toHaveAttribute('data-state', 'active');
    const list = page.getByTestId('kerberos-realms-list');
    await expect(list).toContainText('AD.ENERGIE.FR');
    await expect(list).toContainText('LAC.INTERNAL');
    await expect(list).toContainText('dc2.ad.energie.fr:88');
    await expect(list).toContainText('→ ENERGIE-DEMO.GRAAL (.)');
    await expect(list).toContainText('ticket 10 h');
    await expect(list).toContainText('renouvelable 168 h');
    // The managed KDC’s realm: projected, read-only (neither edit nor delete), a link to its tab.
    await expect(list).toContainText('ENERGIE-DEMO.GRAAL');
    await expect(list.locator('[data-managed="true"]')).toHaveCount(1);
    await expect(page.getByTestId('realm-edit-kdc_energie')).toHaveCount(0);
    await expect(page.getByTestId('realm-remove-kdc_energie')).toHaveCount(0);
    await shoot(page, 'k2-realms-list');

    // Declare: a reserved name is refused BEFORE sending.
    await page.getByTestId('resource-list-primary-action').click();
    const dialog = page.getByTestId('realm-dialog');
    await dialog.locator('#field-name').fill('TRIAL.GRAAL');
    await dialog.getByRole('textbox', { name: 'KDC', exact: true }).fill('kdc.mit.energie.fr');
    await dialog.getByTestId('realm-form-submit').click();
    await expect(
      dialog.getByText('Nom réservé : GRAAL et *.GRAAL appartiennent à la plateforme.'),
    ).toBeVisible();
    await dialog.locator('#field-name').fill('MIT.ENERGIE.FR');
    await dialog.locator('#field-ticketLifetime').fill('3600');
    await shoot(page, 'k2-realms-declare', true);
    await dialog.getByTestId('realm-form-submit').click();
    await expect(page.getByText('Realm MIT.ENERGIE.FR déclaré')).toBeVisible();
    await expect(dialog).toHaveCount(0);
    await expect(list).toContainText('MIT.ENERGIE.FR');

    // Edit (JSON Patch): the name cannot be changed, the lifetimes can.
    await page.getByTestId('realm-edit-rlm_lac').click();
    await expect(dialog.locator('#field-name')).toHaveCount(0);
    await dialog.locator('#field-renewLifetime').fill('86400');
    await dialog.getByTestId('realm-form-submit').click();
    await expect(page.getByText('Realm LAC.INTERNAL enregistré')).toBeVisible();
    await expect(list).toContainText('renouvelable 24 h');

    // Delete a realm that an identity designates: 409 translated, the realm remains.
    await page.getByTestId('realm-remove-rlm_ad').click();
    await expect(page.getByTestId('realm-remove-dialog')).toContainText('Supprimer le realm AD.ENERGIE.FR ?');
    await page.getByTestId('realm-remove-dialog-confirm').click();
    await expect(
      page.getByText(
        'Une identité Kerberos désigne encore ce realm : supprimez-la ou changez son realm d’abord.',
      ),
    ).toBeVisible();
    await expect(list).toContainText('AD.ENERGIE.FR');

    // The realm declared here, which no identity designates, goes.
    const created = list.getByRole('row').filter({ hasText: 'MIT.ENERGIE.FR' });
    await created.getByRole('button', { name: 'Supprimer le realm MIT.ENERGIE.FR' }).click();
    await page.getByTestId('realm-remove-dialog-confirm').click();
    await expect(page.getByText('Realm MIT.ENERGIE.FR supprimé')).toBeVisible();
    await expect(list).not.toContainText('MIT.ENERGIE.FR');

    // The managed realm’s link leads to the "Managed KDC" tab.
    await page.getByTestId('realm-kdc-link-kdc_energie').click();
    await expect(page.getByTestId('tab-kdc')).toHaveAttribute('data-state', 'active');
    await expect(page.getByTestId('kerberos-realm')).toContainText('ENERGIE-DEMO.GRAAL');
    clean(watch, 1);
  });

  test('backend from before PR 2: 501 kerberos.realms shown as an explicit state', async ({ page }) => {
    await scenario(page, { 'graal.mock.kerberos': 'demo', 'graal.mock.kerberos-k2': 'off' });
    const watch = watchConsole(page);
    await signIn(page, PAGE, '?tab=realms');
    const state = page.getByTestId('realms-unavailable');
    await expect(state).toHaveAttribute('data-reason', 'realms');
    await expect(state).toContainText('Realms Kerberos non servis');
    await expect(state).toContainText('kerberos.realms');
    // A disabled feature is not a failure: no Retry button and no red.
    await expect(state.getByRole('button', { name: 'Réessayer' })).toHaveCount(0);
    await shoot(page, 'k2-realms-501');
    clean(watch, 1);
  });
});
