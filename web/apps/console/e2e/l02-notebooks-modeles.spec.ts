// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes du lot L02 (ADR 0042) sur les mocks MSW :
 *   - sessions interactives : liste, création (un espace `kernel`), cellules exécutées dans le noyau
 *     — l'état survit d'une cellule à l'autre, une exception s'affiche en sortie, pas en panne —,
 *     suppression ;
 *   - registre de modèles : la création exige le projet propriétaire ;
 *   - job notebook : le type est proposé par l'assistant de création de job.
 * Definition of done : aucune erreur de console, une capture par écran dans `docs/design/routes/`.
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

async function signIn(page: Page, path: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(path)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === path);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

const atPath = (page: Page, path: string | RegExp) =>
  page.waitForURL((url) => (typeof path === 'string' ? url.pathname === path : path.test(url.pathname)));

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('sessions interactives (ADR 0042 §5)', () => {
  test('liste, création, cellules dans le noyau, suppression', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/sessions`);
    const list = page.getByTestId('sessions-list');
    await expect(list.getByText('exploration-conso')).toBeVisible();
    await shoot(page, 'l02-sessions');

    // La session de la graine : deux cellules, l'état survit ; une exception est une SORTIE.
    await list.getByText('exploration-conso').click();
    await atPath(page, `/${TENANT}/sessions/ses_exploration`);
    const code = page.getByTestId('session-code');
    await code.fill('x = 6 * 7\nprint(x)');
    await page.getByTestId('session-run').click();
    await expect(page.getByTestId('session-cell').first()).toContainText('42');
    await code.fill('x + 1');
    await page.getByTestId('session-run').click();
    await expect(page.getByTestId('session-cell').nth(1)).toContainText('43');
    await code.fill('1 / 0');
    await page.getByTestId('session-run').click();
    await expect(page.getByTestId('session-cell').nth(2)).toContainText('ZeroDivisionError');
    await shoot(page, 'l02-session-cellules');

    // Une nouvelle session, depuis la liste (retour par l'application : l'état du mock vit dans la page).
    await page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Sessions' }).click();
    await atPath(page, `/${TENANT}/sessions`);
    await page.getByRole('link', { name: 'Nouvelle session' }).click();
    await atPath(page, `/${TENANT}/sessions/new`);
    await page.locator('#field-workspace_name').fill('preuve-l02');
    await shoot(page, 'l02-session-nouvelle');
    await page.getByTestId('session-form').getByRole('button', { name: /Créer/u }).click();
    await atPath(page, /\/sessions\/ses_\d+$/u);
    await expect(page.getByTestId('session-detail')).toContainText('preuve-l02');

    // Suppression : confirmée, retour à la liste.
    await page.getByTestId('session-delete').click();
    await page
      .getByTestId('session-delete-confirm')
      .getByRole('button', { name: 'Supprimer la session' })
      .click();
    await atPath(page, `/${TENANT}/sessions`);
    await expect(page.getByTestId('sessions-list').getByText('preuve-l02')).toHaveCount(0);
    expect(errors).toEqual([]);
  });
});

test.describe('registre de modèles et job notebook (ADR 0042 §1, §4)', () => {
  test('la création d’un modèle demande son projet', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/models/new`);
    const form = page.getByTestId('model-form');
    await expect(form.locator('#field-project_id')).toBeVisible();
    await shoot(page, 'l02-modele-nouveau');
    expect(errors).toEqual([]);
  });

  test('l’assistant de job propose le type notebook', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/projects/prj_conso/jobs/new`);
    await expect(page.getByText('Notebook', { exact: true }).first()).toBeVisible();
    await shoot(page, 'l02-job-notebook');
    expect(errors).toEqual([]);
  });
});
