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
 * Lot L07 sur la VRAIE API : connexions de données d'un projet, recherche du catalogue, lignage,
 * qualité et lignage d'un run, aperçu d'une étape low-code. Même socle que les autres smokes live
 * (`live.ts`) : sautés sans `GRAAL_KC_PASSWORD`.
 *
 *   GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/l07-donnees.spec.ts
 *
 * Facultatifs : `GRAAL_LIVE_LOWCODE_JOB_ID` (un job low-code AVEC définition : l'onglet Aperçu lance
 * un vrai run éphémère et attend son tableau) et `GRAAL_LIVE_LINEAGE_RUN` (`<jobId>/<runId>` d'un run
 * qui a émis OpenLineage et un rapport de qualité). Sans eux, ces deux tests se sautent.
 *
 * La connexion créée (une API REST publique, sans secret) est supprimée à la fin, par l'API.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD absent : smoke live sauté');
test.beforeAll(ensureShots);

const LOWCODE_JOB = process.env['GRAAL_LIVE_LOWCODE_JOB_ID'];
const LINEAGE_RUN = process.env['GRAAL_LIVE_LINEAGE_RUN'];

async function api(page: Page, method: 'GET' | 'DELETE', path: string) {
  const token = await accessToken(page);
  return page.request.fetch(`${ORIGIN}/api/v1${path}`, {
    method,
    headers: { Authorization: `Bearer ${token}`, 'X-Tenant': TENANT, Accept: 'application/*+json' },
  });
}

async function firstProject(page: Page): Promise<string> {
  const response = await api(page, 'GET', '/projects');
  expect(response.status()).toBe(200);
  const body = (await response.json()) as { id: string }[] | { content?: { id: string }[] };
  const projects = Array.isArray(body) ? body : (body.content ?? []);
  expect(projects.length, 'aucun projet lisible dans le locataire').toBeGreaterThan(0);
  return projects[0]!.id;
}

test('connexions : liste, création d’une API REST sans secret, test, suppression', async ({ page }) => {
  test.setTimeout(120_000);
  const { errors } = watchConsole(page);
  // `/$tenant/connections` redirige vers un projet : on entre par la liste des projets.
  await signInLive(page, `/${TENANT}/projects`);
  const projectId = await firstProject(page);
  await page.goto(`${ORIGIN}/${TENANT}/projects/${projectId}/connections`);
  await expect(page.getByTestId('connections-list')).toBeVisible({ timeout: LIVE_TIMEOUT });

  const name = `e2e-l07-${Date.now().toString(36)}`;
  await page.goto(`${ORIGIN}/${TENANT}/projects/${projectId}/connections/new`);
  await page.locator('#field-name').fill(name);
  await page.locator('#field-type').click();
  await page.getByRole('option', { name: 'API REST', exact: true }).click();
  await page.locator('#field-baseUrl').fill('https://odre.opendatasoft.com');
  // Un chemin sans requête : le backend n'accepte que des caractères sûrs (pas de « ? »).
  await page.locator('#field-path').fill('/api/explore/v2.1/catalog/datasets');
  await page.getByTestId('connection-form-submit').click();
  await page.waitForURL(
    (url) => /\/connections\/[^/]+$/u.test(url.pathname) && !url.pathname.endsWith('/new'),
    {
      timeout: LIVE_TIMEOUT,
    },
  );
  const connectionId = new URL(page.url()).pathname.split('/').at(-1)!;
  try {
    await expect(page.getByTestId('connection-summary')).toContainText('https://odre.opendatasoft.com');
    await page.getByTestId('tab-test').click();
    await page.getByTestId('connection-test-run').click();
    // Joignable ou non selon la sortie réseau de graal-api : un RÉSULTAT dans les deux cas, jamais une panne.
    await expect(page.getByTestId('connection-test-result')).toBeVisible({ timeout: 30_000 });
    await shoot(page, 'live-l07-connexion-test');
  } finally {
    const removed = await api(page, 'DELETE', `/projects/${projectId}/connections/${connectionId}`);
    expect([202, 204, 404]).toContain(removed.status());
  }
  expect(errors).toEqual([]);
});

test('catalogue : la recherche serveur répond (GET /tables?search)', async ({ page }) => {
  const { errors } = watchConsole(page);
  await signInLive(page, `/${TENANT}/catalog`);
  await page.getByTestId('catalog-search-input').fill('a');
  await page.getByTestId('catalog-search-submit').click();
  await expect(page.getByTestId('catalog-search-results')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.locator('[data-testid="resource-state-error"]')).toHaveCount(0);
  await shoot(page, 'live-l07-catalogue-recherche');
  expect(errors).toEqual([]);
});

test('lignage : la liste des jeux (GET /lineage/datasets), puis le graphe du premier', async ({ page }) => {
  const { errors } = watchConsole(page);
  await signInLive(page, `/${TENANT}/lineage`);
  const datasets = page.getByTestId('lineage-datasets');
  await expect(datasets).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.locator('[data-testid="resource-state-error"]')).toHaveCount(0);
  const first = datasets.locator('tbody a').first();
  if (await first.count()) {
    await first.click();
    await page.waitForURL((url) => url.pathname === `/${TENANT}/lineage/graph`);
    await expect(page.getByTestId('lineage-graph')).toBeVisible({ timeout: LIVE_TIMEOUT });
    await shoot(page, 'live-l07-lignage-graphe');
  }
  expect(errors).toEqual([]);
});

test('run : onglets Qualité et Lignage d’un run réel', async ({ page }) => {
  test.skip(!LINEAGE_RUN, 'GRAAL_LIVE_LINEAGE_RUN absent (<jobId>/<runId>)');
  const { errors } = watchConsole(page);
  const [jobId, runId] = LINEAGE_RUN!.split('/');
  await signInLive(page, `/${TENANT}/projects`);
  const job = await api(page, 'GET', `/jobs/${jobId}`);
  const projectId = ((await job.json()) as { project_id: string }).project_id;
  await page.goto(`${ORIGIN}/${TENANT}/projects/${projectId}/jobs/${jobId}/runs/${runId}?tab=quality`);
  await expect(page.getByTestId('run-quality')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await page.getByTestId('tab-lineage').click();
  await expect(page.getByTestId('run-lineage')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-l07-run-lignage');
  expect(errors).toEqual([]);
});

test('job low-code : aperçu d’une étape sur un run éphémère', async ({ page }) => {
  test.skip(!LOWCODE_JOB, 'GRAAL_LIVE_LOWCODE_JOB_ID absent');
  test.setTimeout(600_000);
  const { errors } = watchConsole(page);
  await signInLive(page, `/${TENANT}/projects`);
  const job = await api(page, 'GET', `/jobs/${LOWCODE_JOB}`);
  const projectId = ((await job.json()) as { project_id: string }).project_id;
  await page.goto(`${ORIGIN}/${TENANT}/projects/${projectId}/jobs/${LOWCODE_JOB}?tab=preview`);
  await page.getByTestId('job-preview-form-submit').click();
  await expect(page.getByTestId('job-preview-status')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.getByTestId('job-preview-result').or(page.getByRole('alert'))).toBeVisible({
    timeout: 540_000,
  });
  await shoot(page, 'live-l07-job-apercu');
  expect(errors).toEqual([]);
});
