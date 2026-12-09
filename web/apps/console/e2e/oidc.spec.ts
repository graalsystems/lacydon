// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Vérification du VRAI flow OIDC contre un Keycloak local — hors CI.
 *
 * Ce test ne tourne que si `GRAAL_KC_URL` est posé : il exige un Keycloak qui porte le realm
 * `admin` de `dev/keycloak/admin-realm.json` (client public `graal-ui`, PKCE S256, redirect
 * `http://localhost:5173/*`) et un utilisateur dont les identifiants sont donnés par
 * `GRAAL_KC_USER` / `GRAAL_KC_PASSWORD`.
 *
 *   docker compose -f dev/compose.yaml up -d --wait && dev/keycloak/bootstrap.sh
 *   GRAAL_KC_URL=http://localhost:8089 GRAAL_KC_USER=platform-admin \
 *   GRAAL_KC_PASSWORD=… pnpm -C web/apps/console exec playwright test e2e/oidc.spec.ts
 *
 * L'API reste sur les mocks MSW (`graal-api` n'existe pas encore) : seul le fournisseur
 * d'authentification bascule, via `auth: 'oidc'` dans env.js.
 *
 * **L'origine doit être `localhost`, pas `127.0.0.1`** : le client `graal-ui` n'autorise que
 * `http://localhost:5173/*`, et Keycloak compare les redirectUris à la lettre.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const KC = process.env['GRAAL_KC_URL'];
const USER = process.env['GRAAL_KC_USER'] ?? 'platform-admin';
const PASSWORD = process.env['GRAAL_KC_PASSWORD'];
const ORIGIN = 'http://localhost:5173';
/** Le realm `admin` correspond au tenant `graal-admin` (dev/keycloak/README.md §1). */
const TENANT = 'graal-admin';

test.skip(!KC || !PASSWORD, 'Keycloak local absent (GRAAL_KC_URL / GRAAL_KC_PASSWORD non posés)');

/** Sert un env.js qui garde les mocks d'API mais force le vrai fournisseur OIDC. */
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

test('connexion réelle : code flow + PKCE S256 sur le realm du tenant', async ({ page }) => {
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

  // La requête d'autorisation doit porter le bon realm, le client public, et PKCE S256.
  const params = new URL(authorize.url()).searchParams;
  expect(authorize.url()).toContain(`${KC}/realms/admin/protocol/openid-connect/auth`);
  expect(params.get('client_id')).toBe('graal-ui');
  expect(params.get('response_type')).toBe('code');
  expect(params.get('code_challenge_method')).toBe('S256');
  expect(params.get('code_challenge')).toBeTruthy();
  expect(params.get('redirect_uri')).toBe(`${ORIGIN}/callback`);

  // Formulaire de connexion Keycloak (thème par défaut ; le thème `graal` viendra en J4).
  // ATTENDRE LA PAGE DE KEYCLOAK AVANT DE LA CAPTURER. `waitForRequest` rend la main dès que la
  // requête d'autorisation PART, pendant que le navigateur remplace encore la console par Keycloak :
  // une capture à cet instant échoue (« Page.captureScreenshot: Unable to capture screenshot »,
  // run web-live 36563322877 sur main, 2026-09-29 — 1 fois sur 2). On attend donc que le formulaire
  // du realm soit SERVI : c'est une assertion de plus sur le flux, pas une de moins.
  await page.waitForURL((url) => url.href.startsWith(`${KC}/realms/admin/`), { timeout: 15_000 });
  await expect(page.locator('#username')).toBeVisible();
  await page.waitForLoadState('load');
  mkdirSync(SHOTS, { recursive: true });
  await page.screenshot({ path: `${SHOTS}/oidc-keycloak.png`, animations: 'disabled' });
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD!);
  await page.locator('#kc-login').click();

  // `/$tenant/overview` redirige vers le projet (dernier ouvert, sinon le premier).
  await page.waitForURL(new RegExp(`^${ORIGIN}/${TENANT}/(overview|projects/[^/?]+)$`), { timeout: 30_000 });
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible();
  await page.screenshot({ path: `${SHOTS}/oidc-session.png`, animations: 'disabled' });

  // Les jetons vivent en sessionStorage, et nulle part ailleurs.
  const storage = await page.evaluate(() => ({
    session: Object.keys(window.sessionStorage),
    local: Object.keys(window.localStorage),
  }));
  const oidcKey = `oidc.user:${KC}/realms/admin:graal-ui`;
  expect(storage.session).toContain(oidcKey);
  expect(storage.local.filter((key) => key.startsWith('oidc.'))).toEqual([]);

  // Le jeton porte bien l'émetteur du realm et le client public en azp (contrat §6 du README).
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

test('renouvellement silencieux : l’iframe /silent-callback rend un nouveau jeton', async ({ page }) => {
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

  // On force un renouvellement : c'est exactement ce que fait `automaticSilentRenew` à
  // l'approche de l'expiration, via l'iframe cachée sur silent_redirect_uri.
  // Le spécifieur est une variable : il est résolu par le serveur Vite dans le navigateur, pas
  // par tsc (qui ne connaît pas les chemins /src/… servis à l'exécution).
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
