// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * ADR 0094 (2026-10-27) : DB2 et Snowflake dans « Nouvel entrepôt ».
 *
 * - Snowflake se déclare par son COMPTE : ni hôte, ni port, ni chiffrement à choisir (toujours HTTPS
 *   vérifié) ; l'authentification par paire de clés remplace le mot de passe par la clé privée PEM.
 * - DB2 se déclare comme les autres bases ; le mock reproduit une installation dont l'exploitant n'a
 *   pas fourni le pilote d'IBM : 501 `datawarehouse.driver.db2`, affiché « fonction indisponible »,
 *   sans rouge. La seule trace console tolérée est la ressource de CE 501.
 *
 * Captures `entrepots-*.png` dans `docs/porting/captures/`. Tout passe par MSW.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
const TENANT = 'energie-demo';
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

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/entrepots-${name}.png`, animations: 'disabled', fullPage: true });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

const atPath = (page: Page, path: string | RegExp) =>
  page.waitForURL((url) => (typeof path === 'string' ? url.pathname === path : path.test(url.pathname)));

async function choose(page: Page, field: string, option: string | RegExp) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option }).click();
}

/** Une clé de démonstration : la forme PEM, pas une vraie clé (le mock ne la lit pas). */
const FAKE_KEY =
  ['-----BEGIN', 'PRIVATE KEY-----'].join(' ') +
  '\nQ0xFLUZBQ1RJQ0UtREVNTw==\n' +
  ['-----END', 'PRIVATE KEY-----'].join(' ');

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('entrepôts DB2 et Snowflake (ADR 0094)', () => {
  test('Snowflake par paire de clés : compte, entrepôt de calcul, rôle ; ni hôte ni chiffrement', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    const posted: Record<string, unknown>[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && request.url().endsWith('/datawarehouses'))
        posted.push(request.postDataJSON() as Record<string, unknown>);
    });
    await signIn(page, `/${TENANT}/sql`);
    await page.getByTestId('resource-list-primary-action').first().click();
    await atPath(page, `/${TENANT}/sql/new`);
    await page.locator('#field-name').fill('ventes-snowflake');
    await choose(page, 'engine', 'Snowflake (compte externe)');
    await expect(page.locator('#field-host')).toHaveCount(0);
    await expect(page.locator('#field-port')).toHaveCount(0);
    await expect(page.locator('#field-sslMode')).toHaveCount(0);
    await page.locator('#field-account').fill('acme-prod');
    await page.locator('#field-computeWarehouse').fill('COMPUTE_WH');
    await page.locator('#field-role').fill('ANALYST');
    await page.locator('#field-database').fill('ANALYTICS');
    await page.locator('#field-schema').fill('PUBLIC');
    await page.locator('#field-username').fill('GRAAL_SERVICE');
    await expect(page.locator('#field-password')).toHaveAttribute('type', 'password');
    await choose(page, 'authentication', 'Paire de clés');
    await expect(page.locator('#field-password')).toHaveCount(0);
    await page.locator('#field-privateKey').fill(FAKE_KEY);
    await page.locator('#field-privateKey').blur();
    await shoot(page, 'snowflake-nouveau');
    await page.getByTestId('warehouse-form-submit').click();
    await atPath(page, /^\/energie-demo\/sql\/(?!new)[^/]+$/u);
    await expect(page.getByTestId('warehouse-summary')).toContainText('Snowflake');
    await shoot(page, 'snowflake-detail');

    expect(posted).toHaveLength(1);
    expect(posted[0]).toMatchObject({
      type: 'external',
      username: 'GRAAL_SERVICE',
      password: FAKE_KEY,
      options: {
        type: 'snowflake',
        account: 'acme-prod',
        port: 443,
        database: 'ANALYTICS',
        schema: 'PUBLIC',
        warehouse: 'COMPUTE_WH',
        role: 'ANALYST',
        authentication: 'key_pair',
      },
    });
    expect((posted[0]!['options'] as Record<string, unknown>)['host']).toBeUndefined();
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });

  test('DB2 sans le pilote d’IBM fourni par l’exploitant : 501 « fonction indisponible », sans rouge', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/sql/new`);
    await page.locator('#field-name').fill('compta-db2');
    await choose(page, 'engine', 'IBM DB2 (base externe)');
    await page.locator('#field-host').fill('db2.interne.example');
    await page.locator('#field-database').fill('BLUDB');
    await page.locator('#field-schema').fill('COMPTA');
    await page.locator('#field-username').fill('lecteur');
    await page.locator('#field-password').fill('valeur-factice');
    await choose(page, 'sslMode', 'Chiffré et certificat vérifié');
    await page.getByTestId('warehouse-form-submit').click();
    const failure = page.getByTestId('warehouse-form-error');
    await expect(failure).toHaveAttribute('data-kind', 'unavailable');
    await expect(page).toHaveURL((url) => url.pathname === `/${TENANT}/sql/new`);
    await shoot(page, 'db2-sans-pilote');
    // La seule trace console : la ressource du 501 attendu.
    expect(watch.resources.every((text) => text.includes('status of 501'))).toBe(true);
    expect(watch.errors).toEqual([]);
  });
});
