// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';

/**
 * A private key pasted as a secret keeps its lines (an `<input>` alone drops them), stays masked,
 * and a password stays on its single line.
 */
const TENANT = 'energie-demo';
const CONNECTIONS = `/${TENANT}/projects/prj_conso/connections`;
/** Not a key: the shape of one, built from pieces. */
const PEM = `${[
  ['-----BEGIN', 'PRIVATE KEY-----'].join(' '),
  ...Array.from({ length: 8 }, () => 'x'.repeat(64)),
  ['-----END', 'PRIVATE KEY-----'].join(' '),
].join('\n')}\n`;

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

async function paste(page: Page, selector: string, text: string) {
  await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
  await page.evaluate((content) => navigator.clipboard.writeText(content), text);
  await page.locator(selector).press('ControlOrMeta+v');
}

const secretPosted = (page: Page) =>
  page.waitForRequest(
    (request) => request.method() === 'POST' && new URL(request.url()).pathname.endsWith('/secrets'),
  );

/** What the page holds apart from the value of its controls, and what it stored. */
const everythingWritten = (page: Page) =>
  page.evaluate(
    () =>
      document.documentElement.outerHTML +
      JSON.stringify({ ...localStorage }) +
      JSON.stringify({ ...sessionStorage }) +
      location.href,
  );

test('an SFTP connection created with a pasted key sends all its lines', async ({ page }) => {
  const logged: string[] = [];
  page.on('console', (message) => logged.push(message.text()));
  await signIn(page, `${CONNECTIONS}/new`);
  await page.locator('#field-name').fill('sftp-key');
  await page.locator('#field-type').click();
  await page.getByRole('option', { name: 'SFTP', exact: true }).click();
  await page.locator('#field-host').fill('sftp.energie-demo.internal');
  await page.locator('#field-username').fill('reader');
  await page.locator('#field-secretMode').click();
  await page.getByRole('option', { name: 'Créer le secret ici', exact: true }).click();
  await page.locator('#field-secretName').fill('SFTP_KEY');

  await paste(page, '#field-secretValue', PEM);
  const key = page.locator('textarea#field-secretValue');
  await expect(key).toHaveValue(PEM);
  await expect(key).toBeFocused();
  await expect(key).toHaveCSS('-webkit-text-security', 'disc');
  await expect(page.getByText('10 lignes')).toBeVisible();
  expect(await everythingWritten(page)).not.toContain('xxxxxxxx');

  const created = secretPosted(page);
  await page.getByTestId('connection-form-submit').click();
  const body = (await created).postDataJSON() as { data: string };
  expect(Buffer.from(body.data, 'base64').toString('utf8')).toBe(PEM);
  await page.waitForURL((url) => /\/connections\/cnx_\d+$/u.test(url.pathname));
  expect(logged.join('\n')).not.toContain('xxxxxxxx');
});

test('a secret typed on one line is submitted by Enter; several lines are not stripped', async ({ page }) => {
  await signIn(page, `/${TENANT}/secrets/new`);
  await page.locator('#field-name').fill('JOB_KEY');

  await paste(page, '#field-value', PEM);
  await expect(page.locator('textarea#field-value')).toHaveValue(PEM);
  // A job reads this one on a single line: said, instead of joining the lines.
  await page.getByTestId('secret-form-submit').click();
  await expect(page.getByRole('alert')).toContainText('sur une seule ligne');
  expect(await page.getByRole('alert').textContent()).not.toContain('xxxxxxxx');

  await page.locator('textarea#field-value').fill('');
  const single = page.locator('input#field-value');
  await expect(single).toBeFocused();
  await paste(page, '#field-value', 'dummy-value\n');
  await expect(single).toHaveValue('dummy-value');
  const created = secretPosted(page);
  await single.press('Enter');
  expect(((await created).postDataJSON() as { data: string }).data).toBe('dummy-value');
});
