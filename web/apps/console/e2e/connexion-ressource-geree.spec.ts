// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke de l'ADR 0108 (2026-11-04) : une ressource de données GÉRÉE et la connexion que graal crée pour
 * elle sont liées dans les deux sens.
 *
 *   - le détail de la base gérée `dwh_pg_geree` montre sa connexion (`connection_id`), par son NOM, et y mène ;
 *   - le détail de la connexion montre l'entrepôt qu'elle désigne (`data_warehouse_id`), le badge « gérée »,
 *     le TLS épinglé, la note « gérée par graal », et ne propose pas de la supprimer.
 *
 * Tout passe par MSW. Captures `connexion-geree-*.png` dans `docs/porting/captures/`. Aucune erreur de console.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
const ADMIN = 'graal-admin';
const NAV = 'Navigation principale';
const CONNECTION = `/${ADMIN}/projects/prj_conso/connections/cnx_pg_referentiel`;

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
  await page.screenshot({ path: `${SHOTS}/connexion-geree-${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(ADMIN);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target.split('?')[0]);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('connexion d’une ressource gérée (ADR 0108)', () => {
  test('la base gérée mène à sa connexion, la connexion mène à la base', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${ADMIN}/sql/dwh_pg_geree`);

    const link = page.getByTestId('warehouse-connection').getByRole('link');
    await expect(link).toHaveText('referentiel-pg');
    await shoot(page, 'entrepot');
    await link.click();
    await page.waitForURL((url) => url.pathname === CONNECTION);

    const resource = page.getByTestId('connection-resource');
    await expect(resource.getByRole('link', { name: 'referentiel-pg' })).toBeVisible();
    await expect(page.getByTestId('connection-tls-pinned')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Supprimer' })).toHaveCount(0);
    await shoot(page, 'connexion');

    await resource.getByRole('link', { name: 'referentiel-pg' }).click();
    await page.waitForURL((url) => url.pathname === `/${ADMIN}/sql/dwh_pg_geree`);
    expect(errors).toEqual([]);
  });

  test('la définition d’une connexion gérée dit qu’elle appartient à graal', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, CONNECTION);
    await page.getByRole('tab', { name: 'Définition' }).click();
    await expect(page.getByTestId('connection-managed-note')).toBeVisible();
    expect(errors).toEqual([]);
  });
});
