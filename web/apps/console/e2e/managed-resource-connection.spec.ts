// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke of ADR 0108 (2026-11-04): a MANAGED data resource and the connection that graal creates for
 * it are linked in both directions.
 *
 *   - the detail of the managed database `dwh_pg_managed` shows its connection (`connection_id`), by its NAME, and leads to it;
 *   - the detail of the connection shows the warehouse it designates (`data_warehouse_id`), the "managed" badge,
 *     the pinned TLS, the "managed by graal" note, and does not offer to delete it.
 *
 * Everything goes through MSW. Screenshots `connection-managed-*.png` in `docs/porting/captures/`. No console error.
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
  await page.screenshot({ path: `${SHOTS}/connection-managed-${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(ADMIN);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target.split('?')[0]);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('connection of a managed resource (ADR 0108)', () => {
  test('the managed database leads to its connection, the connection leads to the database', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${ADMIN}/sql/dwh_pg_managed`);

    const link = page.getByTestId('warehouse-connection').getByRole('link');
    await expect(link).toHaveText('referentiel-pg');
    await shoot(page, 'warehouse');
    await link.click();
    await page.waitForURL((url) => url.pathname === CONNECTION);

    const resource = page.getByTestId('connection-resource');
    await expect(resource.getByRole('link', { name: 'referentiel-pg' })).toBeVisible();
    await expect(page.getByTestId('connection-tls-pinned')).toBeVisible();
    await expect(page.getByRole('button', { name: 'Supprimer' })).toHaveCount(0);
    await shoot(page, 'connection');

    await resource.getByRole('link', { name: 'referentiel-pg' }).click();
    await page.waitForURL((url) => url.pathname === `/${ADMIN}/sql/dwh_pg_managed`);
    expect(errors).toEqual([]);
  });

  test('the definition of a managed connection says it belongs to graal', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, CONNECTION);
    await page.getByRole('tab', { name: 'Définition' }).click();
    await expect(page.getByTestId('connection-managed-note')).toBeVisible();
    expect(errors).toEqual([]);
  });
});
