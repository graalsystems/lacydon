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
 * Acte 2 en vrai : `/login` → `graal-admin` → lookup public (`GET /api/v1/tenants/graal-admin?attribute=realm`,
 * sans jeton) → Keycloak → `/callback` → session → `/graal-admin/overview` alimenté par la VRAIE API.
 * Ce que `e2e/oidc.spec.ts` vérifiait sur les mocks d'API, ce spec le vérifie sans aucun mock.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD absent : smoke live sauté');

test.beforeAll(ensureShots);

test('login réel : lookup public, PKCE S256, session, vue d’ensemble servie par graal-api', async ({
  page,
}) => {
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
  // Le lookup public a précédé la redirection, sans jeton.
  expect(calls).toContain(`200 GET /api/v1/tenants/${TENANT}`);

  // Le formulaire Keycloak (thème par défaut ; le thème `graal` viendra avec le chantier thème).
  await expect(page.locator('#username')).toBeVisible({ timeout: 15_000 });
  await shoot(page, 'live-login-keycloak');
  await page.locator('#username').fill(process.env['GRAAL_KC_USER'] ?? 'platform-admin');
  await page.locator('#password').fill(process.env['GRAAL_KC_PASSWORD'] ?? '');
  await page.locator('#kc-login').click();

  // `/$tenant/overview` redirige vers le projet ; sans projet, il reste et montre l'état vide.
  await page.waitForURL(new RegExp(`^${ORIGIN}/${TENANT}/(overview|projects/[^/?]+)$`), { timeout: 30_000 });
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible({ timeout: LIVE_TIMEOUT });
  // La vue d'ensemble est servie par l'API : projets, stats et runs du premier projet.
  await expect(page.getByTestId('project-overview')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect
    .poll(() => calls.filter((call) => call.startsWith('200 GET /api/v1/projects')).length)
    .toBeGreaterThan(0);
  await shoot(page, 'live-login-session');

  // Les jetons vivent en sessionStorage, et nulle part ailleurs.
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

test('renouvellement silencieux : l’iframe /silent-callback rend un nouveau jeton', async ({ page }) => {
  const { errors } = watchConsole(page);
  await signInLive(page, `/${TENANT}/overview`);
  // Ce test importe le module SOURCE (`/src/auth/auth-service.ts`) : il n'existe que sous le serveur
  // Vite. Sur une console construite (dev, prod), le chemin rend l'index HTML et l'import échoue.
  const sourceServed = await page.evaluate(async () => {
    const response = await fetch('/src/auth/auth-service.ts');
    return (response.headers.get('content-type') ?? '').includes('javascript');
  });
  test.skip(!sourceServed, 'console construite : /src/auth/auth-service.ts non servi (serveur Vite requis)');
  const key = `oidc.user:${KC}/realms/${REALM}:graal-ui`;
  const before = await page.evaluate((k) => window.sessionStorage.getItem(k), key);

  // Ce que fait `automaticSilentRenew` à l'approche de l'expiration, via l'iframe cachée.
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
