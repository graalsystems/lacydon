// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes de l'écran « Coffre des secrets » (ADR 0095) : `/$tenant/secret-store`, administration du locataire.
 * Désigner Azure Key Vault (vérifié avant d'être enregistré), migrer les valeurs vers lui puis les ramener en base,
 * vérifier la connexion, retirer le coffre ; refus nommés (coffre injoignable 502, retrait refusé 409) ; membre
 * ordinaire (403 → accès refusé, entrée masquée). Tout passe par MSW (`secret-store-handlers.ts`).
 *
 * Definition of done : chaque route se rend sans une seule erreur de console (les 4xx/5xx VOULUS du mock sont
 * comptés à part, `expected`) et laisse une capture `adr0095-*.png` dans `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const PATH = `/${TENANT}/secret-store`;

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

/** Aucune erreur de console ; `expected` = le nombre de réponses en erreur VOULUES par le scénario. */
function clean(watch: ReturnType<typeof watchConsole>, expected = 0) {
  expect(watch.errors).toEqual([]);
  expect(watch.resources).toHaveLength(expected);
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await expect(page.locator('[data-slot="dialog-overlay"]')).toHaveCount(0);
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

async function scenario(page: Page, values: Record<string, string>) {
  await page.addInitScript((entries) => {
    for (const [key, value] of Object.entries(entries)) sessionStorage.setItem(key, value);
  }, values);
}

async function designateAzure(page: Page, vaultUrl: string) {
  await page.locator('#field-azure_vault_url').fill(vaultUrl);
  await page.locator('#field-azure_tenant_id').fill('00000000-0000-0000-0000-000000000000');
  await page.locator('#field-azure_client_id').fill('11111111-1111-1111-1111-111111111111');
  await page.locator('#field-azure_client_secret').fill('valeur-factice-du-secret-client');
  await page.getByTestId('secret-store-form-submit').click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('coffre des secrets du locataire (ADR 0095)', () => {
  test('désigner Azure Key Vault, migrer, vérifier, ramener en base, retirer', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, PATH);
    const nav = page.getByRole('navigation', { name: NAV });
    await expect(nav.getByRole('link', { name: 'Coffre des secrets', exact: true })).toHaveAttribute(
      'href',
      PATH,
    );

    await expect(page.getByTestId('secret-store-provider')).toContainText('Coffre chiffré en base');
    const inDatabase = Number(
      await page.getByTestId('secret-store-count-database').locator('dd').innerText(),
    );
    expect(inDatabase).toBeGreaterThan(0);
    await shoot(page, 'adr0095-coffre-base');

    // Un identifiant saisi ne se relit jamais : champ masqué.
    await expect(page.locator('#field-azure_client_secret')).toHaveAttribute('type', 'password');
    await designateAzure(page, 'https://graal-energie.vault.azure.net');
    await expect(page.getByTestId('secret-store-provider')).toContainText('Azure Key Vault');
    await expect(page.getByTestId('secret-store-credentials')).toContainText('client_secret');
    await expect(page.getByTestId('secret-store-page')).not.toContainText('valeur-factice-du-secret-client');
    await expect(page.locator('#field-azure_client_secret')).toHaveValue('');

    await page.getByTestId('secret-store-migrate-external').click();
    await expect(page.getByTestId('secret-store-migration-result')).toContainText(
      `${inDatabase} déplacée(s)`,
    );
    await expect(page.getByTestId('secret-store-count-external').locator('dd')).toHaveText(
      String(inDatabase),
    );
    await expect(page.getByTestId('secret-store-in-use')).toBeVisible();

    await page.getByTestId('secret-store-check').click();
    await expect(page.getByTestId('secret-store-check-result')).toHaveAttribute('data-ok', 'true');
    await shoot(page, 'adr0095-coffre-azure');

    // Retirer un coffre qui porte des valeurs : 409 SECRET_STORE_IN_USE, dit en français.
    await page.getByTestId('secret-store-remove').click();
    await page.getByTestId('secret-store-remove-dialog-confirm').click();
    await expect(page.getByText('Des valeurs vivent encore dans ce coffre')).toBeVisible();

    await page.getByTestId('secret-store-migrate-database').click();
    await expect(page.getByTestId('secret-store-count-external').locator('dd')).toHaveText('0');
    await page.getByTestId('secret-store-remove').click();
    await page.getByTestId('secret-store-remove-dialog-confirm').click();
    await expect(page.getByTestId('secret-store-provider')).toContainText('Coffre chiffré en base');
    clean(watch, 1);
  });

  test('un coffre injoignable n’est pas enregistré : 502 SECRET_STORE_UNAVAILABLE, dit en français', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, PATH);
    await designateAzure(page, 'https://injoignable.vault.azure.net');
    await expect(page.getByTestId('secret-store-form-error')).toContainText(
      'Le coffre externe est injoignable',
    );
    await expect(page.getByTestId('secret-store-provider')).toContainText('Coffre chiffré en base');
    await shoot(page, 'adr0095-coffre-injoignable');
    clean(watch, 1);
  });

  test('HashiCorp Vault en AppRole : seuls les champs de la méthode choisie', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, PATH);
    await page.locator('#field-provider').click();
    await page.getByRole('option', { name: 'HashiCorp Vault (KV v2)' }).click();
    await page.locator('#field-hashicorp_auth').click();
    await page.getByRole('option', { name: 'AppRole' }).click();
    await expect(page.locator('#field-hashicorp_token')).toHaveCount(0);
    await page.locator('#field-hashicorp_address').fill('https://vault.example.com:8200');
    await page.locator('#field-hashicorp_role_id').fill('role-factice');
    await page.locator('#field-hashicorp_secret_id').fill('secret-id-factice');
    await page.getByTestId('secret-store-form-submit').click();
    await expect(page.getByTestId('secret-store-provider')).toContainText('HashiCorp Vault');
    await expect(page.getByTestId('secret-store-credentials')).toContainText('secret_id');
    clean(watch);
  });

  test('membre ORDINAIRE : entrée masquée, écran « accès refusé »', async ({ page }) => {
    await scenario(page, { 'graal.mock.sans-admin': '1', 'graal.mock.tenants': 'forbidden' });
    const watch = watchConsole(page);
    await signIn(page, PATH);
    await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
    await expect(
      page
        .getByRole('navigation', { name: NAV })
        .getByRole('link', { name: 'Coffre des secrets', exact: true }),
    ).toHaveCount(0);
    clean(watch, 1);
  });
});
