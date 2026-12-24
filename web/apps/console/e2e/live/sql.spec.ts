// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test';
import { ensureShots, KC, ORIGIN, serveLiveEnv, shoot, watchConsole } from './live';

/**
 * Act 5, for real (ADR 0020 §5): `claire` queries the `entrepot-energie` warehouse of tenant
 * `energie-demo`, a schema of the PLATFORM Trino, and reads an Iceberg table loaded from the
 * Parquet files of `dev/data` (`dev/seed/warehouse.py`). No simulated data: real console, real API
 * (`POST /datawarehouses/{id}/queries`), real Trino on k3d, real Iceberg JDBC catalog.
 *
 * Identity: a tenant USER, not `platform-admin` — it is the warehouse RBAC
 * (`/datawarehouse/read`) that is measured. Variables (read from `dev/.env`, never written here):
 * `GRAAL_SQL_PASSWORD` (= `GRAAL_DEMO_PASSWORD`), optional `GRAAL_SQL_TENANT` (energie-demo) and
 * `GRAAL_SQL_USER` (claire). Without a password, the test skips itself.
 */
const TENANT = process.env['GRAAL_SQL_TENANT'] ?? 'energie-demo';
const USER = process.env['GRAAL_SQL_USER'] ?? 'claire';
const PASSWORD = process.env['GRAAL_SQL_PASSWORD'];
const WAREHOUSE = process.env['GRAAL_SQL_WAREHOUSE'] ?? 'entrepot-energie';
/** The schema of another tenant (`t_<tenant>`), whether it exists or not: the refusal precedes the read. */
const OTHER_SCHEMA = process.env['GRAAL_SQL_OTHER_SCHEMA'] ?? 't_graal_admin';

test.skip(!PASSWORD, 'GRAAL_SQL_PASSWORD not set: live SQL smoke test skipped');
test.beforeAll(ensureShots);

test('SQL live: a query on the tenant’s Iceberg table returns rows', async ({ page }) => {
  test.setTimeout(120_000);
  const { errors, resources } = watchConsole(page);
  await serveLiveEnv(page);
  // `defaultTenant` of the live env.js targets graal-admin: the login form receives the tenant.
  await page.goto(`${ORIGIN}/login?returnTo=${encodeURIComponent(`/${TENANT}/sql`)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await expect(page).toHaveURL(new RegExp(`^${KC.replace(/[.*+?^${}()|[\]\\]/gu, '\\$&')}/`, 'u'), {
    timeout: 30_000,
  });
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD ?? '');
  await page.locator('#kc-login').click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/sql`, { timeout: 30_000 });

  await page.getByTestId('warehouses-list').getByText(WAREHOUSE, { exact: true }).click();
  await page.getByTestId('warehouse-query').click();
  await page.waitForURL((url) => url.pathname.endsWith('/query'));

  // A write is not sent (console filter, before the server).
  await page.locator('#field-sql').fill('DROP TABLE temperature_quotidienne');
  await page.getByTestId('sql-query-form-submit').click();
  await expect(page.locator('#field-sql')).toHaveAttribute('aria-invalid', 'true');

  await page
    .locator('#field-sql')
    .fill(
      'SELECT region, count(*) AS days, round(avg(tmoy), 2) AS tmoy\nFROM temperature_quotidienne\nGROUP BY region\nORDER BY region',
    );
  await page.locator('#field-limit').fill('5');
  await page.getByTestId('sql-query-form-submit').click();
  await expect(page.getByTestId('sql-result')).toContainText('Bretagne', { timeout: 30_000 });
  await expect(page.getByTestId('sql-result-meta')).toContainText('5 lignes');
  // 13 metropolitan regions: the page of 5 is cut, and the screen says so.
  await expect(page.getByTestId('sql-result-meta')).toContainText('Résultat coupé à 5 lignes.');
  await shoot(page, 'live-sql-query');

  // ISOLATION: a table of ANOTHER tenant, named in full, is refused by the server
  // (DATAWAREHOUSE_QUERY_FORBIDDEN, ADR 0029) — the screen displays it, and no row comes out.
  const refusal = page.waitForResponse(
    (r) => r.url().endsWith('/queries') && r.request().method() === 'POST',
  );
  await page.locator('#field-sql').fill(`SELECT * FROM iceberg.${OTHER_SCHEMA}.temperature_quotidienne`);
  await page.getByTestId('sql-query-form-submit').click();
  const refused = await refusal;
  expect(refused.status()).toBeGreaterThanOrEqual(400);
  expect(refused.status()).toBeLessThan(500);
  expect(JSON.stringify(await refused.json())).toContain('DATAWAREHOUSE_QUERY_FORBIDDEN');
  await expect(page.getByTestId('sql-query-form-error')).toBeVisible();
  await shoot(page, 'live-sql-refusal-other-tenant');

  expect(errors).toEqual([]);
  // The only accepted load failure: the refusal above (Chromium logs every 4xx response).
  expect(resources.filter((r) => !/status of 4\d\d/u.test(r))).toEqual([]);
  expect(resources.length).toBeLessThanOrEqual(1);
});
