// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of lot L02 (ADR 0042) on the MSW mocks:
 *   - interactive sessions: list, creation (a `kernel` workspace), cells executed in the kernel
 *     — state survives from one cell to the next, an exception shows as output, not as a failure —,
 *     deletion;
 *   - model registry: creation requires the owning project;
 *   - notebook job: the type is offered by the job creation wizard.
 * Definition of done: no console error, one capture per screen in `docs/design/routes/`.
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
  test('list, creation, cells in the kernel, deletion', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/sessions`);
    const list = page.getByTestId('sessions-list');
    await expect(list.getByText('exploration-conso')).toBeVisible();
    await shoot(page, 'l02-sessions');

    // The seed session: two cells, state survives; an exception is an OUTPUT.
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
    await shoot(page, 'l02-session-cells');

    // A new session, from the list (back through the application: the mock state lives in the page).
    await page.getByRole('navigation', { name: NAV }).getByRole('link', { name: 'Sessions' }).click();
    await atPath(page, `/${TENANT}/sessions`);
    await page.getByRole('link', { name: 'Nouvelle session' }).click();
    await atPath(page, `/${TENANT}/sessions/new`);
    await page.locator('#field-workspace_name').fill('proof-l02');
    await shoot(page, 'l02-session-new');
    await page.getByTestId('session-form').getByRole('button', { name: /Créer/u }).click();
    await atPath(page, /\/sessions\/ses_\d+$/u);
    await expect(page.getByTestId('session-detail')).toContainText('proof-l02');

    // Deletion: confirmed, back to the list.
    await page.getByTestId('session-delete').click();
    await page
      .getByTestId('session-delete-confirm')
      .getByRole('button', { name: 'Supprimer la session' })
      .click();
    await atPath(page, `/${TENANT}/sessions`);
    await expect(page.getByTestId('sessions-list').getByText('proof-l02')).toHaveCount(0);
    expect(errors).toEqual([]);
  });
});

test.describe('model registry and notebook job (ADR 0042 §1, §4)', () => {
  test('creating a model asks for its project', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/models/new`);
    const form = page.getByTestId('model-form');
    await expect(form.locator('#field-project_id')).toBeVisible();
    await shoot(page, 'l02-model-new');
    expect(errors).toEqual([]);
  });

  test('the job wizard offers the notebook type', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, `/${TENANT}/projects/prj_conso/jobs/new`);
    await expect(page.getByText('Notebook', { exact: true }).first()).toBeVisible();
    await shoot(page, 'l02-job-notebook');
    expect(errors).toEqual([]);
  });
});
