// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke de la recherche globale (ADR 0043) : la palette ⌘K propose « Rechercher « … » partout »,
 * l'écran `/$tenant/search?q=` rend les résultats de `GET /search` (MSW, `search-handlers.ts`), un
 * résultat mène à son écran ; aucune erreur de console. Capture dans `docs/design/routes/`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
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
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('recherche globale : de la palette aux résultats, puis au job trouvé', async ({ page }) => {
  const errors = watchConsole(page);
  const overview = `/${TENANT}/projects/prj_conso`;
  await page.goto(`/login?returnTo=${encodeURIComponent(overview)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === overview);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();

  await page.keyboard.press('ControlOrMeta+k');
  await page.getByPlaceholder('Rechercher une ressource ou lancer une commande…').fill('conso');
  await page.getByTestId('palette-search-everywhere').click();
  await page.waitForURL(
    (url) => url.pathname === `/${TENANT}/search` && url.searchParams.get('q') === 'conso',
  );

  const results = page.getByTestId('search-results');
  await expect(results.locator('[data-search-type="project"]').first()).toBeVisible();
  await expect(results.locator('[data-search-type="job"]').first()).toBeVisible();
  await expect(page.getByTestId('search-input')).toHaveValue('conso');
  await shoot(page, 'recherche-globale');

  // Un terme sans résultat : l'état vide le dit, sans erreur.
  await page.getByTestId('search-input').fill('zzz-introuvable');
  await expect(page.getByText('Aucun résultat')).toBeVisible();

  // Retour au terme, puis le premier job trouvé mène à son écran.
  await page.getByTestId('search-input').fill('conso');
  const job = results.locator('tr', { has: page.locator('[data-search-type="job"]') }).first();
  await expect(job).toBeVisible();
  await job.getByRole('link').first().click();
  await page.waitForURL((url) => /\/projects\/[^/]+\/jobs\/[^/]+$/u.test(url.pathname));

  expect(errors).toEqual([]);
});
