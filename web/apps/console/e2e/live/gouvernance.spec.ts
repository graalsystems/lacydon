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
 * Acte 7b sur la VRAIE API : rôles, affectations (révocation réelle : `DELETE /assignments/{id}`),
 * audit (`GET /auditlogs` réel), et le badge « Agent » qui s'allume pendant que la console est
 * ouverte, sur un `POST /notifications` émis HORS du navigateur (`page.request`, l'équivalent d'un
 * curl). Rien n'est simulé.
 *
 * L'affectation révoquée est créée par le test lui-même (Job Reader pour platform-admin sur le
 * projet d'essai) : on ne révoque jamais une affectation qui sert à la démo.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD absent : smoke live sauté');
test.beforeAll(ensureShots);

const VND = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

async function api(
  page: Page,
  method: 'GET' | 'POST' | 'DELETE',
  path: string,
  resource: string,
  data?: unknown,
) {
  const token = await accessToken(page);
  const headers: Record<string, string> = {
    Authorization: `Bearer ${token}`,
    'X-Tenant': TENANT,
    Accept: VND(resource),
    ...(data !== undefined ? { 'Content-Type': VND(resource) } : {}),
  };
  const response = await page.request.fetch(`${ORIGIN}/api/v1${path}`, {
    method,
    headers,
    ...(data !== undefined ? { data: JSON.stringify(data) } : {}),
  });
  return response;
}

test('rôles : le catalogue système de graal-api, le détail de Project Owner et ses titulaires', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/roles`);

  await expect(page.getByTestId('roles-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  // Pas de compte figé : le catalogue seedé grandit par additions de Liquibase (49 → 50 avec
  // « Audit Reader », iam-updates-0.8, R2.4). On vérifie les rôles attendus, par la recherche.
  for (const role of ['Tenant Administrator', 'Audit Reader']) {
    await page.getByTestId('roles-list-search').fill(role);
    await expect(page.getByRole('link', { name: role, exact: true })).toBeVisible({ timeout: LIVE_TIMEOUT });
  }
  await page.getByTestId('roles-list-search').fill('');
  // platform-admin porte Tenant Administrator (créé le 2026-09-25, voir J3-13) : `GET /permissions`
  // rend `["/*"]` et le bouton devient actif. 15 s et non 5 : la chaîne `/me` → `/permissions`
  // passe derrière le 400 de `/assignments` et les 3 requêtes de son repli (mesuré : ~6 s).
  await expect(page.getByTestId('resource-list-primary-action')).toBeEnabled({ timeout: 15_000 });
  await shoot(page, 'live-roles');

  await page.getByTestId('roles-list-search').fill('Project Owner');
  await page.getByRole('link', { name: 'Project Owner', exact: true }).click();
  await page.waitForURL(/\/roles\/0000-0000-0000-0004(\?|$)/);
  await expect(page.getByTestId('role-detail')).toContainText('Project Owner', { timeout: LIVE_TIMEOUT });
  // Motifs mesurés sur graal-api : ["/job/*","/project/*"].
  await expect(page.getByTestId('role-permissions')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.getByTestId('role-permissions')).toContainText('/project/*');
  await shoot(page, 'live-role-detail');

  await page.getByTestId('tab-holders').click();
  await expect(page.getByTestId('role-holders')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.getByRole('row', { name: /platform-admin|Platform Admin/ }).first()).toBeVisible();
  await shoot(page, 'live-role-titulaires');

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});

test('affectations : révocation RÉELLE d’une affectation créée pour le test', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/roles/assignments`);
  await expect(page.getByTestId('assignments-list')).toBeVisible({ timeout: LIVE_TIMEOUT });

  const me = (await (await api(page, 'GET', '/me', 'user')).json()) as { id: string };
  const projects = (await (await api(page, 'GET', '/projects', 'project')).json()) as {
    id: string;
    name: string;
  }[];
  const project = projects.find((item) => item.name === 'essai-orchestrateur') ?? projects[0];
  expect(project).toBeTruthy();

  // ⚠️ D'ABORD, ÉCARTER UNE AFFECTATION IDENTIQUE LAISSÉE PAR UNE EXÉCUTION PRÉCÉDENTE.
  // `POST /assignments` porte un `on conflict … do nothing` : si la même affectation existe déjà,
  // l'API rend — depuis le correctif du 2026-09-27 — l'identifiant RÉEL de la ligne existante, avec
  // sa date d'origine. Or la liste de la console est triée par date et paginée à 20 : une
  // affectation de la veille est alors page 4, et la ligne cherchée plus bas est introuvable sur un
  // écran qui n'a rien de faux. Mesuré : ce test rouge avec une affectation du 26/09, vert en 6,2 s
  // dès qu'on l'a retirée.
  //
  // Avant le correctif, ce piège était MASQUÉ : l'API rendait un identifiant fantôme, jamais écrit
  // (201 puis 404 sur ce même identifiant). Corriger l'API a donc découvert une fragilité du test,
  // elle ne l'a pas créée. Ce que ce test veut est écrit dans son en-tête — « l'affectation révoquée
  // est créée par le test lui-même » — donc on s'assure qu'elle l'est vraiment.
  const existantes = (await (
    await api(
      page,
      'GET',
      `/assignments?resource_type=project&resource_id=${project!.id}`,
      'roleprincipalassignment',
    )
  ).json()) as { assignment: { id: string; role_id: string; principal_id: string } }[];
  for (const item of existantes.filter(
    (x) => x.assignment.role_id === '0000-0000-0000-0010' && x.assignment.principal_id === me.id,
  )) {
    await api(page, 'DELETE', `/assignments/${item.assignment.id}`, 'assignment');
  }

  // Job Reader (0000-0000-0000-0010) pour platform-admin sur le projet d'essai : à révoquer.
  const created = await api(page, 'POST', '/assignments', 'assignment', {
    resource_type: 'project',
    resource_id: project!.id,
    principal_type: 'user',
    principal_id: me.id,
    role_id: '0000-0000-0000-0010',
  });
  expect(created.status()).toBe(201);
  const assignment = (await created.json()) as { id: string };

  await page.reload();
  await expect(page.getByTestId('assignments-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  // La liste globale est cassée côté backend (`Unknown principal type client`) : la console
  // retombe sur les affectations par ressource, ce qui demande `/projects` puis une requête par
  // projet. D'où l'attente explicite.
  // La ligne de CETTE affectation, par son identifiant (`data-row-id`) — pas par le libellé du
  // rôle : le seed pose lui aussi un Job Reader (l'identité du job, pour `unseal.properties`), et
  // `/Job Reader/` rendait deux lignes sur une base neuve (CI web-live, 2026-09-29).
  const row = page.locator(`tr[data-row-id="${assignment.id}"]`);
  await expect(row).toBeVisible({ timeout: 20_000 });
  await expect(row).toContainText('Job Reader');
  await shoot(page, 'live-assignations');

  const deletes: string[] = [];
  page.on('response', (response) => {
    if (response.request().method() === 'DELETE')
      deletes.push(`${response.status()} ${new URL(response.url()).pathname}`);
  });
  await page.getByTestId(`revoke-${assignment.id}`).click();
  await expect(page.getByTestId('revoke-dialog')).toBeVisible();
  await page.getByTestId('revoke-dialog-confirm').click();
  await expect(page.getByText(/Rôle « Job Reader » révoqué pour/)).toBeVisible();
  await expect(row).toHaveCount(0);
  expect(deletes).toContain(`202 /api/v1/assignments/${assignment.id}`);
  await shoot(page, 'live-assignations-revocation');

  // L'API ne la connaît plus.
  expect((await api(page, 'GET', `/assignments/${assignment.id}`, 'assignment')).status()).toBe(404);

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});

