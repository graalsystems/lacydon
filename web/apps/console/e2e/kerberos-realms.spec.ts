// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes de l'onglet « Realms » de `/$tenant/kerberos` (ADR 0114, lot K2 ; PR 4 du plan K2/K3) : les realms déclarés
 * du locataire et la projection du realm du KDC géré (lecture seule, lien vers l'onglet « KDC géré »), déclarer (refus
 * avant l'envoi), modifier en JSON Patch, supprimer (confirmé ; 409 `KERBEROS_REALM_IN_USE` traduit), et le 501 NOMMÉ
 * `kerberos.realms` que sert le backend tant que la PR 2 n'est pas fusionnée. Tout passe par MSW
 * (`kerberos-k2-handlers.ts`, scénarios `graal.mock.kerberos-k2` et `graal.mock.kerberos`).
 *
 * Definition of done : aucune erreur de console (les 4xx/5xx VOULUS du mock sont comptés à part, `expected`), et des
 * captures `k2-realms-*.png` dans `docs/design/routes/`.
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

test.describe('Kerberos : realms du locataire (ADR 0114, lot K2)', () => {
  test('liste, projection du KDC géré, déclarer, modifier, supprimer (409 traduit)', async ({ page }) => {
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
    // Le realm du KDC géré : projeté, en lecture seule (ni modifier ni supprimer), un lien vers son onglet.
    await expect(list).toContainText('ENERGIE-DEMO.GRAAL');
    await expect(list.locator('[data-managed="true"]')).toHaveCount(1);
    await expect(page.getByTestId('realm-edit-kdc_energie')).toHaveCount(0);
    await expect(page.getByTestId('realm-remove-kdc_energie')).toHaveCount(0);
    await shoot(page, 'k2-realms-liste');

    // Déclarer : un nom réservé est refusé AVANT l'envoi.
    await page.getByTestId('resource-list-primary-action').click();
    const dialog = page.getByTestId('realm-dialog');
    await dialog.locator('#field-name').fill('ESSAI.GRAAL');
    await dialog.getByRole('textbox', { name: 'KDC', exact: true }).fill('kdc.mit.energie.fr');
    await dialog.getByTestId('realm-form-submit').click();
    await expect(
      dialog.getByText('Nom réservé : GRAAL et *.GRAAL appartiennent à la plateforme.'),
    ).toBeVisible();
    await dialog.locator('#field-name').fill('MIT.ENERGIE.FR');
    await dialog.locator('#field-ticketLifetime').fill('3600');
    await shoot(page, 'k2-realms-declarer', true);
    await dialog.getByTestId('realm-form-submit').click();
    await expect(page.getByText('Realm MIT.ENERGIE.FR déclaré')).toBeVisible();
    await expect(dialog).toHaveCount(0);
    await expect(list).toContainText('MIT.ENERGIE.FR');

    // Modifier (JSON Patch) : le nom ne se modifie pas, les durées oui.
    await page.getByTestId('realm-edit-rlm_lac').click();
    await expect(dialog.locator('#field-name')).toHaveCount(0);
    await dialog.locator('#field-renewLifetime').fill('86400');
    await dialog.getByTestId('realm-form-submit').click();
    await expect(page.getByText('Realm LAC.INTERNAL enregistré')).toBeVisible();
    await expect(list).toContainText('renouvelable 24 h');

    // Supprimer un realm qu'une identité désigne : 409 traduit, le realm reste.
    await page.getByTestId('realm-remove-rlm_ad').click();
    await expect(page.getByTestId('realm-remove-dialog')).toContainText('Supprimer le realm AD.ENERGIE.FR ?');
    await page.getByTestId('realm-remove-dialog-confirm').click();
    await expect(
      page.getByText(
        'Une identité Kerberos désigne encore ce realm : supprimez-la ou changez son realm d’abord.',
      ),
    ).toBeVisible();
    await expect(list).toContainText('AD.ENERGIE.FR');

    // Le realm déclaré ici, qu'aucune identité ne désigne, part.
    const created = list.getByRole('row').filter({ hasText: 'MIT.ENERGIE.FR' });
    await created.getByRole('button', { name: 'Supprimer le realm MIT.ENERGIE.FR' }).click();
    await page.getByTestId('realm-remove-dialog-confirm').click();
    await expect(page.getByText('Realm MIT.ENERGIE.FR supprimé')).toBeVisible();
    await expect(list).not.toContainText('MIT.ENERGIE.FR');

    // Le lien du realm géré mène à l'onglet « KDC géré ».
    await page.getByTestId('realm-kdc-link-kdc_energie').click();
    await expect(page.getByTestId('tab-kdc')).toHaveAttribute('data-state', 'active');
    await expect(page.getByTestId('kerberos-realm')).toContainText('ENERGIE-DEMO.GRAAL');
    clean(watch, 1);
  });

  test('backend d’avant la PR 2 : 501 kerberos.realms affiché comme un état nommé', async ({ page }) => {
    await scenario(page, { 'graal.mock.kerberos': 'demo', 'graal.mock.kerberos-k2': 'off' });
    const watch = watchConsole(page);
    await signIn(page, PAGE, '?tab=realms');
    const state = page.getByTestId('realms-unavailable');
    await expect(state).toHaveAttribute('data-reason', 'realms');
    await expect(state).toContainText('Realms Kerberos non servis');
    await expect(state).toContainText('kerberos.realms');
    // Une fonction coupée n'est pas une panne : ni bouton Réessayer, ni rouge.
    await expect(state.getByRole('button', { name: 'Réessayer' })).toHaveCount(0);
    await shoot(page, 'k2-realms-501');
    clean(watch, 1);
  });
});
