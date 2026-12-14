// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des routes réelles. Definition of done du dépôt : chaque route se rend **sans une
 * seule erreur de console**, et laisse une capture dans docs/design/routes/.
 *
 * L'application tourne sur les mocks (`GRAAL_MOCKS=1` dans public/env.js) : ni graal-api ni
 * Keycloak ne démarrent encore. Le parcours de connexion exercé ici est donc le vrai
 * enchaînement de routes (/login → /callback → /$tenant/…), avec le fournisseur local.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const TENANT = 'energie-demo';
/** Premier projet du tenant de démo : celui vers lequel `/$tenant/overview` redirige sur un poste neuf. */
const PROJECT = 'prj_conso';
const PROJECT_HOME = `/${TENANT}/projects/${PROJECT}`;

/**
 * `allowResourceErrors` : Chromium journalise « Failed to load resource … 404 » pour TOUTE
 * réponse 4xx, y compris celle qu'un test provoque exprès (organisation inconnue). Ce n'est pas
 * une erreur de l'application — on ne la tolère que dans les tests qui la déclenchent.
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

/** Parcours complet : /login → redirection → /callback → route applicative. */
async function signIn(page: Page, target = PROJECT_HOME) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL(`**${target}`);
  // L'URL change avant que la coquille soit montée : sans cette attente, un raccourci clavier
  // envoyé tout de suite arrive avant que l'écouteur de ⌘K/⌘J existe.
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test('utilisateur ordinaire : GET /tenants jamais demandé, sélecteur replié, 0 erreur console sur chaque écran', async ({
  page,
}) => {
  // f65384f9 : la liste des locataires est réservée à l'administrateur de la plateforme. Sur dev
  // (2026-10-15, claire sur energie-demo), la console la demandait quand même à chaque écran : 403,
  // donc « Failed to load resource » en console. Elle ne la demande plus qu'au realm `admin`.
  await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
  // AUCUNE tolérance : pas même une ressource en échec.
  const errors = watchConsole(page);
  const listes: number[] = [];
  page.on('response', (response) => {
    if (new URL(response.url()).pathname === '/api/v1/tenants') listes.push(response.status());
  });
  await signIn(page);
  const selecteur = page.getByRole('button', { name: /organisation|tenant/iu });
  await expect(selecteur).toContainText(TENANT);
  await selecteur.click();
  await expect(page.getByRole('menuitem').filter({ hasText: TENANT })).toHaveCount(1);
  await expect(page.getByRole('menuitem').filter({ hasText: 'collectivite-nord' })).toHaveCount(0);
  await shoot(page, 'selecteur-locataire-403');
  await page.keyboard.press('Escape');
  // Chaque écran monte sa propre coquille : on en parcourt plusieurs, de familles différentes.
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
  expect(listes).toEqual([]);
  expect(errors).toEqual([]);
});

test('administrateur de la plateforme : le sélecteur liste tous les locataires', async ({ page }) => {
  const errors = watchConsole(page);
  const listes: number[] = [];
  page.on('response', (response) => {
    if (new URL(response.url()).pathname === '/api/v1/tenants') listes.push(response.status());
  });
  await signIn(page);
  const selecteur = page.getByRole('button', { name: /organisation|tenant/iu });
  await selecteur.click();
  await expect(page.getByRole('menuitem').filter({ hasText: 'collectivite-nord' })).toHaveCount(1);
  await expect(page.getByRole('menuitem').filter({ hasText: 'graal-admin' })).toHaveCount(1);
  await page.keyboard.press('Escape');
  expect(listes).toEqual([200]);
  expect(errors).toEqual([]);
});

test('/ redirige vers /login tant qu’aucune organisation n’est connue', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto('/');
  await expect(page).toHaveURL(/\/login$/);
  expect(errors).toEqual([]);
});

test('/login — le lookup tenant → realm mène au fournisseur d’identité', async ({ page }) => {
  const errors = watchConsole(page, true);
  await page.goto('/login');
  await expect(page.getByRole('heading', { level: 1 })).toBeVisible();
  await expect(page.getByLabel('Organisation')).toBeVisible();
  await expect(page.getByRole('contentinfo')).toContainText('Hébergé sur');
  await shoot(page, 'login');

  await page.getByLabel('Organisation').fill('Énergie Démo');
  await page.getByRole('button', { name: 'Continuer' }).click();
  await expect(page.getByText('Identifiant invalide')).toBeVisible();

  await page.getByLabel('Organisation').fill('tenant-qui-nexiste-pas');
  await page.getByRole('button', { name: 'Continuer' }).click();
  await expect(page.getByText('Organisation inconnue')).toBeVisible();
  await shoot(page, 'login-erreur');

  expect(errors).toEqual([]);
});

test('/callback termine la connexion et mène à la vue d’ensemble du projet', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto('/login');
  await page.getByLabel('Organisation').fill(TENANT);
  await page.getByRole('button', { name: 'Continuer' }).click();
  // `/$tenant/overview` redirige vers le projet : le projet est DANS l'URL.
  await page.waitForURL(new RegExp(`${PROJECT_HOME}$`));
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible();
  expect(errors).toEqual([]);
});

test('/callback hors du flow affiche une sortie, sans page blanche', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto('/callback');
  await expect(page.locator('[data-callback-state="failed"]')).toBeVisible();
  await expect(page.getByRole('button', { name: 'Revenir à la connexion' })).toBeVisible();
  await shoot(page, 'callback');
  expect(errors).toEqual([]);
});

