// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes of the "functions and exports" lot of the low-code editor (2026-10-27): the four boxes
 * added (deduplication by key, regular expression, date reading, splitting into slices),
 * sliding and offset windows, and export to Polars and DuckDB SQL.
 *
 * Definition of done of the repository: no console error, screenshots `functions-exports-*.png` in
 * `docs/design/routes/`. Everything goes through MSW.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const EDITOR = `/${TENANT}/editor/gph_conso`;

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return { errors };
}

async function shoot(page: Page, name: string) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page) {
  await page.goto(`/login?returnTo=${encodeURIComponent(EDITOR)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === EDITOR);
  await expect(page.getByTestId('editor-canvas')).toBeVisible();
}

async function pick(page: Page, field: string, option: string) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option, exact: true }).click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('low-code editor — functions and exports (2026-10-27)', () => {
  test('the four blocks of the lot and their forms', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page);
    for (const id of ['deduplicate', 'regex', 'dateParse', 'bin'])
      await expect(page.getByTestId(`editor-add-${id}`)).toBeVisible();
    const properties = page.getByTestId('editor-properties');

    await page.getByTestId('editor-add-deduplicate').click();
    await expect(properties).toContainText('Dédoublonner par clé');
    await expect(properties).toContainText('Ligne gardée');

    // Regular expression: "Group" to extract, "Replace with" to replace.
    await page.getByTestId('editor-add-regex').click();
    await expect(properties).toContainText('Expression régulière');
    await expect(page.locator('#field-group')).toBeVisible();
    await expect(page.locator('#field-replacement')).toHaveCount(0);
    await pick(page, 'operation', 'Remplacer');
    await expect(page.locator('#field-replacement')).toBeVisible();
    await expect(page.locator('#field-group')).toHaveCount(0);

    // Date reading: formats displayed as is.
    await page.getByTestId('editor-add-dateParse').click();
    await expect(page.locator('#field-dateFormat')).toHaveText('DD/MM/YYYY');
    await pick(page, 'dateFormat', 'YYYYMMDD');
    await expect(page.locator('#field-dateFormat')).toHaveText('YYYYMMDD');

    await page.getByTestId('editor-add-bin').click();
    await expect(properties).toContainText('Découper en tranches');
    await expect(properties).toContainText('Bornes');
    await shoot(page, 'functions-exports-slices');
    expect(errors).toEqual([]);
  });

  test('window: offset for lag/lead, size for sliding windows', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page);
    await page.getByTestId('editor-add-window').click();
    await expect(page.locator('#field-offset')).toHaveCount(0);
    await pick(page, 'function', 'Valeur précédente');
    await expect(page.locator('#field-offset')).toBeVisible();
    await expect(page.locator('#field-column')).toBeVisible();
    await expect(page.locator('#field-size')).toHaveCount(0);
    await pick(page, 'function', 'Moyenne glissante');
    await expect(page.locator('#field-size')).toBeVisible();
    await expect(page.locator('#field-offset')).toHaveCount(0);
    await shoot(page, 'functions-exports-window-rolling');
    expect(errors).toEqual([]);
  });

  test('“Exporter” offers Polars and DuckDB, and the Polars export goes to the engine', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page);
    await expect(page.getByTestId('editor-valid')).toBeVisible();
    const posted: string[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST') posted.push(request.url());
    });
    await page.getByTestId('editor-export').click();
    for (const language of ['pyspark', 'pandas', 'polars', 'duckdb'])
      await expect(page.getByTestId(`editor-export-${language}`)).toBeVisible();
    await expect(page.getByTestId('editor-export-duckdb')).toHaveText('DuckDB (SQL)');
    await shoot(page, 'functions-exports-menu');
    const download = page.waitForEvent('download');
    await page.getByTestId('editor-export-polars').click();
    expect((await download).suggestedFilename()).toContain('polars');
    const exports = posted.filter((url) => url.includes('/code?download'));
    expect(exports).toHaveLength(1);
    expect(exports[0]).toContain('destination=polars');
    expect(errors).toEqual([]);
  });
});
