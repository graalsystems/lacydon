// SPDX-License-Identifier: Apache-2.0
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of ADR 0096 (permissions of instantiable data resources, 2026-10-27): the creation
 * buttons of streams, warehouses, buckets and catalog layers are guarded by the SAME vocabulary,
 * `/<r>/create` on the tenant — `/bucket/create` (no longer `/bucket/edit`), `/catalog/create` (no longer
 * `/catalog/edit`). An administrator has them enabled; an ordinary member
 * (`graal.mock.no-admin`, like the backend’s Tenant Member) sees them grayed out, with the missing permission.
 *
 * Definition of done: each route renders without a console error and leaves a screenshot
 * `adr0096-*.png` in `docs/porting/captures/`. Everything goes through MSW.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';

const SCREENS = [
  { name: 'streams', path: `/${TENANT}/streams`, permission: '/stream/create' },
  { name: 'warehouses', path: `/${TENANT}/sql`, permission: '/datawarehouse/create' },
  { name: 'buckets', path: `/${TENANT}/buckets`, permission: '/bucket/create' },
  { name: 'catalog', path: `/${TENANT}/catalog`, permission: '/catalog/create' },
] as const;

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/adr0096-${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.describe('ADR 0096 — create a data resource', () => {
  for (const screen of SCREENS) {
    test(`${screen.name}: administrator, “create” enabled with ${screen.permission}`, async ({ page }) => {
      const errors = watchConsole(page);
      await signIn(page, screen.path);
      const action = page.getByTestId('resource-list-primary-action').first();
      await expect(action).toBeVisible();
      await expect(page.locator(`[data-permission-denied="${screen.permission}"]`)).toHaveCount(0);
      await expect(action).not.toHaveAttribute('aria-disabled', 'true');
      await shoot(page, `${screen.name}-admin`);
      expect(errors).toEqual([]);
    });

    test(`${screen.name}: ordinary member, “create” grayed out (${screen.permission} missing)`, async ({
      page,
    }) => {
      const errors = watchConsole(page);
      await page.addInitScript(() => sessionStorage.setItem('graal.mock.no-admin', '1'));
      await signIn(page, screen.path);
      await expect(page.locator(`[data-permission-denied="${screen.permission}"]`).first()).toBeVisible();
      await shoot(page, `${screen.name}-member`);
      expect(errors).toEqual([]);
    });
  }
});
