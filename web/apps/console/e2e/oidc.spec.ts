// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Check of the REAL OIDC flow against a local Keycloak — outside CI.
 *
 * This test only runs if `GRAAL_KC_URL` is set: it requires a Keycloak carrying the
 * `admin` realm of `dev/keycloak/admin-realm.json` (public client `graal-ui`, PKCE S256, redirect
 * `http://localhost:5173/*`) and a user whose credentials are given by
 * `GRAAL_KC_USER` / `GRAAL_KC_PASSWORD`.
 *
 *   docker compose -f dev/compose.yaml up -d --wait && dev/keycloak/bootstrap.sh
 *   GRAAL_KC_URL=http://localhost:8089 GRAAL_KC_USER=platform-admin \
 *   GRAAL_KC_PASSWORD=… pnpm -C web/apps/console exec playwright test e2e/oidc.spec.ts
 *
 * The API stays on the MSW mocks (`graal-api` does not exist yet): only the authentication
 * provider switches, through `auth: 'oidc'` in env.js.
 *
 * **The origin must be `localhost`, not `127.0.0.1`**: the `graal-ui` client only allows
 * `http://localhost:5173/*`, and Keycloak compares redirectUris to the letter.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const KC = process.env['GRAAL_KC_URL'];
const USER = process.env['GRAAL_KC_USER'] ?? 'platform-admin';
const PASSWORD = process.env['GRAAL_KC_PASSWORD'];
const ORIGIN = 'http://localhost:5173';
/** The `admin` realm corresponds to the `graal-admin` tenant (dev/keycloak/README.md §1). */
const TENANT = 'graal-admin';

test.skip(!KC || !PASSWORD, 'No local Keycloak (GRAAL_KC_URL / GRAAL_KC_PASSWORD not set)');

/** Serves an env.js that keeps the API mocks but forces the real OIDC provider. */
async function useRealOidc(page: Page) {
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
        mocks: '1',
        auth: 'oidc',
      })};`,
    });
  });
}

test('real login: code flow + PKCE S256 on the tenant realm', async ({ page }) => {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));

  await useRealOidc(page);
  await page.goto(`${ORIGIN}/login`);
  await page.getByLabel('Organisation').fill(TENANT);

  const [authorize] = await Promise.all([
    page.waitForRequest((request) => request.url().includes('/protocol/openid-connect/auth')),
    page.getByRole('button', { name: 'Continuer' }).click(),
  ]);

  // The authorization request must carry the right realm, the public client, and PKCE S256.
  const params = new URL(authorize.url()).searchParams;
  expect(authorize.url()).toContain(`${KC}/realms/admin/protocol/openid-connect/auth`);
  expect(params.get('client_id')).toBe('graal-ui');
  expect(params.get('response_type')).toBe('code');
  expect(params.get('code_challenge_method')).toBe('S256');
  expect(params.get('code_challenge')).toBeTruthy();
  expect(params.get('redirect_uri')).toBe(`${ORIGIN}/callback`);

  // Keycloak login form (default theme; the `graal` theme will come in J4).
  // WAIT FOR THE KEYCLOAK PAGE BEFORE CAPTURING IT. `waitForRequest` returns as soon as the
  // authorization request is SENT, while the browser is still replacing the console with Keycloak:
  // a capture at that moment fails ("Page.captureScreenshot: Unable to capture screenshot",
  // run web-live 36563322877 on main, 2026-09-29 — 1 time out of 2). So we wait for the realm form
  // to be SERVED: it is one more assertion on the flow, not one fewer.
  await page.waitForURL((url) => url.href.startsWith(`${KC}/realms/admin/`), { timeout: 15_000 });
  await expect(page.locator('#username')).toBeVisible();
  await page.waitForLoadState('load');
  mkdirSync(SHOTS, { recursive: true });
  await page.screenshot({ path: `${SHOTS}/oidc-keycloak.png`, animations: 'disabled' });
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD!);
  await page.locator('#kc-login').click();

  // `/$tenant/overview` redirects to the project (last opened, otherwise the first).
  await page.waitForURL(new RegExp(`^${ORIGIN}/${TENANT}/(overview|projects/[^/?]+)$`), { timeout: 30_000 });
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible();
  await page.screenshot({ path: `${SHOTS}/oidc-session.png`, animations: 'disabled' });

  // Tokens live in sessionStorage, and nowhere else.
  const storage = await page.evaluate(() => ({
    session: Object.keys(window.sessionStorage),
    local: Object.keys(window.localStorage),
  }));
  const oidcKey = `oidc.user:${KC}/realms/admin:graal-ui`;
  expect(storage.session).toContain(oidcKey);
  expect(storage.local.filter((key) => key.startsWith('oidc.'))).toEqual([]);

  // The token indeed carries the realm issuer and the public client as azp (README contract §6).
  const claims = await page.evaluate((key) => {
    const raw = window.sessionStorage.getItem(key);
    const token = (JSON.parse(raw ?? '{}') as { access_token?: string }).access_token ?? '';
    const payload = token.split('.')[1] ?? '';
    return JSON.parse(atob(payload.replaceAll('-', '+').replaceAll('_', '/'))) as Record<string, unknown>;
  }, oidcKey);
  expect(claims['iss']).toBe(`${KC}/realms/admin`);
  expect(claims['azp']).toBe('graal-ui');

  expect(errors).toEqual([]);
});

test('silent renewal: the /silent-callback iframe returns a new token', async ({ page }) => {
  await useRealOidc(page);
  await page.goto(`${ORIGIN}/login`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD!);
  await page.locator('#kc-login').click();
  await page.waitForURL(new RegExp(`^${ORIGIN}/${TENANT}/(overview|projects/[^/?]+)$`), { timeout: 30_000 });

  const oidcKey = `oidc.user:${KC}/realms/admin:graal-ui`;
  const before = await page.evaluate((key) => window.sessionStorage.getItem(key), oidcKey);

  // We force a renewal: that is exactly what `automaticSilentRenew` does as
  // expiry approaches, through the hidden iframe on silent_redirect_uri.
  // The specifier is a variable: it is resolved by the Vite server in the browser, not
  // by tsc (which does not know the /src/… paths served at runtime).
  const modulePath = '/src/auth/auth-service.ts';
  const renewed = await page.evaluate(async (path) => {
    const module = (await import(/* @vite-ignore */ path)) as {
      renewSession: (tenant: string, realm: string) => Promise<{ accessToken: string } | null>;
    };
    const session = await module.renewSession('graal-admin', 'admin');
    return session?.accessToken ?? null;
  }, modulePath);

  expect(renewed).toBeTruthy();
  const after = await page.evaluate((key) => window.sessionStorage.getItem(key), oidcKey);
  expect(after).not.toBe(before);
});
