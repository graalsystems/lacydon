// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of the **Access** tab of the catalogue on the MSW mocks: rights of a table, a database and a
 * catalog, what is inherited from above, a member who may not share, and the refusal to read a table.
 * `GRAAL_SHOTS_DIR` keeps a screenshot of each screen.
 */
const TENANT = 'energie-demo';
const NAV = 'Navigation principale';
const TABLE = `/${TENANT}/catalog/iceberg/t_energie_demo/conso_temperature`;
const SHOTS = process.env['GRAAL_SHOTS_DIR'];

async function shoot(page: Page, name: string) {
  if (!SHOTS) return;
  mkdirSync(SHOTS, { recursive: true });
  await page.mouse.move(1439, 899);
  await page.evaluate(() => document.fonts.ready);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, fullPage: true, animations: 'disabled' });
}

async function signIn(page: Page, target: string) {
  const [path, query] = target.split('?', 2);
  await page.goto(`/login?returnTo=${encodeURIComponent(path!)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (query) {
    // `goto` reloads the whole application: wait for the shell again.
    await page.goto(target);
    await expect(page.getByRole('navigation', { name: NAV })).toBeVisible({ timeout: 30_000 });
  }
}

function consoleErrors(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error' && !message.text().startsWith('Failed to load resource'))
      errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

test('the rights of a table, of its database and of its catalog', async ({ page }) => {
  const errors = consoleErrors(page);
  await signIn(page, `${TABLE}?tab=access`);

  const own = page.getByTestId('catalog-access-own');
  await expect(own).toContainText('Claire');
  await expect(page.getByTestId('catalog-access-database')).toContainText('Catalog Contributor');
  await expect(page.getByTestId('catalog-access-layer')).toContainText('Catalog Owner');
  await expect(page.getByTestId('catalog-access-above')).toContainText('s’appliquent aussi à cette table');
  await shoot(page, 'access-table');

  await page.getByTestId('catalog-grant-open').click();
  const form = page.getByTestId('catalog-grant-form');
  await form.locator('#field-principalUser').click();
  await page.getByRole('option', { name: /Yanis/u }).click();
  await form.locator('#field-roleId').click();
  // Only the catalog roles are offered.
  await expect(page.getByRole('option')).toHaveCount(3);
  await page.getByRole('option', { name: 'Catalog Reader' }).click();
  await shoot(page, 'access-grant');
  await page.getByTestId('catalog-grant-form-submit').click();
  await expect(own).toContainText('Yanis');

  await page.getByRole('link', { name: /Voir les droits de la base/u }).click();
  await expect(page.getByTestId('catalog-database-detail')).toBeVisible();
  await expect(page.getByTestId('catalog-access-own')).toContainText('Droits sur cette base');
  await expect(page.getByTestId('catalog-access-layer')).toContainText('Catalog Owner');
  await shoot(page, 'access-database');

  await page.getByRole('link', { name: /Voir les droits du catalogue/u }).click();
  await expect(page.getByTestId('catalog-layer-detail')).toBeVisible();
  await expect(page.getByTestId('catalog-access-own')).toContainText('Droits sur ce catalogue');
  await shoot(page, 'access-catalog');
  expect(errors).toEqual([]);
});

test('a member who may not share reads their own rights, without any button', async ({ page }) => {
  const errors = consoleErrors(page);
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.no-admin', '1'));
  await signIn(page, `${TABLE}?tab=access`);

  const own = page.getByTestId('catalog-access-own');
  await expect(own).toContainText('Seuls les droits donnés à votre nom');
  await expect(own).toContainText('Camille');
  await expect(own).not.toContainText('Claire');
  await expect(page.getByTestId('catalog-grant-open')).toHaveCount(0);
  await expect(page.getByRole('button', { name: 'Révoquer' })).toHaveCount(0);
  await shoot(page, 'access-member');
  expect(errors).toEqual([]);
});

test('reading a table without the right says whom to ask', async ({ page }) => {
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.lake-read', 'refused'));
  await signIn(page, `${TABLE}?tab=preview`);
  await expect(page.getByTestId('resource-state-forbidden')).toContainText(
    'Vous n’avez pas le droit de lire cette table',
  );
  await shoot(page, 'refusal-preview');

  await page.goto(`/${TENANT}/sql/dwh_trino_conso/query?sql=SELECT%201`);
  await expect(page.getByTestId('sql-query-form')).toBeVisible({ timeout: 30_000 });
  await page.getByTestId('sql-query-form-submit').click();
  await expect(page.getByTestId('sql-query-form-error')).toContainText(
    'Vous n’avez pas le droit de lire une des tables de cette requête',
  );
  await shoot(page, 'refusal-query');
});
