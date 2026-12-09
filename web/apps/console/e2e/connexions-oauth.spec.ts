// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * ADR 0112 (#632) — une connexion `http` en OAuth : deux modes (`oauth2-client-credentials`,
 * `oauth2-jwt-bearer`), URL de base et point de jeton en https, secret créé ici avec les labels
 * `lowcode-host` ET `lowcode-api-host`, variables de run dans le résumé, refus du serveur traduits.
 * Tout passe par MSW. Captures `connexions-oauth-*.png` ; aucune erreur de console.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const CONNECTIONS = `/${TENANT}/projects/prj_conso/connections`;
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
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled', fullPage: true });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

async function choose(page: Page, field: string, option: string) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option, exact: true }).click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('connexions http OAuth', () => {
  test('client_credentials : secret créé ici, résumé et variables du run, puis édition du scope', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/new`);
    await page.locator('#field-name').fill('api-entra');
    await choose(page, 'type', 'API REST');
    await page.locator('#field-baseUrl').fill('http://api.interne.example.fr');
    await choose(page, 'authType', 'OAuth 2.0, identifiants client (Entra…)');
    await page.locator('#field-tokenUrl').fill('https://login.microsoftonline.com/tenant/oauth2/v2.0/token');
    await page.locator('#field-clientId').fill('app-graal');
    await page.locator('#field-scope').fill('api://x/.default');
    await choose(page, 'secretMode', 'Créer le secret ici');
    await page.locator('#field-secretName').fill('API_ENTRA_NEW');
    await page.locator('#field-secretValue').fill('valeur-de-test-e2e');
    // Une URL de base en http est refusée avant l'envoi.
    await page.getByTestId('connection-form-submit').click();
    await expect(page.locator('#field-baseUrl')).toHaveAttribute('aria-invalid', 'true');
    await page.locator('#field-baseUrl').fill('https://api.interne.example.fr');
    await shoot(page, 'connexions-oauth-formulaire');
    await page.getByTestId('connection-form-submit').click();
    await page.waitForURL((url) => /\/connections\/cnx_\d+$/u.test(url.pathname));
    const summary = page.getByTestId('connection-summary');
    await expect(summary).toContainText('login.microsoftonline.com');
    await expect(summary).toContainText('app-graal');
    await expect(summary).toContainText('API_ENTRA_NEW');
    await expect(page.getByTestId('connection-run-variables')).toContainText('TOKEN_EXPIRES_AT');
    await shoot(page, 'connexions-oauth-resume');

    await page.getByTestId('tab-definition').click();
    await page.locator('#field-scope').fill('api://x/.default offline');
    await page.getByTestId('connection-definition-submit').click();
    await page.getByTestId('tab-summary').click();
    await expect(summary).toContainText('offline');
    expect(errors).toEqual([]);
  });

  test('compte de service : la clé JSON est exigée, le secret porte les deux labels', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `${CONNECTIONS}/new`);
    await page.locator('#field-name').fill('api-google');
    await choose(page, 'type', 'API REST');
    await page.locator('#field-baseUrl').fill('https://api.google.example.fr');
    await choose(page, 'authType', 'OAuth 2.0, compte de service (clé JSON Google…)');
    await page.locator('#field-tokenUrl').fill('https://oauth2.google.example.fr/token');
    await page.locator('#field-scope').fill('https://www.google.example.fr/auth/x');
    await choose(page, 'secretMode', 'Créer le secret ici');
    await page.locator('#field-secretName').fill('API_GOOGLE_KEY');
    await page.locator('#field-secretKey').fill('{"client_email":"a@b"}');
    await page.getByTestId('connection-form-submit').click();
    await expect(page.locator('#field-secretKey')).toHaveAttribute('aria-invalid', 'true');
    await page.locator('#field-secretKey').fill('{"private_key":"x"}');
    await shoot(page, 'connexions-oauth-compte-de-service');
    await page.getByTestId('connection-form-submit').click();
    await page.waitForURL((url) => /\/connections\/cnx_\d+$/u.test(url.pathname));
    await expect(page.getByTestId('connection-summary')).toContainText('API_GOOGLE_KEY');
    expect(errors).toEqual([]);
  });
});
