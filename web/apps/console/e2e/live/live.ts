// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, type Page } from '@playwright/test';

/**
 * Foundation of the **live** smoke tests: the console talks to the REAL API (`graal-api` from `main`, proxied
 * by Vite on `/api`) and to the real Keycloak. Nothing is simulated; MSW is not loaded.
 *
 * Prerequisites (development workstation, 2026-09-25):
 *   - `docker compose -f dev/compose.yaml up -d --wait` then `dev/keycloak/bootstrap.sh`;
 *   - `graal-api` on `http://localhost:8080` (`dev/api-image.sh --build`);
 *   - the `platform-admin` password in `GRAAL_KC_PASSWORD` (read from `dev/.env`,
 *     `PLATFORM_ADMIN_PASSWORD`) — never written to a tracked file or a capture.
 *
 * Without `GRAAL_KC_PASSWORD`, each live spec skips itself: the mock smoke test (`pnpm e2e`) remains the CI.
 *
 * **The origin must be `localhost`, not `127.0.0.1`**: the public client `graal-ui` only allows
 * `http://localhost:5173/*`, and Keycloak compares redirectUris to the letter.
 *
 * **The database moves under the tests.** It is shared by the five weekend workstreams: a seed
 * replayed elsewhere deletes then recreates projects (measured: the id of `previsions` changed
 * between two runs). A screen that depends on the tenant's first project then shows a skeleton
 * for a few seconds. Hence `LIVE_TIMEOUT` on content waits: it is
 * patience, not leniency — the assertion stays the same.
 *
 * **The access token lasts 300 s** (measured: `exp - iat` of the `admin` realm). A test that accumulates
 * several long waits exceeds it, and the screen then stays loading while the
 * console renews: hence 10 s and not 20, and short tests. Silent renewal
 * itself is covered by `login.spec.ts`.
 */
export const LIVE_TIMEOUT = 10_000;
export const SHOTS = resolve(import.meta.dirname, '../../../../../docs/porting/captures');
export const KC = process.env['GRAAL_KC_URL'] ?? 'http://localhost:8089';
export const USER = process.env['GRAAL_KC_USER'] ?? 'platform-admin';
export const PASSWORD = process.env['GRAAL_KC_PASSWORD'];
/**
 * `GRAAL_LIVE_ORIGIN`: a console served on another port (shared workstation), declared in the
 * realm's redirectUris.
 */
export const ORIGIN = process.env['GRAAL_LIVE_ORIGIN'] ?? 'http://localhost:5173';
/** The `admin` realm corresponds to the `graal-admin` tenant (dev/keycloak/README.md §1). */
export const TENANT = process.env['GRAAL_LIVE_TENANT'] ?? 'graal-admin';
export const REALM = process.env['GRAAL_LIVE_REALM'] ?? 'admin';
export const LIVE = Boolean(PASSWORD);

export function ensureShots(): void {
  mkdirSync(SHOTS, { recursive: true });
}

/** Serves the "live" env.js: real API on /api/v1 (Vite proxy), real Keycloak, no mock. */
export async function serveLiveEnv(page: Page): Promise<void> {
  await page.route('**/env.js', async (route) => {
    await route.fulfill({
      contentType: 'application/javascript',
      body: `window.__GRAAL_ENV__ = ${JSON.stringify({
        apiUrl: '/api/v1',
        oidcBaseUrl: KC,
        oidcClientId: 'graal-ui',
        mcpUrl: '',
        hostingLabel: 'Poste de développement',
        hostingCountry: 'FR',
        defaultTenant: TENANT,
        mocks: '',
        auth: 'oidc',
      })};`,
    });
  });
}

/**
 * Console errors. Chromium logs "Failed to load resource …" for EVERY
 * 4xx/5xx response: we keep them apart, to distinguish a broken screen from an expected error response
 * (501 on a switched-off feature, known backend 500 on /costs).
 */
export function watchConsole(page: Page): { errors: string[]; resources: string[] } {
  const errors: string[] = [];
  const resources: string[] = [];
  page.on('console', (message) => {
    if (message.type() !== 'error') return;
    if (message.text().startsWith('Failed to load resource')) resources.push(message.text());
    else errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return { errors, resources };
}

export async function shoot(page: Page, name: string): Promise<void> {
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/${name}.png`, animations: 'disabled' });
}

/**
 * ADR 0128: a tenant whose identity provider has `auto_redirect` never shows the realm form, so an account with a
 * password cannot sign in. An EMPTY `kc_idp_hint` renders the form; the console does not send one, we add it.
 */
async function askForRealmForm(page: Page): Promise<void> {
  await page.route(`${KC}/realms/*/protocol/openid-connect/auth?*`, async (route) => {
    const url = new URL(route.request().url());
    if (!route.request().isNavigationRequest() || url.searchParams.has('kc_idp_hint'))
      return route.fallback();
    url.searchParams.set('kc_idp_hint', '');
    return route.fulfill({ status: 302, headers: { location: url.href } });
  });
}

/** REAL sign-in: /login → public lookup → Keycloak (form) → /callback → target. */
export async function signInLive(page: Page, target: string): Promise<void> {
  await serveLiveEnv(page);
  await askForRealmForm(page);
  await page.goto(`${ORIGIN}/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD ?? '');
  await page.locator('#kc-login').click();
  // Entries outside a project (`/$tenant/overview|jobs|workflows`) redirect to the project.
  const redirects = /^\/[^/]+\/(overview|jobs|workflows)$/u.test(target);
  await page.waitForURL(
    (url) =>
      url.href.startsWith(`${ORIGIN}${target}`) ||
      (redirects && url.pathname.startsWith(`/${TENANT}/projects/`)),
    { timeout: 30_000 },
  );
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

/** The token of the current session, for the `fetch` measurements made from the page. */
export async function accessToken(page: Page): Promise<string> {
  return page.evaluate(
    ({ kc, realm }) => {
      const raw = window.sessionStorage.getItem(`oidc.user:${kc}/realms/${realm}:graal-ui`);
      return (JSON.parse(raw ?? '{}') as { access_token?: string }).access_token ?? '';
    },
    { kc: KC, realm: REALM },
  );
}
