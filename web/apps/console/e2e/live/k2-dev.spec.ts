// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';
import { LIVE, LIVE_TIMEOUT, ORIGIN, signInLive, TENANT, watchConsole } from './live';

/**
 * Console of lot K2 of ADR 0114 against the REAL dev API (`dev/smoke/k2-dev.sh`, step 7): the "Realms" tab of
 * `/$tenant/kerberos` (the managed KDC's realm as a projection, the declared realm of the proof) and the list
 * of a project's identities (keytab and managed), read by a temporary Tenant Administrator user. The script sets
 * up the state (KDC, realm, project, identities) and the variables, then deletes everything:
 *
 *   GRAAL_K2D_PROJECT, GRAAL_K2D_REALM_MANAGED, GRAAL_K2D_REALM_DECLARE, GRAAL_K2D_LABEL,
 *   GRAAL_LIVE_ORIGIN=https://app.dev.graal.systems, GRAAL_KC_URL, GRAAL_LIVE_TENANT, GRAAL_LIVE_REALM,
 *   GRAAL_KC_USER, GRAAL_KC_PASSWORD
 *
 * Without `GRAAL_K2D_PROJECT`, the test skips itself. Console errors are collected; the "Failed to load resource"
 * (4xx/5xx) ones are counted separately and must be absent too. Real captures `docs/design/routes/k2-dev-*.png`.
 */
test.skip(
  !LIVE || !process.env['GRAAL_K2D_PROJECT'],
  'GRAAL_KC_PASSWORD ou GRAAL_K2D_PROJECT absent : smoke live sauté',
);

const SHOTS = resolve(import.meta.dirname, '../../../../../docs/design/routes');
const PROJECT = process.env['GRAAL_K2D_PROJECT'] ?? '';
const REALM_MANAGED = process.env['GRAAL_K2D_REALM_MANAGED'] ?? '';
const REALM_DECLARE = process.env['GRAAL_K2D_REALM_DECLARE'] ?? '';
const LABEL = process.env['GRAAL_K2D_LABEL'] ?? '';

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

/** The 4xx/5xx responses seen by the page, named (method, path): Chromium does not say which in the console. */
function watchFailures(page: Page): string[] {
  const failed: string[] = [];
  page.on('response', (response) => {
    // The 404 of `GET /domains/<host>` is the login page's lookup of a custom domain (app.dev is not
    // one): it precedes any session and comes from no K2 screen, it is counted separately (see `resources`).
    const path = new URL(response.url()).pathname;
    if (response.status() >= 400 && !path.startsWith('/api/v1/domains/'))
      failed.push(`${response.status()} ${response.request().method()} ${new URL(response.url()).pathname}`);
  });
  return failed;
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/k2-dev-${name}.png`, animations: 'disabled', fullPage: true });
}

test.describe('K2 on dev: Kerberos realms and identities, real API', () => {
  test('Realms tab: projection of the managed KDC and declared realm', async ({ page }) => {
    const watch = watchConsole(page);
    const failed = watchFailures(page);
    await signInLive(page, `/${TENANT}/kerberos?tab=realms`);
    await expect(page.getByTestId('tab-realms')).toHaveAttribute('data-state', 'active', {
      timeout: LIVE_TIMEOUT,
    });
    const list = page.getByTestId('kerberos-realms-list');
    await expect(list).toContainText(REALM_MANAGED, { timeout: LIVE_TIMEOUT });
    await expect(list.locator('[data-managed="true"]')).toHaveCount(1);
    await expect(list).toContainText(REALM_DECLARE);
    await expect(list).toContainText('kdc.example.com:88');
    await shoot(page, 'realms');
    expect(watch.errors).toEqual([]);
    expect(failed).toEqual([]);
    // "Failed to load resource": only the 404s of the login page's domain lookup are accepted (at most 2).
    expect(watch.resources.length).toBeLessThanOrEqual(2);
  });

  test('list of the project’s identities: keytab and managed, detail', async ({ page }) => {
    const watch = watchConsole(page);
    const failed = watchFailures(page);
    const list = `/${TENANT}/projects/${PROJECT}/kerberos-identities`;
    await signInLive(page, list);
    const table = page.getByTestId('kerberos-identities-list');
    await expect(table).toContainText(`keytab-${LABEL}`, { timeout: LIVE_TIMEOUT });
    await expect(table).toContainText(`managed-${LABEL}`);
    await expect(table).toContainText(REALM_MANAGED);
    await expect(table.getByRole('row').filter({ hasText: `keytab-${LABEL}` })).toContainText('Keytab');
    await shoot(page, 'identities');
    await table
      .getByRole('link', { name: `keytab-${LABEL}` })
      .first()
      .click();
    await page.waitForURL((url) => url.href.startsWith(`${ORIGIN}${list}/`));
    await expect(page.getByTestId('identity-summary')).toContainText(REALM_DECLARE, {
      timeout: LIVE_TIMEOUT,
    });
    await expect(page.getByTestId('identity-used-by')).toContainText(`hdfs-kt-${LABEL}`);
    await shoot(page, 'identity-detail');
    expect(watch.errors).toEqual([]);
    expect(failed).toEqual([]);
    // "Failed to load resource": only the 404s of the login page's domain lookup are accepted (at most 2).
    expect(watch.resources.length).toBeLessThanOrEqual(2);
  });
});
