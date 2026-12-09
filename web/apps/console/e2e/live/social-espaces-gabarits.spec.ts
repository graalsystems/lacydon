// SPDX-License-Identifier: Apache-2.0
import { expect, test, type Page } from '@playwright/test';
import {
  accessToken,
  ensureShots,
  LIVE,
  LIVE_TIMEOUT,
  ORIGIN,
  shoot,
  signInLive,
  TENANT,
  watchConsole,
} from './live';

/**
 * Volet social (#52), espaces rattachés et démarrables (#55), gabarits low-code (#54) sur la VRAIE
 * API. Même socle que les autres smokes live (`live.ts`) : sautés sans `GRAAL_KC_PASSWORD`.
 *
 * Pile locale (défaut, `platform-admin` sur `graal-admin`) :
 *   GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/social-espaces-gabarits.spec.ts
 * Plateforme déployée (dev), un utilisateur du locataire de démonstration :
 *   GRAAL_LIVE_ORIGIN=https://app.dev.graal.systems GRAAL_KC_URL=<Keycloak de dev> \
 *   GRAAL_LIVE_TENANT=energie-demo GRAAL_LIVE_REALM=<realm du locataire> GRAAL_KC_USER=claire \
 *   GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/social-espaces-gabarits.spec.ts
 * Le mot de passe ne s'écrit nulle part (ni fichier suivi, ni capture).
 *
 * Démarrer / arrêter un espace exige un cluster : le test ne tourne que si
 * `GRAAL_LIVE_WORKSPACE_ID` désigne un espace EXISTANT du locataire (il le remet dans l'état trouvé).
 *
 * Tout ce que les tests créent (graphe, commentaire, réaction, abonnement) est retiré à la fin.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD absent : smoke live sauté');
test.beforeAll(ensureShots);

const WORKSPACE = process.env['GRAAL_LIVE_WORKSPACE_ID'];

/** Appel direct à l'API, jeton de la session : mesures et nettoyage. */
async function api(
  page: Page,
  method: 'GET' | 'POST' | 'DELETE',
  path: string,
  accept = 'application/*+json',
) {
  const token = await accessToken(page);
  return page.request.fetch(`${ORIGIN}/api/v1${path}`, {
    method,
    headers: { Authorization: `Bearer ${token}`, 'X-Tenant': TENANT, Accept: accept },
  });
}

async function firstProject(page: Page): Promise<{ id: string; name?: string }> {
  const response = await api(page, 'GET', '/projects');
  expect(response.status()).toBe(200);
  const body = (await response.json()) as { id: string; name?: string }[] | { content?: { id: string }[] };
  const projects = Array.isArray(body) ? body : (body.content ?? []);
  expect(projects.length, 'aucun projet lisible dans le locataire').toBeGreaterThan(0);
  return projects[0]!;
}

test('activité : le fil du projet, « Suivre » écrit une activité, réaction et commentaire réels', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/projects`);
  const project = await firstProject(page);
  const me = (await (await api(page, 'GET', '/me')).json()) as { id: string };
  const followers = (await (await api(page, 'GET', `/projects/${project.id}/followers`)).json()) as {
    id: string;
  }[];
  const wasFollowing = followers.some((follower) => follower.id === me.id);

  await page.goto(`${ORIGIN}/${TENANT}/projects/${project.id}`);
  const follow = page.getByTestId('project-follow');
  await expect(follow).toHaveAttribute('data-following', wasFollowing ? 'true' : 'false', {
    timeout: LIVE_TIMEOUT,
  });
  // Ne plus suivre puis suivre (ou l'inverse) : l'état final est celui trouvé, et un `projectfollow`
  // vient d'être écrit par graal-api.
  if (wasFollowing) await follow.click();
  await expect(follow).toHaveAttribute('data-following', 'false', { timeout: LIVE_TIMEOUT });
  await follow.click();
  await expect(follow).toHaveAttribute('data-following', 'true', { timeout: LIVE_TIMEOUT });

  await page.getByTestId('overview-activity').click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/projects/${project.id}/activity`);
  const feed = page.getByTestId('project-feed');
  await expect(feed).toBeVisible({ timeout: LIVE_TIMEOUT });
  const item = feed.locator('li[data-verb="projectfollow"]').first();
  await expect(item).toBeVisible({ timeout: LIVE_TIMEOUT });
  const activityId = ((await item.getAttribute('data-testid')) ?? '').replace(/^activity-/u, '');
  expect(activityId).not.toBe('');

  // Réaction : posée puis retirée (une par utilisateur au backend).
  const like = page.getByTestId(`activity-${activityId}-react-like`);
  await like.click();
  await expect(like).toHaveAttribute('aria-pressed', 'true', { timeout: LIVE_TIMEOUT });
  // Commentaire : écrit, relu, puis supprimé par son auteur.
  await page.getByTestId(`activity-${activityId}-comments-toggle`).click();
  const text = `smoke live ${Date.now().toString(36)}`;
  await page.getByTestId(`activity-${activityId}-comment-form`).locator('#field-comment').fill(text);
  await page.getByTestId(`activity-${activityId}-comment-form-submit`).click();
  const comments = page.getByTestId(`activity-${activityId}-comments`);
  await expect(comments).toContainText(text, { timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-social-activite');
  await comments.locator('li', { hasText: text }).locator('[data-testid$="-delete"]').click();
  await expect(comments).not.toContainText(text, { timeout: LIVE_TIMEOUT });
  await like.click();
  await expect(like).toHaveAttribute('aria-pressed', 'false', { timeout: LIVE_TIMEOUT });

  // Profil : « Mon fil » et « Abonnements » (le projet suivi y figure).
  await page.goto(`${ORIGIN}/${TENANT}/me?tab=following`);
  await expect(page.getByTestId('following-list')).toContainText(project.name ?? project.id, {
    timeout: LIVE_TIMEOUT,
  });
  await shoot(page, 'live-social-abonnements');

  // État d'origine.
  if (!wasFollowing) {
    const removed = await api(page, 'DELETE', `/following/projects/${project.id}`);
    expect(removed.status()).toBe(204);
  }
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});

