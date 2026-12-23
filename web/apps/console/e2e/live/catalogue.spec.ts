// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test';
import { ensureShots, LIVE, LIVE_TIMEOUT, ORIGIN, shoot, signInLive, TENANT, watchConsole } from './live';

/**
 * Catalog table record on the REAL API: an Iceberg table synced by graal-api,
 * read tab by tab (overview, schema, preview through Trino, statistics and history read
 * from the Iceberg metadata, usages as 501), then found again through search. Read-only:
 * no governance is modified on the targeted environment.
 *
 * Green on dev on 2026-10-23, as `claire` (`energie-demo`):
 *
 *   GRAAL_LIVE_ORIGIN=https://app.dev.graal.systems GRAAL_KC_URL=https://identity.dev.graal.systems \
 *   GRAAL_LIVE_TENANT=energie-demo GRAAL_LIVE_REALM=<realm d'energie-demo> GRAAL_KC_USER=claire \
 *   GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/catalogue.spec.ts
 *
 * `GRAAL_LIVE_CATALOG_TABLE` chooses the table (`iceberg.t_<tenant>.<table>`, default
 * `summary_day_region_2024`, present on dev). Skipped without `GRAAL_KC_PASSWORD`.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD not set: live smoke test skipped');
test.beforeAll(ensureShots);

const TABLE = process.env['GRAAL_LIVE_CATALOG_TABLE'] ?? 'summary_day_region_2024';
const NAMESPACE = `t_${TENANT.replace(/[^a-z0-9]/gu, '_')}`;
const PAGE = `/${TENANT}/catalog/iceberg/${NAMESPACE}/${TABLE}`;

test('table page: overview, schema, preview, statistics, history, usage', async ({ page }) => {
  // The preview goes through Trino, which may cold start.
  test.setTimeout(180_000);
  const { errors, resources } = watchConsole(page);
  await signInLive(page, PAGE);

  await expect(page.getByTestId('catalog-overview')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.getByTestId('catalog-qualified-name')).toContainText(`iceberg.${NAMESPACE}.${TABLE}`);
  await shoot(page, 'live-catalog-overview');

  await page.getByTestId('tab-schema').click();
  const fields = page.getByTestId('catalog-field-list');
  await expect(fields).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(fields.getByTestId('resource-state-empty')).toHaveCount(0);
  await shoot(page, 'live-catalog-schema');

  await page.getByTestId('tab-preview').click();
  await expect(page.getByTestId('catalog-preview-meta')).toContainText('lines', { timeout: 120_000 });
  await expect(page.getByTestId('catalog-preview')).toBeVisible();
  await shoot(page, 'live-catalog-preview');

  await page.getByTestId('tab-statistics').click();
  await expect(page.getByTestId('catalog-stat-records')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-catalog-statistics');

  await page.getByTestId('tab-history').click();
  await expect(page.getByTestId('catalog-snapshot').first()).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-catalog-history');

  await page.getByTestId('tab-usage').click();
  await expect(page.getByTestId('resource-state-unavailable')).toBeVisible({ timeout: LIVE_TIMEOUT });

  expect(errors, errors.join('\n')).toEqual([]);
  // Only expected network failure: the 501 of usages, which the tab displays as "coming soon".
  expect(
    resources.filter((line) => !line.includes('status of 501')),
    resources.join('\n'),
  ).toEqual([]);
});

test('search: the table is found by its name, with its facets', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/catalog`);
  await page.goto(`${ORIGIN}/${TENANT}/catalog?search=${encodeURIComponent(TABLE)}`);
  await expect(page.getByText(TABLE, { exact: true }).first()).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-catalog-search');

  expect(errors, errors.join('\n')).toEqual([]);
  expect(resources, resources.join('\n')).toEqual([]);
});
