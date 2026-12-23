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
 * Lot L07 on the REAL API: a project's data connections, catalog search, lineage,
 * quality and lineage of a run, preview of a low-code step. Same foundation as the other live smoke tests
 * (`live.ts`): skipped without `GRAAL_KC_PASSWORD`.
 *
 *   GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/l07-data.spec.ts
 *
 * Optional: `GRAAL_LIVE_LOWCODE_JOB_ID` (a low-code job WITH a definition: the Preview tab launches
 * a real ephemeral run and waits for its table) and `GRAAL_LIVE_LINEAGE_RUN` (`<jobId>/<runId>` of a run
 * that emitted OpenLineage and a quality report). Without them, these two tests skip themselves.
 *
 * The created connection (a public REST API, without secret) is deleted at the end, through the API.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD not set: live smoke test skipped');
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

test('connections: list, creation of a REST API without a secret, test, deletion', async ({ page }) => {
  test.setTimeout(120_000);
  const { errors } = watchConsole(page);
  // `/$tenant/connections` redirects to a project: we enter through the project list.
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
  // A path without a query: the backend only accepts safe characters (no "?").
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
    // Reachable or not depending on graal-api's network egress: a RESULT in both cases, never a failure.
    await expect(page.getByTestId('connection-test-result')).toBeVisible({ timeout: 30_000 });
    await shoot(page, 'live-l07-connection-test');
  } finally {
    const removed = await api(page, 'DELETE', `/projects/${projectId}/connections/${connectionId}`);
    expect([202, 204, 404]).toContain(removed.status());
  }
  expect(errors).toEqual([]);
});

test('catalog: server-side search answers (GET /tables?search)', async ({ page }) => {
  const { errors } = watchConsole(page);
  await signInLive(page, `/${TENANT}/catalog`);
  await page.getByTestId('catalog-search-input').fill('a');
  await page.getByTestId('catalog-search-submit').click();
  await expect(page.getByTestId('catalog-search-results')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.locator('[data-testid="resource-state-error"]')).toHaveCount(0);
  await shoot(page, 'live-l07-catalog-search');
  expect(errors).toEqual([]);
});

test('lineage: the dataset list (GET /lineage/datasets), then the graph of the first one', async ({
  page,
}) => {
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
    await shoot(page, 'live-l07-lineage-graph');
  }
  expect(errors).toEqual([]);
});

test('run: Quality and Lineage tabs of a real run', async ({ page }) => {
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
  await shoot(page, 'live-l07-run-lineage');
  expect(errors).toEqual([]);
});

test('low-code job: preview of a step on an ephemeral run', async ({ page }) => {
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
  await shoot(page, 'live-l07-job-preview');
  expect(errors).toEqual([]);
});
