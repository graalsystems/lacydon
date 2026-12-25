// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test';

/**
 * A console built with the sample module (`e2e/fixtures/console-module`): its entry is in the
 * sidebar, its page opens, its tab shows on a catalog table. No console error.
 */
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';

test('add-on module: sidebar entry, page and table tab', async ({ page }) => {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  await page.addInitScript(() =>
    localStorage.setItem(
      'graal.mock.modules',
      JSON.stringify([{ id: 'sample', features: ['reports', 'table-facts'] }]),
    ),
  );

  await page.goto(`/login?returnTo=${encodeURIComponent(`/${TENANT}/catalog`)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  const nav = page.getByRole('navigation', { name: NAV });
  await nav.getByRole('link', { name: 'Rapports témoins' }).click();

  await expect(page).toHaveURL(`/${TENANT}/modules/sample/reports`);
  await expect(page.getByTestId('sample-where')).toHaveText(`${TENANT}:`);
  // A class only the module uses: Tailwind has scanned its folder.
  await expect(page.getByTestId('sample-page')).toHaveCSS('max-width', '437px');

  await page.goto(`/${TENANT}/modules/sample/reports/42`);
  await expect(page.getByTestId('sample-where')).toHaveText(`${TENANT}:42`);

  await page.goto(`/${TENANT}/modules/sample/nothing`);
  await expect(page.getByTestId('resource-state-not-found')).toBeVisible();

  await page.goto(`/${TENANT}/catalog/raw/energie_demo/eco2mix?tab=module:sample:facts`);
  await expect(page.getByTestId('sample-tab')).toContainText('raw.energie_demo.eco2mix');

  expect(errors).toEqual([]);
});
