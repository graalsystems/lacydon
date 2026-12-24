// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of the "Secret store" screen (ADR 0095): `/$tenant/secret-store`, tenant administration.
 * Designate Azure Key Vault (verified before being saved), migrate the values to it then bring them back to the database,
 * verify the connection, remove the vault; explicit refusals (vault unreachable 502, removal refused 409); ordinary
 * member (403 → access denied, entry hidden). Everything goes through MSW (`secret-store-handlers.ts`).
 *
 * Definition of done: each route renders without a single console error (the mock’s INTENDED 4xx/5xx are
 * counted separately, `expected`) and leaves a screenshot `adr0095-*.png` in `docs/design/routes/`.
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

/** No console error; `expected` = the number of error responses INTENDED by the scenario. */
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
  await page.locator('#field-azure_client_secret').fill('dummy-client-secret-value');
  await page.getByTestId('secret-store-form-submit').click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('tenant secrets vault (ADR 0095)', () => {
  test('designate Azure Key Vault, migrate, verify, bring back to the database, remove', async ({ page }) => {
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
    await shoot(page, 'adr0095-vault-base');

    // A credential once entered is never read back: masked field.
    await expect(page.locator('#field-azure_client_secret')).toHaveAttribute('type', 'password');
    await designateAzure(page, 'https://graal-energie.vault.azure.net');
    await expect(page.getByTestId('secret-store-provider')).toContainText('Azure Key Vault');
    await expect(page.getByTestId('secret-store-credentials')).toContainText('client_secret');
    await expect(page.getByTestId('secret-store-page')).not.toContainText('dummy-client-secret-value');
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
    await shoot(page, 'adr0095-vault-azure');

    // Removing a vault that carries values: 409 SECRET_STORE_IN_USE, said in French.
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

  test('an unreachable vault is not saved: 502 SECRET_STORE_UNAVAILABLE, said in French', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, PATH);
    await designateAzure(page, 'https://unreachable.vault.azure.net');
    await expect(page.getByTestId('secret-store-form-error')).toContainText(
      'Le coffre externe est injoignable',
    );
    await expect(page.getByTestId('secret-store-provider')).toContainText('Coffre chiffré en base');
    await shoot(page, 'adr0095-vault-unreachable');
    clean(watch, 1);
  });

  test('HashiCorp Vault with AppRole: only the fields of the chosen method', async ({ page }) => {
    const watch = watchConsole(page);
    await signIn(page, PATH);
    await page.locator('#field-provider').click();
    await page.getByRole('option', { name: 'HashiCorp Vault (KV v2)' }).click();
    await page.locator('#field-hashicorp_auth').click();
    await page.getByRole('option', { name: 'AppRole' }).click();
    await expect(page.locator('#field-hashicorp_token')).toHaveCount(0);
    await page.locator('#field-hashicorp_address').fill('https://vault.example.com:8200');
    await page.locator('#field-hashicorp_role_id').fill('role-dummy');
    await page.locator('#field-hashicorp_secret_id').fill('secret-id-dummy');
    await page.getByTestId('secret-store-form-submit').click();
    await expect(page.getByTestId('secret-store-provider')).toContainText('HashiCorp Vault');
    await expect(page.getByTestId('secret-store-credentials')).toContainText('secret_id');
    clean(watch);
  });

  test('ORDINARY member: entry hidden, “accès refusé” screen', async ({ page }) => {
    await scenario(page, { 'graal.mock.no-admin': '1', 'graal.mock.tenants': 'forbidden' });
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