test('espace de travail : arrêter puis redémarrer, statut relu', async ({ page }) => {
  test.skip(!WORKSPACE, 'GRAAL_LIVE_WORKSPACE_ID absent : il faut un espace existant sur un cluster');
  test.setTimeout(6 * 60_000);
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/workspaces/${WORKSPACE}`);
  const status = page.getByTestId('workspace-detail').locator('[data-status]').first();
  await expect(status).toBeVisible({ timeout: LIVE_TIMEOUT });
  const start = page.getByTestId(`workspace-start-${WORKSPACE}`);
  const stop = page.getByTestId(`workspace-stop-${WORKSPACE}`);
  const wasUp = await stop.isVisible();
  if (wasUp) {
    await stop.click();
    await expect(status).toHaveAttribute('data-status', 'stopped', { timeout: 3 * 60_000 });
    await shoot(page, 'live-espace-arrete');
    await start.click();
    await expect(status).toHaveAttribute('data-status', /starting|pending|running/u, { timeout: 60_000 });
  } else {
    await start.click();
    await expect(status).toHaveAttribute('data-status', /starting|pending|running/u, { timeout: 60_000 });
    await shoot(page, 'live-espace-demarre');
    await stop.click();
    await expect(status).toHaveAttribute('data-status', 'stopped', { timeout: 3 * 60_000 });
  }
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});

test('gabarit : galerie, rendu ouvert dans l’éditeur, « Vérifier » par le vrai moteur', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/editor/templates`);
  const list = page.getByTestId('templates-list');
  await expect(list).toContainText('moyenne-par-groupe-s3', { timeout: LIVE_TIMEOUT });
  await page.goto(`${ORIGIN}/${TENANT}/editor/templates/moyenne-par-groupe-s3`);
  await expect(page.getByTestId('template-parameters')).toContainText('measure_column', {
    timeout: LIVE_TIMEOUT,
  });
  const name = `c13-live-gabarit-${Date.now().toString(36)}`;
  await page.locator('#field-graphName').fill(name);
  await page.getByTestId('template-form-submit').click();
  await page.waitForURL(
    (url) => /\/editor\/[^/]+$/u.test(url.pathname) && !url.pathname.endsWith('/templates'),
    {
      timeout: 20_000,
    },
  );
  const graphId = page.url().split('/').pop() ?? '';
  try {
    await expect(page.getByTestId('editor-canvas').locator('.react-flow__node')).toHaveCount(3, {
      timeout: LIVE_TIMEOUT,
    });
    await page.getByTestId('editor-verify').click();
    const dialog = page.getByTestId('editor-verify-dialog');
    await expect(dialog).toContainText('Le moteur accepte ce DAG', { timeout: 30_000 });
    await expect(page.getByTestId('editor-verify-schemas')).toContainText('mean_consommation');
    await shoot(page, 'live-gabarit-verifier');
  } finally {
    const removed = await api(page, 'DELETE', `/graphs/${graphId}`);
    test.info().annotations.push({ type: 'delete-graph', description: String(removed.status()) });
  }
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});
