// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, type Page } from '@playwright/test';

/**
 * Socle des smokes **live** : la console parle à la VRAIE API (`graal-api` de `main`, proxifiée
 * par Vite sur `/api`) et au vrai Keycloak. Rien n'est simulé ; MSW n'est pas chargé.
 *
 * Préalables (poste de développement, 2026-09-25) :
 *   - `docker compose -f dev/compose.yaml up -d --wait` puis `dev/keycloak/bootstrap.sh` ;
 *   - `graal-api` sur `http://localhost:8080` (`dev/api-image.sh --build`) ;
 *   - le mot de passe de `platform-admin` dans `GRAAL_KC_PASSWORD` (lu depuis `dev/.env`,
 *     `PLATFORM_ADMIN_PASSWORD`) — jamais écrit dans un fichier suivi ni dans une capture.
 *
 * Sans `GRAAL_KC_PASSWORD`, chaque spec live se saute : le smoke mock (`pnpm e2e`) reste la CI.
 *
 * **L'origine doit être `localhost`, pas `127.0.0.1`** : le client public `graal-ui` n'autorise
 * que `http://localhost:5173/*`, et Keycloak compare les redirectUris à la lettre.
 *
 * **La base bouge sous les tests.** Elle est partagée par les cinq chantiers du week-end : un seed
 * rejoué ailleurs supprime puis recrée des projets (mesuré : l'identifiant de `previsions` a changé
 * entre deux exécutions). Un écran qui dépend du premier projet du tenant rend alors un squelette
 * pendant quelques secondes. D'où `LIVE_TIMEOUT` sur les attentes de contenu : c'est de la
 * patience, pas de la complaisance — l'assertion reste la même.
 *
 * **Le jeton d'accès dure 300 s** (mesuré : `exp - iat` du realm `admin`). Un test qui cumule
 * plusieurs attentes longues le dépasse, et l'écran reste alors en chargement pendant que la
 * console renouvelle : d'où 10 s et non 20, et des tests courts. Le renouvellement silencieux
 * lui-même est couvert par `login.spec.ts`.
 */
export const LIVE_TIMEOUT = 10_000;
export const SHOTS = resolve(import.meta.dirname, '../../../../../docs/porting/captures');
export const KC = process.env['GRAAL_KC_URL'] ?? 'http://localhost:8089';
export const USER = process.env['GRAAL_KC_USER'] ?? 'platform-admin';
export const PASSWORD = process.env['GRAAL_KC_PASSWORD'];
/** `GRAAL_LIVE_ORIGIN` : une console servie sur un autre port (poste partagé), déclaré aux redirectUris du realm. */
export const ORIGIN = process.env['GRAAL_LIVE_ORIGIN'] ?? 'http://localhost:5173';
/** Le realm `admin` correspond au tenant `graal-admin` (dev/keycloak/README.md §1). */
export const TENANT = process.env['GRAAL_LIVE_TENANT'] ?? 'graal-admin';
export const REALM = process.env['GRAAL_LIVE_REALM'] ?? 'admin';
export const LIVE = Boolean(PASSWORD);

export function ensureShots(): void {
  mkdirSync(SHOTS, { recursive: true });
}

/** Sert l'env.js « live » : vraie API sur /api/v1 (proxy Vite), vrai Keycloak, aucun mock. */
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
 * Erreurs de console. Chromium journalise « Failed to load resource … » pour TOUTE réponse
 * 4xx/5xx : on les garde à part, pour distinguer un écran cassé d'une réponse d'erreur attendue
 * (501 sur une fonction coupée, 500 connu du backend sur /costs).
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

/** Connexion RÉELLE : /login → lookup public → Keycloak (formulaire) → /callback → cible. */
export async function signInLive(page: Page, target: string): Promise<void> {
  await serveLiveEnv(page);
  await page.goto(`${ORIGIN}/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.locator('#username').fill(USER);
  await page.locator('#password').fill(PASSWORD ?? '');
  await page.locator('#kc-login').click();
  // Les entrées hors projet (`/$tenant/overview|jobs|workflows`) redirigent vers le projet.
  const redirects = /^\/[^/]+\/(overview|jobs|workflows)$/u.test(target);
  await page.waitForURL(
    (url) =>
      url.href.startsWith(`${ORIGIN}${target}`) ||
      (redirects && url.pathname.startsWith(`/${TENANT}/projects/`)),
    { timeout: 30_000 },
  );
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

/** Le jeton de la session courante, pour les mesures `fetch` faites depuis la page. */
export async function accessToken(page: Page): Promise<string> {
  return page.evaluate(
    ({ kc, realm }) => {
      const raw = window.sessionStorage.getItem(`oidc.user:${kc}/realms/${realm}:graal-ui`);
      return (JSON.parse(raw ?? '{}') as { access_token?: string }).access_token ?? '';
    },
    { kc: KC, realm: REALM },
  );
}
