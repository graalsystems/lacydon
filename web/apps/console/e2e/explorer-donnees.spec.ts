// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke de l'explorateur de données (2026-11-05) : ouvrir une table d'un entrepôt (colonnes, aperçu paginé
 * par 50, « Requêter » prérempli) et explorer un flux (sujets, partitions, derniers messages, valeur
 * rendue comme texte). Tout passe par MSW. Captures `explorer-*.png` dans `docs/porting/captures/`.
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

// La query d'un `returnTo` n'est pas rejouée après la connexion (piège connu de la console) : on se
// connecte sur le chemin, puis on ouvre l'URL complète.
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

test.describe('explorateur de données', () => {
  test('une table d’entrepôt : colonnes, aperçu paginé, Requêter prérempli', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${ADMIN}/sql/dwh_pg_geree?tab=tables`);

    await page.getByRole('link', { name: 'Ouvrir la table raw.evenements' }).click();
    await expect(page.getByTestId('warehouse-table')).toBeVisible();
    await expect(page.getByTestId('warehouse-table-columns')).toContainText('libelle');
    const preview = page.getByTestId('warehouse-table-preview');
    // Cellules exactes : le texte concaténé de la ligne 5 (« ligne 5 » puis « 18.5 ») contient « ligne 51 ».
    const cell = (text: string) => preview.getByRole('cell', { name: text, exact: true });
    await expect(cell('ligne 1')).toBeVisible();
    await expect(cell('ligne 51')).toHaveCount(0);
    await shoot(page, 'table');

    await page.getByTestId('warehouse-table-preview-next').click();
    await expect(cell('ligne 51')).toBeVisible();
    await expect(cell('ligne 1')).toHaveCount(0);

    await page.getByTestId('warehouse-table-query').click();
    await page.waitForURL((url) => url.searchParams.get('sql') !== null);
    expect(new URL(page.url()).searchParams.get('sql')).toBe('SELECT * FROM "raw"."evenements" LIMIT 100');
    expect(errors).toEqual([]);
  });

  test('un flux : sujets, partitions, derniers messages, valeur jamais rendue en HTML', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${ADMIN}/streams/str_mesures_postes?tab=explore`);

    const topics = page.getByTestId('stream-topics');
    await expect(topics).toContainText('mesures.postes');
    await shoot(page, 'flux-sujets');

    await page.getByRole('button', { name: 'Ouvrir le sujet mesures.postes' }).click();
    await expect(page.getByTestId('stream-partitions')).toBeVisible();
    const messages = page.getByTestId('stream-messages');
    await expect(messages).toContainText('PS-0042');
    // Le HTML d'un message s'affiche comme texte : aucun élément injecté.
    await expect(messages).toContainText('<img src=x onerror="alert(1)">');
    await expect(messages.locator('img')).toHaveCount(0);
    await shoot(page, 'flux-messages');

    await page.getByTestId('stream-explore-back').click();
    await expect(page.getByTestId('stream-topics')).toBeVisible();
    expect(errors).toEqual([]);
  });
});