test('/silent-callback ne rend rien et ne casse rien', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto('/silent-callback');
  await expect(page.locator('[data-silent-renew]')).toHaveCount(1);
  await shoot(page, 'silent-callback');
  expect(errors).toEqual([]);
});

test('/$tenant/projects/$projectId — shell complet, compteurs et activité récente', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page);
  await expect(page.getByRole('heading', { name: 'Vue d’ensemble' })).toBeVisible();
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toBeVisible();
  await expect(page.getByRole('button', { name: 'Changer d’organisation' })).toContainText(TENANT);
  await expect(page.getByRole('heading', { name: 'Activité récente' })).toBeVisible();
  await shoot(page, 'overview');
  expect(errors).toEqual([]);
});

test('/$tenant redirige vers la vue d’ensemble du projet', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page);
  await page.goto(`/${TENANT}`);
  await expect(page).toHaveURL(new RegExp(`${PROJECT_HOME}$`));
  expect(errors).toEqual([]);
});

test('/$tenant/projects/$projectId/jobs — tableau alimenté par les mocks à états', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT_HOME}/jobs`);
  await expect(page.getByRole('heading', { name: 'Jobs' })).toBeVisible();
  await expect(page.getByRole('row')).not.toHaveCount(0);
  await expect(page.getByRole('link', { name: 'conso-regionale-daily' })).toBeVisible();
  await shoot(page, 'jobs');
  // Le NOM mène au job, pas à son dernier run (prod, 2026-10-30) ; la colonne « Dernier run » mène au run.
  await page.getByRole('link', { name: 'conso-regionale-daily' }).click();
  await page.waitForURL((url) => new RegExp(`${PROJECT_HOME}/jobs/[^/]+$`).test(url.pathname));
  expect(errors).toEqual([]);
});

test('⌘K ouvre la palette et ⌘J le panneau Agents', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page);
  await page.keyboard.press('Control+k');
  await expect(page.getByRole('dialog')).toBeVisible();
  await shoot(page, 'palette');
  await page.keyboard.press('Escape');
  await expect(page.getByRole('dialog')).toHaveCount(0);
  // Le panneau Agents passe AU-DESSUS de la page (2026-10-30) : la zone de contenu garde sa largeur,
  // le focus entre dans le panneau, Échap le ferme.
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

test('la barre latérale se replie de 240 à 52 px', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page);
  const sidebar = page.getByRole('navigation', { name: 'Navigation principale' });
  expect((await sidebar.boundingBox())?.width).toBe(240);
  await page.getByRole('button', { name: 'Réduire la barre latérale' }).first().click();
  await expect(page.locator('[data-slot="sidebar"]').first()).toHaveAttribute('data-state', 'collapsed');
  await page.waitForTimeout(400);
  expect((await sidebar.boundingBox())?.width).toBe(52);
  await shoot(page, 'sidebar-repliee');
  expect(errors).toEqual([]);
});

test('/$tenant/projects/$projectId/jobs/$jobId/runs/$runId — détail de run et logs', async ({ page }) => {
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
  // Les lignes arrivent par le flux SSE (`…/logs/stream`), pas par une relecture du journal entier.
  await expect(log.locator('[data-index]').first()).toBeVisible();
  // Le téléchargement demande le journal complet au serveur (`…/logs/download`), pas l'écran borné.
  const [download] = await Promise.all([
    page.waitForEvent('download'),
    page.getByRole('button', { name: 'Télécharger les logs' }).click(),
  ]);
  expect(download.suggestedFilename()).toMatch(/\.log$/);
  await shoot(page, 'run');
  expect(errors).toEqual([]);
});

test('lancer un job crée un run qui progresse (mocks à états)', async ({ page }) => {
  const errors = watchConsole(page);
  await signIn(page, `${PROJECT_HOME}/jobs`);
  await page
    .getByRole('row', { name: /eco2mix-ingest/ })
    .getByRole('button', { name: 'Actions du job' })
    .click();
  await page.getByRole('menuitem', { name: 'Lancer maintenant' }).click();
  await page.waitForURL(new RegExp(`${PROJECT_HOME}/jobs/.+/runs/run_.+`));
  // 15 s : sous la charge de la CI (351 specs en parallèle), le run créé par le mock à états met plus
  // de 5 s à s'afficher (rouge 2 fois en CI le 2026-11-04, 6/6 vert en local).
  await expect(page.getByRole('heading', { name: /Run #/ })).toBeVisible({ timeout: 15_000 });
  expect(errors).toEqual([]);
});

test('une route applicative sans session renvoie sur /login', async ({ page }) => {
  const errors = watchConsole(page);
  await page.goto(`/${TENANT}/jobs`);
  await expect(page).toHaveURL(/\/login\?/);
  await expect(page).toHaveURL(new RegExp(`tenant=${TENANT}`));
  expect(errors).toEqual([]);
});

test('thème graal-night : les deux modes rendent sans erreur, un thème retiré retombe dessus', async ({
  page,
}) => {
  const errors = watchConsole(page);
  await signIn(page);
  // `or` (une direction de J2) et `graal` (Graphite) sont retirés, mais encore mémorisés dans des
  // navigateurs : ils retombent sur graal-night et gardent le mode choisi.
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
