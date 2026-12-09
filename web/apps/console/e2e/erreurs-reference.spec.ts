// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Référence de corrélation : une route dont la requête reçoit un **500** affiche l'état d'erreur
 * du pattern avec « Référence : xxxxxxxx » (8 premiers caractères du `traceId`) et un bouton
 * copier. La panne est demandée aux mocks par `sessionStorage['graal.mock.fail-500']`
 * (`src/mocks/fail-500.ts`) : le service worker MSW échappe à `page.route`.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
const TARGET = `/${TENANT}/secrets`;
const TRACE = '4bf92f3577b34da6a3ce929d0e0e4736';

/** Seule tolérance : « Failed to load resource » du 500 que le test provoque exprès. */
function watchConsole(page: Page): string[] {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (message.text().startsWith('Failed to load resource')) return;
    errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function signIn(page: Page, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL(`**${target}`);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

async function shoot(page: Page, name: string) {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('un 500 avec traceId affiche la référence dans l’état d’erreur, et la copie entière', async ({
  page,
  context,
}) => {
  await context.grantPermissions(['clipboard-read', 'clipboard-write']);
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.fail-500', '/secrets'));
  const errors = watchConsole(page);
  const statuses: number[] = [];
  page.on('response', (response) => {
    if (new URL(response.url()).pathname === '/api/v1/secrets') statuses.push(response.status());
  });

  await signIn(page, TARGET);
  const state = page.getByTestId('resource-state-error');
  // Une lecture est retentée une fois (query-client.ts) : l'état d'erreur vient après ~1 s.
  await expect(state).toBeVisible({ timeout: 10_000 });
  const reference = state.getByTestId('problem-reference');
  await expect(reference).toContainText('Référence :');
  await expect(reference).toContainText(TRACE.slice(0, 8));
  await expect(reference).not.toContainText(TRACE);

  await reference.getByRole('button', { name: 'Copier la référence de l’erreur' }).click();
  await expect(page.getByText('Référence copiée')).toBeVisible();
  expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(TRACE);
  await page.keyboard.press('Escape');
  await expect(page.getByText('Référence copiée')).toBeHidden({ timeout: 10_000 });
  await page.evaluate(() => (document.activeElement as HTMLElement | null)?.blur());
  await shoot(page, 'erreur-500-reference');

  expect(statuses.length).toBeGreaterThan(0);
  expect(statuses.every((status) => status === 500)).toBe(true);
  expect(errors).toEqual([]);
});

test('API sans champ traceId : la référence vient de l’en-tête X-Request-Id', async ({ page }) => {
  await page.addInitScript(() => {
    sessionStorage.setItem('graal.mock.fail-500', '/secrets');
    sessionStorage.setItem('graal.mock.fail-500-trace', 'header');
  });
  const errors = watchConsole(page);
  await signIn(page, TARGET);
  const reference = page.getByTestId('resource-state-error').getByTestId('problem-reference');
  await expect(reference).toContainText(TRACE.slice(0, 8), { timeout: 10_000 });
  expect(errors).toEqual([]);
});

test('le 500 est rapporté à graal-api (POST /client-errors, first-party) : statut, code, référence, chemin seul', async ({
  page,
}) => {
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.fail-500', '/secrets'));
  const errors = watchConsole(page);
  const report = page.waitForRequest(
    (request) => request.method() === 'POST' && new URL(request.url()).pathname === '/api/v1/client-errors',
    { timeout: 15_000 },
  );
  await signIn(page, `${TARGET}?onglet=tous`);
  const request = await report;
  const body = request.postDataJSON() as Record<string, string>;
  expect(body).toMatchObject({
    kind: 'query',
    message: 'HTTP 500 INTERNAL_ERROR',
    traceId: TRACE,
    route: TARGET,
  });
  expect(
    Object.keys(body).every((key) =>
      ['kind', 'message', 'stack', 'route', 'userAgent', 'traceId', 'release'].includes(key),
    ),
  ).toBe(true);
  expect(JSON.stringify(body)).not.toContain('onglet');
  expect((await request.response())?.status()).toBe(202);
  expect(errors).toEqual([]);
});
