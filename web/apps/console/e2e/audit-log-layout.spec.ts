// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (!message.text().startsWith('Failed to load resource')) errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

/** The audit log at the two laptop widths: its title whole, the result of each action on screen. */
const TENANT = 'energie-demo';

for (const width of [1440, 1280])
  test(`at ${width} px the title is whole and the result is visible without scrolling`, async ({ page }) => {
    const watch = watchConsole(page);
    await page.setViewportSize({ width, height: 800 });
    const path = `/${TENANT}/audit-trail`;
    await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
    await page.getByLabel('Organisation').fill(TENANT);
    await page.getByRole('button', { name: 'Continuer' }).click();
    await page.waitForURL((url) => url.pathname === path);
    const list = page.getByTestId('audit-actions-list');
    const title = list.getByRole('heading', { level: 1 });
    await expect(title).toBeVisible();
    await expect(list.locator('[data-audit-result]').first()).toBeVisible();
    expect(await title.evaluate((node) => node.scrollWidth <= node.clientWidth)).toBe(true);
    for (const badge of await list.locator('[data-audit-result]').all()) {
      const box = await badge.boundingBox();
      expect(box!.x + box!.width).toBeLessThanOrEqual(width);
    }
    await expect(list.getByTestId('audit-external-ref')).toContainText('Requête du moteur');
    await expect(list.getByText('jeton personnel pt_1')).toBeVisible();
    expect(watch).toEqual([]);
  });
