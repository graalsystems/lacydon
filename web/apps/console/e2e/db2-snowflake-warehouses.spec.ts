// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * ADR 0094 (2026-10-27): DB2 and Snowflake in "New warehouse".
 *
 * - Snowflake is declared by its ACCOUNT: no host, port or encryption to choose (always verified
 *   HTTPS); key pair authentication replaces the password with the PEM private key.
 * - DB2 is declared like the other databases; the mock reproduces an installation whose operator has
 *   not supplied IBM’s driver: 501 `datawarehouse.driver.db2`, displayed as "feature unavailable",
 *   without red. The only console trace tolerated is the resource of THIS 501.
 *
 * Screenshots `warehouses-*.png` in `docs/porting/captures/`. Everything goes through MSW.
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
  await page.screenshot({ path: `${SHOTS}/warehouses-${name}.png`, animations: 'disabled', fullPage: true });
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

/** A demo key: the PEM form, not a real key (the mock does not read it). */
const FAKE_KEY =
  ['-----BEGIN', 'PRIVATE KEY-----'].join(' ') +
  '\nQ0xFLUZBQ1RJQ0UtREVNTw==\n' +
  ['-----END', 'PRIVATE KEY-----'].join(' ');

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('DB2 and Snowflake warehouses (ADR 0094)', () => {
  test('Snowflake with key pair: account, compute warehouse, role; no host or encryption', async ({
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
    // Pasted: the field is a masked single line until a text of several lines reaches it.
    await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
    await page.evaluate((key) => navigator.clipboard.writeText(key), FAKE_KEY);
    await page.locator('#field-privateKey').press('ControlOrMeta+v');
    await expect(page.locator('#field-privateKey')).toHaveValue(FAKE_KEY);
    await page.locator('#field-privateKey').blur();
    await shoot(page, 'snowflake-new');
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

  test('DB2 without the IBM driver provided by the operator: 501 “fonction indisponible”, without red', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await signIn(page, `/${TENANT}/sql/new`);
    await page.locator('#field-name').fill('accounting-db2');
    await choose(page, 'engine', 'IBM DB2 (base externe)');
    await page.locator('#field-host').fill('db2.internal.example');
    await page.locator('#field-database').fill('BLUDB');
    await page.locator('#field-schema').fill('ACCOUNTING');
    await page.locator('#field-username').fill('reader');
    await page.locator('#field-password').fill('dummy-value');
    await choose(page, 'sslMode', 'Chiffré et certificat vérifié');
    await page.getByTestId('warehouse-form-submit').click();
    const failure = page.getByTestId('warehouse-form-error');
    await expect(failure).toHaveAttribute('data-kind', 'unavailable');
    await expect(failure).toContainText('Le pilote IBM DB2 n’est pas installé.');
    await expect(failure).not.toContainText('datawarehouse.driver');
    await expect(page).toHaveURL((url) => url.pathname === `/${TENANT}/sql/new`);
    await shoot(page, 'db2-without-driver');
    // The only console trace: the resource of the expected 501.
    expect(watch.resources.every((text) => text.includes('status of 501'))).toBe(true);
    expect(watch.errors).toEqual([]);
  });

  test('a declared kind without its driver: the button is disabled, with the reason next to it', async ({
    page,
  }) => {
    const watch = watchConsole(page);
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.kind-without-driver', '1'));
    await signIn(page, `/${TENANT}/sql/new`);
    await page.locator('#field-name').fill('sample');
    await expect(page.getByTestId('warehouse-form-submit')).toBeEnabled();
    await choose(page, 'engine', 'Sample DB');
    await expect(page.getByTestId('warehouse-form-submit')).toBeDisabled();
    await expect(page.getByRole('status').filter({ hasText: 'Sample DB' })).toContainText(
      'n’est pas installé',
    );
    // The module's instruction stays in English, on a line of its own.
    await expect(page.locator('#field-engine-help')).toHaveText(
      /installé\.\nPut sample\.jar in the drivers directory/u,
      { useInnerText: true },
    );
    await expect(page.locator('#field-port-help')).toHaveText('Vide : 7000.');
    await shoot(page, 'kind-without-driver');
    expect(watch.errors).toEqual([]);
    expect(watch.resources).toEqual([]);
  });
});
