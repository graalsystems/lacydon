// SPDX-License-Identifier: Apache-2.0
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes de l'ADR 0096 (droits des ressources de données instanciables, 2026-10-27) : les boutons de
 * création des flux, entrepôts, buckets et couches du catalogue sont gardés par le MÊME vocabulaire,
 * `/<r>/create` sur le locataire — `/bucket/create` (plus `/bucket/edit`), `/catalog/create` (plus
 * `/catalog/edit`). Un administrateur les a armés ; un membre ordinaire
 * (`graal.mock.sans-admin`, comme le Tenant Member du backend) les voit grisés, avec le droit manquant.
 *
 * Definition of done : chaque route se rend sans une erreur de console et laisse une capture
 * `adr0096-*.png` dans `docs/porting/captures/`. Tout passe par MSW.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';

const SCREENS = [
  { name: 'flux', path: `/${TENANT}/streams`, permission: '/stream/create' },
  { name: 'entrepots', path: `/${TENANT}/sql`, permission: '/datawarehouse/create' },
  { name: 'buckets', path: `/${TENANT}/buckets`, permission: '/bucket/create' },
  { name: 'catalogue', path: `/${TENANT}/catalog`, permission: '/catalog/create' },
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

test.describe('ADR 0096 — créer une ressource de données', () => {
  for (const screen of SCREENS) {
    test(`${screen.name} : administrateur, « créer » armé sous ${screen.permission}`, async ({ page }) => {
      const errors = watchConsole(page);
      await signIn(page, screen.path);
      const action = page.getByTestId('resource-list-primary-action').first();
      await expect(action).toBeVisible();
      await expect(page.locator(`[data-permission-denied="${screen.permission}"]`)).toHaveCount(0);
      await expect(action).not.toHaveAttribute('aria-disabled', 'true');
      await shoot(page, `${screen.name}-admin`);
      expect(errors).toEqual([]);
    });

    test(`${screen.name} : membre ordinaire, « créer » grisé (${screen.permission} absent)`, async ({
      page,
    }) => {
      const errors = watchConsole(page);
      await page.addInitScript(() => sessionStorage.setItem('graal.mock.sans-admin', '1'));
      await signIn(page, screen.path);
      await expect(page.locator(`[data-permission-denied="${screen.permission}"]`).first()).toBeVisible();
      await shoot(page, `${screen.name}-membre`);
      expect(errors).toEqual([]);
    });
  }
});
