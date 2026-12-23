// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the real routes. Repository definition of done: every route renders **without a
 * single console error**, and leaves a capture in docs/design/routes/.
 *
 * The application runs on the mocks (`GRAAL_MOCKS=1` in public/env.js): neither graal-api nor
 * Keycloak start yet. The sign-in journey exercised here is therefore the real
 * route chain (/login → /callback → /$tenant/…), with the local provider.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
/** First project of the demo tenant: the one `/$tenant/overview` redirects to on a fresh workstation. */
const PROJECT = 'prj_conso';
const PROJECT_HOME = `/${TENANT}/projects/${PROJECT}`;

/**
 * `allowResourceErrors`: Chromium logs "Failed to load resource … 404" for EVERY
 * 4xx response, including the one a test provokes on purpose (unknown organization). It is not
 * an application error — it is only tolerated in the tests that trigger it.
 */
function watchConsole(page: Page, allowResourceErrors = false): string[] {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (allowResourceErrors && message.text().startsWith('Failed to load resource')) return;
    errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function settle(page: Page) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
}

async function shoot(page: Page, name: string) {
  await settle(page);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/** Full journey: /login → redirect → /callback → application route. */
async function signIn(page: Page, target = PROJECT_HOME) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL(`**${target}`);
  // The URL changes before the shell is mounted: without this wait, a keyboard shortcut
  // sent right away arrives before the ⌘K/⌘J listener exists.
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('ordinary user: GET /tenants never requested, selector collapsed, 0 console errors on each screen', async ({
  page,
}) => {
  // f65384f9: the tenant list is reserved to the platform administrator. On dev
  // (2026-10-15, claire on energie-demo), the console requested it anyway on every screen: 403,
  // hence "Failed to load resource" in the console. It now only requests it on the `admin` realm.
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
  // NO tolerance: not even a failed resource.
  const errors = watchConsole(page);
  const lists: number[] = [];
  page.on('response', (response) => {
    if (new URL(response.url()).pathname === '/api/v1/tenants') lists.push(response.status());
  });
  await signIn(page);
  const selecteur = page.getByRole('button', { name: /organisation|tenant/iu });
  await expect(selecteur).toContainText(TENANT);
  await selecteur.click();
  await expect(page.getByRole('menuitem').filter({ hasText: TENANT })).toHaveCount(1);
  await expect(page.getByRole('menuitem').filter({ hasText: 'northern-council' })).toHaveCount(0);
  await shoot(page, 'selector-tenant-403');
  await page.keyboard.press('Escape');
  // Each screen mounts its own shell: we go through several, from different families.
  for (const path of [
    `/${TENANT}/projects`,
    `${PROJECT_HOME}/jobs`,
    `/${TENANT}/catalog`,
    `/${TENANT}/sql`,
    `/${TENANT}/billing/invoices`,
  ]) {
    await page.goto(path);
    await page.waitForURL((url) => url.pathname === path);
    await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
    await expect(page.locator('main h1').first()).toBeVisible();
  }
  await page.waitForTimeout(1500);
  expect(lists).toEqual([]);
  expect(errors).toEqual([]);
});

test('platform administrator: the selector lists all tenants', async ({ page }) => {
  const errors = watchConsole(page);
  const lists: number[] = [];
  page.on('response', (response) => {
    if (new URL(response.url()).pathname === '/api/v1/tenants') lists.push(response.status());
  });
  await signIn(page);
  const selecteur = page.getByRole('button', { name: /organisation|tenant/iu });
  await selecteur.click();
  await expect(page.getByRole('menuitem').filter({ hasText: 'northern-council' })).toHaveCount(1);
  await expect(page.getByRole('menuitem').filter({ hasText: 'graal-admin' })).toHaveCount(1);
  await page.keyboard.press('Escape');
  expect(lists).toEqual([200]);
  expect(errors).toEqual([]);
});

test('/ redirects to /login as long as no organization is known', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto('/');
  await expect(page).toHaveURL(/\/login$/);
  expect(errors).toEqual([]);
});

test('/login — the tenant → realm lookup leads to the identity provider', async ({ page }) => {
  const errors = watchConsole(page, true);
  await page.goto('/login');
  await expect(page.getByRole('heading', { level: 1 })).toBeVisible();
  await expect(page.getByLabel('Organisation')).toBeVisible();
  await expect(page.getByRole('contentinfo')).toContainText('Hébergé sur');
  await shoot(page, 'login');

  await page.getByLabel('Organisation').fill('Énergie Démo');
  await page.getByRole('button', { name: 'Continuer' }).click();
  await expect(page.getByText('Identifiant invalide')).toBeVisible();

  await page.getByLabel('Organisation').fill('tenant-that-does-not-exist');
  await page.getByRole('button', { name: 'Continuer' }).click();
  await expect(page.getByText('Organisation inconnue')).toBeVisible();
  await shoot(page, 'login-error');

  expect(errors).toEqual([]);
});

test('/callback completes the sign-in and leads to the project overview', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto('/login');
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  // `/$tenant/overview` redirects to the project: the project is IN the URL.
  await page.waitForURL(new RegExp(`${PROJECT_HOME}$`));
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('/callback outside the flow shows a way out, without a blank page', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto('/callback');
  await expect(page.locator('[data-callback-state="failed"]')).toBeVisible();
  await expect(page.getByRole('button', { name: 'Revenir à la connexion' })).toBeVisible();
  await shoot(page, 'callback');
  expect(errors).toEqual([]);
});

test('/silent-callback renders nothing and breaks nothing', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto('/silent-callback');
  await expect(page.locator('[data-silent-renew]')).toHaveCount(1);
  await shoot(page, 'silent-callback');
  expect(errors).toEqual([]);
});

