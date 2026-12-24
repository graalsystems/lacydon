// SPDX-License-Identifier: Apache-2.0
import { expect, test } from '@playwright/test';
import {
  accessToken,
  ensureShots,
  KC,
  LIVE,
  LIVE_TIMEOUT,
  ORIGIN,
  REALM,
  shoot,
  signInLive,
  TENANT,
  serveLiveEnv,
  watchConsole,
} from './live';

/**
 * Act 2 for real: `/login` → `graal-admin` → public lookup (`GET /api/v1/tenants/graal-admin?attribute=realm`,
 * without token) → Keycloak → `/callback` → session → `/graal-admin/overview` fed by the REAL API.
 * What `e2e/oidc.spec.ts` checked on the API mocks, this spec checks without any mock.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD not set: live smoke test skipped');

test.beforeAll(ensureShots);

test('real login: public lookup, PKCE S256, session, overview served by graal-api', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await serveLiveEnv(page);

  const calls: string[] = [];
  page.on('response', (response) => {
    const url = new URL(response.url());
    if (url.pathname.startsWith('/api/'))
      calls.push(`${response.status()} ${response.request().method()} ${url.pathname}`);
  });

  await page.goto(`${ORIGIN}/login`);
  await page.getByLabel('Organisation').fill(TENANT);
  const [authorize] = await Promise.all([
    page.waitForRequest((request) => request.url().includes('/protocol/openid-connect/auth')),
    page.getByRole('button', { name: 'Continuer' }).click(),
  ]);
  const params = new URL(authorize.url()).searchParams;
  expect(authorize.url()).toContain(`${KC}/realms/${REALM}/protocol/openid-connect/auth`);
  expect(params.get('client_id')).toBe('graal-ui');
  expect(params.get('code_challenge_method')).toBe('S256');
  expect(params.get('redirect_uri')).toBe(`${ORIGIN}/callback`);
  // The public lookup preceded the redirect, without a token.
  expect(calls).toContain(`200 GET /api/v1/tenants/${TENANT}`);

  // The Keycloak form (default theme; the `graal` theme will come with the theme workstream).
  await expect(page.locator('#username')).toBeVisible({ timeout: 15_000 });
  await shoot(page, 'live-login-keycloak');
  await page.locator('#username').fill(process.env['GRAAL_KC_USER'] ?? 'platform-admin');
  await page.locator('#password').fill(process.env['GRAAL_KC_PASSWORD'] ?? '');
  await page.locator('#kc-login').click();

  // `/$tenant/overview` redirects to the project; without a project, it stays and shows the empty state.
  await page.waitForURL(new RegExp(`^${ORIGIN}/${TENANT}/(overview|projects/[^/?]+)$`), { timeout: 30_000 });
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible({ timeout: LIVE_TIMEOUT });
  // The overview is served by the API: projects, stats and runs of the first project.
  await expect(page.getByTestId('project-overview')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect
    .poll(() => calls.filter((call) => call.startsWith('200 GET /api/v1/projects')).length)
    .toBeGreaterThan(0);
  await shoot(page, 'live-login-session');

  // Tokens live in sessionStorage, and nowhere else.
  const storage = await page.evaluate(() => ({
    session: Object.keys(window.sessionStorage),
    local: Object.keys(window.localStorage),
  }));
  expect(storage.session).toContain(`oidc.user:${KC}/realms/${REALM}:graal-ui`);
  expect(storage.local.filter((key) => key.startsWith('oidc.'))).toEqual([]);

  const token = await accessToken(page);
  const claims = JSON.parse(
    Buffer.from((token.split('.')[1] ?? '').replaceAll('-', '+').replaceAll('_', '/'), 'base64').toString(),
  ) as Record<string, unknown>;
  expect(claims['iss']).toBe(`${KC}/realms/${REALM}`);
  expect(claims['azp']).toBe('graal-ui');

  expect(calls.filter((call) => !call.startsWith('2'))).toEqual([]);
  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});

test('silent renewal: the /silent-callback iframe returns a new token', async ({ page }) => {
  const { errors } = watchConsole(page);
  await signInLive(page, `/${TENANT}/overview`);
  // This test imports the SOURCE module (`/src/auth/auth-service.ts`): it only exists under the Vite
  // server. On a built console (dev, prod), the path returns the HTML index and the import fails.
  const sourceServed = await page.evaluate(async () => {
    const response = await fetch('/src/auth/auth-service.ts');
    return (response.headers.get('content-type') ?? '').includes('javascript');
  });
  test.skip(!sourceServed, 'built console: /src/auth/auth-service.ts not served (Vite server required)');
  const key = `oidc.user:${KC}/realms/${REALM}:graal-ui`;
  const before = await page.evaluate((k) => window.sessionStorage.getItem(k), key);

  // What `automaticSilentRenew` does as expiry approaches, through the hidden iframe.
  const modulePath = '/src/auth/auth-service.ts';
  const renewed = await page.evaluate(
    async ({ path, tenant, realm }) => {
      const module = (await import(/* @vite-ignore */ path)) as {
        renewSession: (tenant: string, realm: string) => Promise<{ accessToken: string } | null>;
      };
      const session = await module.renewSession(tenant, realm);
      return session?.accessToken ?? null;
    },
    { path: modulePath, tenant: TENANT, realm: REALM },
  );
  expect(renewed).toBeTruthy();
  const after = await page.evaluate((k) => window.sessionStorage.getItem(k), key);
  expect(after).not.toBe(before);
  expect(errors).toEqual([]);
});
