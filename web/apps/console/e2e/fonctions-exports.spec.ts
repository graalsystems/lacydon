// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot « fonctions et exports » de l'éditeur low-code (2026-10-27) : les quatre boîtes
 * ajoutées (dédoublonnage par clé, expression régulière, lecture de date, découpage en tranches),
 * les fenêtres glissantes et décalées, et l'export en Polars et en SQL DuckDB.
 *
 * Definition of done du dépôt : aucune erreur de console, captures `fonctions-exports-*.png` dans
 * `docs/design/routes/`. Tout passe par MSW.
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

test.describe('éditeur low-code — fonctions et exports (2026-10-27)', () => {
  test('les quatre boîtes du lot et leurs formulaires', async ({ page }) => {
    const { errors } = watchConsole(page);
    await signIn(page);
    for (const id of ['deduplicate', 'regex', 'dateParse', 'bin'])
      await expect(page.getByTestId(`editor-add-${id}`)).toBeVisible();
    const properties = page.getByTestId('editor-properties');

    await page.getByTestId('editor-add-deduplicate').click();
    await expect(properties).toContainText('Dédoublonner par clé');
    await expect(properties).toContainText('Ligne gardée');

    // Expression régulière : « Groupe » pour extraire, « Remplacer par » pour remplacer.
    await page.getByTestId('editor-add-regex').click();
    await expect(properties).toContainText('Expression régulière');
    await expect(page.locator('#field-group')).toBeVisible();
    await expect(page.locator('#field-replacement')).toHaveCount(0);
    await pick(page, 'operation', 'Remplacer');
    await expect(page.locator('#field-replacement')).toBeVisible();
    await expect(page.locator('#field-group')).toHaveCount(0);

    // Lecture de date : formats affichés tels quels.
    await page.getByTestId('editor-add-dateParse').click();
    await expect(page.locator('#field-dateFormat')).toHaveText('DD/MM/YYYY');
    await pick(page, 'dateFormat', 'YYYYMMDD');
    await expect(page.locator('#field-dateFormat')).toHaveText('YYYYMMDD');

    await page.getByTestId('editor-add-bin').click();
    await expect(properties).toContainText('Découper en tranches');
    await expect(properties).toContainText('Bornes');
    await shoot(page, 'fonctions-exports-tranches');
    expect(errors).toEqual([]);
  });

  test('fenêtre : décalage pour lag/lead, taille pour les fenêtres glissantes', async ({ page }) => {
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
    await shoot(page, 'fonctions-exports-fenetre-glissante');
    expect(errors).toEqual([]);
  });

  test('« Exporter » propose Polars et DuckDB, et l’export Polars part au moteur', async ({ page }) => {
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
    await shoot(page, 'fonctions-exports-menu');
    const download = page.waitForEvent('download');
    await page.getByTestId('editor-export-polars').click();
    expect((await download).suggestedFilename()).toContain('polars');
    const exports = posted.filter((url) => url.includes('/code?download'));
    expect(exports).toHaveLength(1);
    expect(exports[0]).toContain('destination=polars');
    expect(errors).toEqual([]);
  });
});