test('/$tenant/projects/$projectId — full shell, counters and recent activity', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page);
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible();
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Changer d’organisation' })).toContainText(TENANT);
  await expect(page.getByRole('heading', { name: 'Activité récente' })).toBeVisible();
  await shoot(page, 'overview');
  expect(errors).toEqual([]);
});

test('/$tenant redirects to the project overview', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page);
  await page.goto(`/${TENANT}`);
  await expect(page).toHaveURL(new RegExp(`${PROJECT_HOME}$`));
  expect(errors).toEqual([]);
});

test('/$tenant/projects/$projectId/jobs — table fed by the stateful mocks', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT_HOME}/jobs`);
  await expect(page.getByRole('heading', { name: 'Jobs' })).toBeVisible();
  await expect(page.getByRole('row')).not.toHaveCount(0);
  await expect(page.getByRole('link', { name: 'conso-regionale-daily' })).toBeVisible();
  await shoot(page, 'jobs');
  // The NAME leads to the job, not to its last run (prod, 2026-10-30); the "Last run" column leads to the run.
  await page.getByRole('link', { name: 'conso-regionale-daily' }).click();
  await page.waitForURL((url) => new RegExp(`${PROJECT_HOME}/jobs/[^/]+$`).test(url.pathname));
  expect(errors).toEqual([]);
});

test('⌘K opens the palette and ⌘J the Agents panel', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page);
  await page.keyboard.press('Control+k');
  await expect(page.getByRole('dialog')).toBeVisible();
  await shoot(page, 'palette');
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog')).toHaveCount(0);
  // The Agents panel goes OVER the page (2026-10-30): the content area keeps its width,
  // focus enters the panel, Escape closes it.
  const main = page.locator('main').first();
  const before = (await main.boundingBox())?.width;
  await page.keyboard.press('Control+j');
  const panel = page.getByRole('complementary', { name: 'Agents' });
  await expect(panel).toBeVisible();
  await expect(page.getByTestId('agents-sheet')).toHaveAttribute('role', 'dialog');
  expect((await main.boundingBox())?.width).toBe(before);
  expect(
    await page.evaluate(() => document.activeElement?.closest('[data-testid="agents-sheet"]') !== null),
  ).toBe(true);
  await shoot(page, 'agents');
  await page.keyboard.press('Escape');
  await expect(panel).toHaveCount(0);
  expect(errors).toEqual([]);
});

test('the sidebar collapses from 240 to 52 px', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page);
  const sidebar = page.getByRole('navigation', { name: 'Navigation principale' });
  expect((await sidebar.boundingBox())?.width).toBe(240);
  await page.getByRole('button', { name: 'Réduire la barre latérale' }).first().click();
  await expect(page.locator('[data-slot="sidebar"]').first()).toHaveAttribute('data-state', 'collapsed');
  await page.waitForTimeout(400);
  expect((await sidebar.boundingBox())?.width).toBe(52);
  await shoot(page, 'sidebar-collapsed');
  expect(errors).toEqual([]);
});

test('/$tenant/projects/$projectId/jobs/$jobId/runs/$runId — run detail and logs', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT_HOME}/jobs`);
  await page
    .getByRole('row', { name: /conso-regionale-daily/ })
    .getByTestId(/^last-run-link-/)
    .click();
  await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/.+/runs/.+`));
  await expect(page.getByRole('heading', { name: /Run #/ })).toBeVisible();
  const log = page.getByRole('log', { name: 'Journal du run' });
  await expect(log).toBeVisible();
  // Rows arrive through the SSE stream (`…/logs/stream`), not through a re-read of the whole log.
  await expect(log.locator('[data-index]').first()).toBeVisible();
  // Download asks the server for the full log (`…/logs/download`), not the bounded screen.
  const [download] = await Promise.all([
    page.waitForEvent('download'),
    page.getByRole('button', { name: 'Télécharger les logs' }).click(),
  ]);
  expect(download.suggestedFilename()).toMatch(/\.log$/);
  await shoot(page, 'run');
  expect(errors).toEqual([]);
});

test('starting a job creates a run that progresses (stateful mocks)', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT_HOME}/jobs`);
  await page
    .getByRole('row', { name: /eco2mix-ingest/ })
    .getByRole('button', { name: 'Actions du job' })
    .click();
  await page.getByRole('menuitem', { name: 'Lancer maintenant' }).click();
  await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/.+/runs/run_.+`));
  // 15 s: under CI load (351 specs in parallel), the run created by the stateful mock takes more
  // than 5 s to appear (red twice in CI on 2026-11-04, 6/6 green locally).
  await expect(page.getByRole('heading', { name: /Run #/ })).toBeVisible({ timeout: 15_000 });
  expect(errors).toEqual([]);
});

test('an application route without a session sends back to /login', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto(`/${TENANT}/jobs`);
  await expect(page).toHaveURL(/\/login\?/);
  await expect(page).toHaveURL(new RegExp(`tenant=${TENANT}`));
  expect(errors).toEqual([]);
});

test('graal-night theme: both modes render without errors, a removed theme falls back to it', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page);
  // `or` (a J2 direction) and `graal` (Graphite) are removed, but still remembered in some
  // browsers: they fall back to graal-night and keep the chosen mode.
  for (const [stored, mode] of [
    ['or', 'dark'],
    ['graal', 'light'],
  ] as const) {
    await page.evaluate(
      ([theme, next]) => {
        localStorage.setItem('graal.theme', JSON.stringify({ theme, mode: next }));
      },
      [stored, mode],
    );
    await page.reload();
    await expect(page.locator('html')).toHaveAttribute('data-theme', 'graal-night');
    await expect(page.locator('html')).toHaveAttribute('data-mode', mode);
    await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible();
    await shoot(page, `overview-${mode}`);
  }
  expect(errors).toEqual([]);
});
