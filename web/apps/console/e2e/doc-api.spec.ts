// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Interactive API documentation (decision D3 of 2026-10-27): the two access paths of the
 * console — user menu and ⌘K palette, "Help" group — lead to `/$tenant/api-docs`. In mock
 * mode (MSW), graal-api is not there: the screen says "feature unavailable" instead of embedding the
 * console in its own frame. The graal-api page itself (embedded Swagger UI, no external
 * URL) is tested against the real graal-api by `e2e/live/doc-api.spec.ts`.
 *
 * Definition of done: no console error, screenshot `doc-api-*.png` in `docs/porting/captures/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';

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
  await page.screenshot({ path: `${SHOTS}/doc-api-${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('user menu → API documentation: the screen exists, unavailable in mock mode', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/preferences`);
  await page.getByRole('button', { name: 'Menu utilisateur' }).click();
  await page.getByTestId('user-menu-api-docs').click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/api-docs`);
  const screen = page.getByTestId('api-docs');
  await expect(screen.getByRole('heading', { name: 'Documentation de l’API', level: 1 })).toBeVisible();
  await expect(screen.getByTestId('resource-state-unavailable')).toBeVisible();
  // Never a frame to /api/v1/docs in mock mode: Vite would serve the console itself there.
  await expect(page.getByTestId('api-docs-frame')).toHaveCount(0);
  await shoot(page, 'mockup');
  expect(errors).toEqual([]);
});

test('⌘K palette → “Aide” group → “Documentation de l’API”', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/preferences`);
  await page.keyboard.press('ControlOrMeta+k');
  await expect(page.getByRole('dialog')).toBeVisible();
  await page.getByRole('combobox').fill('API');
  await expect(page.getByTestId('palette-api-docs')).toBeVisible();
  await shoot(page, 'palette');
  await page.getByTestId('palette-api-docs').click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/api-docs`);
  await expect(page.getByTestId('api-docs')).toBeVisible();
  expect(errors).toEqual([]);
});

test('in English: "API documentation"', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/preferences`);
  await page.getByTestId('preferences-language-en').click();
  await page.getByRole('button', { name: 'User menu' }).click();
  await expect(page.getByTestId('user-menu-api-docs')).toHaveText('API documentation');
  await page.getByTestId('user-menu-api-docs').click();
  await expect(page.getByRole('heading', { name: 'API documentation', level: 1 })).toBeVisible();
  // Back to French for the following specs (the language is kept in this browser).
  await page.evaluate(() => window.localStorage.removeItem('graal.lang'));
  expect(errors).toEqual([]);
});
