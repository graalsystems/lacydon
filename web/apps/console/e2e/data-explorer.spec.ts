// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke of the data explorer (2026-11-05): open a table of a warehouse (columns, preview paginated
 * by 50, "Query" prefilled) and explore a stream (topics, partitions, latest messages, value
 * rendered as text). Everything goes through MSW. Screenshots `explorer-*.png` in `docs/porting/captures/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/porting/captures');
const ADMIN = 'graal-admin';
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
  await page.screenshot({ path: `${SHOTS}/explorer-${name}.png`, animations: 'disabled' });
}

// The query of a `returnTo` is not replayed after login (known trap of the console): log in
// on the path, then open the full URL.
async function signIn(page: Page, target: string) {
  const [path = target] = target.split('?');
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(ADMIN);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
  if (target !== path) await page.goto(target);
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('data explorer', () => {
  test('a warehouse table: columns, paginated preview, prefilled Requêter', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${ADMIN}/sql/dwh_pg_managed?tab=tables`);

    await page.getByRole('link', { name: 'Ouvrir la table raw.events' }).click();
    await expect(page.getByTestId('warehouse-table')).toBeVisible();
    await expect(page.getByTestId('warehouse-table-columns')).toContainText('libelle');
    const preview = page.getByTestId('warehouse-table-preview');
    // Exact cells: the concatenated text of row 5 ("line 5" then "18.5") contains "line 51".
    const cell = (text: string) => preview.getByRole('cell', { name: text, exact: true });
    await expect(cell('row 1')).toBeVisible();
    await expect(cell('row 51')).toHaveCount(0);
    await shoot(page, 'table');

    await page.getByTestId('warehouse-table-preview-next').click();
    await expect(cell('row 51')).toBeVisible();
    await expect(cell('row 1')).toHaveCount(0);

    await page.getByTestId('warehouse-table-query').click();
    await page.waitForURL((url) => url.searchParams.get('sql') !== null);
    expect(new URL(page.url()).searchParams.get('sql')).toBe('SELECT * FROM "raw"."events" LIMIT 100');
    expect(errors).toEqual([]);
  });

  test('a table of the lake on a dedicated Trino: read under its catalog, its schema and its name', async ({
    page,
  }) => {
    const statements: string[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && request.url().endsWith('/queries'))
        statements.push((request.postDataJSON() as { sql: string }).sql);
    });
    await signIn(page, `/${ADMIN}/sql/dwh_trino_conso?tab=tables`);

    const name = 'iceberg.t_energie_demo.conso_temperature';
    await page.getByRole('link', { name: `Ouvrir la table ${name}` }).click();
    await expect(page.getByTestId('warehouse-table-columns')).toContainText('libelle');
    await expect(
      page.getByTestId('warehouse-table-preview').getByRole('cell', { name: 'row 1', exact: true }),
    ).toBeVisible();
    const quoted = '"iceberg"."t_energie_demo"."conso_temperature"';
    expect(new Set(statements)).toEqual(new Set([`SHOW COLUMNS FROM ${quoted}`, `SELECT * FROM ${quoted}`]));

    await page.getByTestId('warehouse-table-query').click();
    await page.waitForURL((url) => url.searchParams.get('sql') !== null);
    expect(new URL(page.url()).searchParams.get('sql')).toBe(`SELECT * FROM ${quoted} LIMIT 100`);
  });

  test('a stream: topics, partitions, latest messages, value never rendered as HTML', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${ADMIN}/streams/str_measures_desks?tab=explore`);

    const topics = page.getByTestId('stream-topics');
    await expect(topics).toContainText('measurements.substations');
    await shoot(page, 'stream-topics');

    await page.getByRole('button', { name: 'Ouvrir le sujet measurements.substations' }).click();
    await expect(page.getByTestId('stream-partitions')).toBeVisible();
    const messages = page.getByTestId('stream-messages');
    await expect(messages).toContainText('PS-0042');
    // The HTML of a message is displayed as text: no element injected.
    await expect(messages).toContainText('<img src=x onerror="alert(1)">');
    await expect(messages.locator('img')).toHaveCount(0);
    await shoot(page, 'stream-messages');

    await page.getByTestId('stream-explore-back').click();
    await expect(page.getByTestId('stream-topics')).toBeVisible();
    expect(errors).toEqual([]);
  });
});
