// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Documentation interactive de l'API (décision D3 du 2026-10-27) : les deux chemins d'accès de la
 * console — menu utilisateur et palette ⌘K, groupe « Aide » — mènent à `/$tenant/api-docs`. En mode
 * maquette (MSW), graal-api n'est pas là : l'écran dit « fonction indisponible » au lieu d'embarquer la
 * console dans son propre cadre. La page de graal-api elle-même (Swagger UI embarqué, aucune URL
 * externe) est éprouvée contre le vrai graal-api par `e2e/live/doc-api.spec.ts`.
 *
 * Definition of done : aucune erreur de console, capture `doc-api-*.png` dans `docs/porting/captures/`.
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

test('menu utilisateur → Documentation de l’API : l’écran existe, indisponible en maquette', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/preferences`);
  await page.getByRole('button', { name: 'Menu utilisateur' }).click();
  await page.getByTestId('user-menu-api-docs').click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/api-docs`);
  const screen = page.getByTestId('api-docs');
  await expect(screen.getByRole('heading', { name: 'Documentation de l’API', level: 1 })).toBeVisible();
  await expect(screen.getByTestId('resource-state-unavailable')).toBeVisible();
  // Jamais un cadre vers /api/v1/docs en maquette : Vite y servirait la console elle-même.
  await expect(page.getByTestId('api-docs-frame')).toHaveCount(0);
  await shoot(page, 'maquette');
  expect(errors).toEqual([]);
});

test('palette ⌘K → groupe Aide → Documentation de l’API', async ({ page }) => {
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

test('en anglais : « API documentation »', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `/${TENANT}/preferences`);
  await page.getByTestId('preferences-language-en').click();
  await page.getByRole('button', { name: 'User menu' }).click();
  await expect(page.getByTestId('user-menu-api-docs')).toHaveText('API documentation');
  await page.getByTestId('user-menu-api-docs').click();
  await expect(page.getByRole('heading', { name: 'API documentation', level: 1 })).toBeVisible();
  // Retour au français pour les specs suivantes (la langue est gardée dans ce navigateur).
  await page.evaluate(() => window.localStorage.removeItem('graal.lang'));
  expect(errors).toEqual([]);
});
