// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';

/**
 * A password typed in "New connection" must reach the platform as the base64 of its bytes: the
 * platform opens the secret of a connection. The mock, like the backend, refuses a secret that is not
 * base64 when the connection is tested. Also the replacement of that value on the secret's page.
 */
const TENANT = 'energie-demo';
const CONNECTIONS = `/${TENANT}/projects/prj_conso/connections`;
/** Not base64 as typed, beyond Latin-1, with spaces at both ends. */
const PASSWORD = ' S3cret-pàss € 🔑 ';

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

async function choose(page: Page, field: string, option: string) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option, exact: true }).click();
}

const decoded = (data: string) => Buffer.from(data, 'base64').toString('utf8');

test('a typed password: the connection created with it passes its test, then after replacement', async ({
  page,
}) => {
  await signIn(page, `${CONNECTIONS}/new`);
  await page.locator('#field-name').fill('pg-typed');
  await page.locator('#field-host').fill('pg.energie-demo.internal');
  await page.locator('#field-database').fill('conso');
  await page.locator('#field-username').fill('reader');
  await choose(page, 'secretMode', 'Créer le secret ici');
  await page.locator('#field-secretName').fill('PG_TYPED');
  await page.locator('#field-secretValue').fill(PASSWORD);
  const created = page.waitForRequest(
    (request) => request.method() === 'POST' && new URL(request.url()).pathname.endsWith('/secrets'),
  );
  await page.getByTestId('connection-form-submit').click();
  const body = (await created).postDataJSON() as { data: string };
  expect(decoded(body.data)).toBe(PASSWORD);
  await page.waitForURL((url) => /\/connections\/cnx_\d+$/u.test(url.pathname));
  const connection = new URL(page.url()).pathname;

  await page.getByTestId('tab-test').click();
  await page.getByTestId('connection-test-run').click();
  await expect(page.getByTestId('connection-test-result')).toContainText('Joignable');

  // The secret of the connection: its page says the value is encoded, and the replacement is.
  await page.getByTestId('tab-summary').click();
  await page.getByTestId('connection-summary').getByRole('link', { name: 'PG_TYPED' }).click();
  await page.getByTestId('tab-value').click();
  await expect(page.getByTestId('secret-writing')).toContainText('encodée en base64');
  await page.locator('#field-value').fill('Autre-mot-de-passe é');
  const patched = page.waitForRequest((request) => request.method() === 'PATCH');
  await page.getByTestId('secret-rotate-submit').click();
  const operations = (await patched).postDataJSON() as { value: string }[];
  expect(decoded(operations[0]?.value ?? '')).toBe('Autre-mot-de-passe é');
  await expect(page.locator('#field-value')).toHaveValue('');

  // Back to the connection in the application: a reload would lose the mock's state.
  for (let step = 0; step < 6 && new URL(page.url()).pathname !== connection; step += 1) {
    await page.goBack();
  }
  await page.getByTestId('tab-test').click();
  await page.getByTestId('connection-test-run').click();
  await expect(page.getByTestId('connection-test-result')).toContainText('Joignable');
});