test('audit : GET /auditlogs réel, les connexions de platform-admin', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/audit`);

  await expect(page.getByTestId('audit-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.locator('[data-audit-type="login"]').first()).toBeVisible();
  await expect(page.getByRole('row', { name: /platform-admin|Platform Admin/ }).first()).toBeVisible();
  await shoot(page, 'live-audit');

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});

test('badge Agent : un POST /notifications émis hors du navigateur allume la cloche en moins de 8 s', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/roles`);
  // Tout ce qui était là avant est lu : seule la nouvelle notification comptera.
  const bell = page.getByRole('button', { name: 'Notifications' });
  if (await page.getByTestId('notifications-unread').count()) {
    await bell.click();
    await page.getByRole('button', { name: 'Tout marquer comme lu' }).click();
    await page.keyboard.press('Escape');
  }
  await expect(page.getByTestId('notifications-unread')).toHaveCount(0);

  const me = (await (await api(page, 'GET', '/me', 'user')).json()) as { id: string };
  const stamp = new Date().toISOString();
  const subject = `agent-mcp a lancé job_conso_temp (${stamp})`;
  const posted = await api(page, 'POST', '/notifications', 'notification', {
    icon: 'agent',
    to: me.id,
    subject,
    body: 'run #1 · via MCP',
    vars: { actor: 'agent-mcp', kind: 'agent', tool: 'run_job', at: stamp },
  });
  expect([200, 201]).toContain(posted.status());
  const before = Date.now();

  // `NotificationManager` garde `subList(0, 10)` — les DIX PREMIÈRES — par destinataire, en
  // mémoire : une fois la boîte pleine, `POST /notifications` répond 200 et **jette** la
  // notification. Mesuré (10 avant, 10 après, la nouvelle absente). Le test ne peut alors rien
  // prouver : il se saute en nommant le défaut, plutôt que de valider un badge allumé par une
  // notification plus ancienne. Voir docs/handoff/J3-13.md, « à faire par le backend ».
  const stored = (await (await api(page, 'GET', '/notifications', 'notification')).json()) as {
    subject?: string;
  }[];
  test.skip(
    !stored.some((item) => item.subject === subject),
    `boîte pleine (${stored.length} notifications) : le backend a jeté le POST — plafond de 10 dans NotificationManager`,
  );

  await expect(page.getByTestId('notifications-unread')).toBeVisible({ timeout: 8_000 });
  const latency = Date.now() - before;
  await bell.click();
  const item = page.locator('[data-notification-kind="agent"][data-unread="true"]').first();
  await expect(item).toContainText('agent-mcp a lancé job_conso_temp');
  await shoot(page, 'live-badge-agent');
  test.info().annotations.push({ type: 'latence-badge-ms', description: String(latency) });

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});
