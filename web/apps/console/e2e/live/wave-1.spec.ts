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
 * Wave 1 (acts 2, 3, 4) on the REAL API: projects (list, creation — the `MISSING_OWNER` path),
 * overview, jobs, workflows, editor and **real code export** (API → low-code → zip).
 * What depends on a real run (run detail, `X-Cursor` logs) waits for workstream 12: not simulated.
 *
 * Everything the test creates carries the `c13-live-` prefix and is deleted at the end of the test.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD not set: live smoke test skipped');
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
  return page.request.fetch(`${ORIGIN}/api/v1${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${token}`,
      'X-Tenant': TENANT,
      Accept: VND(resource),
      ...(data !== undefined ? { 'Content-Type': VND(resource) } : {}),
    },
    ...(data !== undefined ? { data: JSON.stringify(data) } : {}),
  });
}

test('projects: real list, creation by a graal-ui user (owner set), overview', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/projects`);

  await expect(page.getByTestId('projects-list')).toBeVisible({ timeout: LIVE_TIMEOUT });
  // At least one real project: we do not freeze a name, the seed of the other workstreams recreates them.
  await expect(page.getByTestId('projects-list').getByRole('link').first()).toBeVisible({
    timeout: LIVE_TIMEOUT,
  });
  await shoot(page, 'live-projects');

  // Creation: the reference form, on the real route (Content-Type vnd project+json).
  // `.first()`: on an empty list, the empty state carries a second creation button (same testid).
  await page.getByTestId('resource-list-primary-action').first().click();
  await page.waitForURL(`**/${TENANT}/projects/new`);
  const name = `c13-live-${Date.now().toString(36)}`;
  await page.locator('#field-name').fill(name);
  await page.locator('#field-description').fill('created by the live smoke of workstream 13');
  const posts: string[] = [];
  page.on('response', (response) => {
    if (response.request().method() === 'POST')
      posts.push(`${response.status()} ${new URL(response.url()).pathname}`);
  });
  await page.getByTestId('project-form-submit').click();
  await page.waitForURL(new RegExp(`/${TENANT}/projects/[0-9a-f-]{36}$`), { timeout: 20_000 });
  expect(posts).toContain('201 /api/v1/projects');
  const projectId = page.url().split('/').pop() ?? '';

  // Overview served by GET /projects/{id}, /stats, /runs.
  await expect(page.getByTestId('project-overview')).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.getByTestId('project-overview')).toContainText(name);
  await expect(page.getByTestId('resource-state-empty')).toBeVisible();
  await shoot(page, 'live-project-overview');

  // The owner is indeed the signed-in user (the MISSING_OWNER path of a machine token).
  const me = (await (await api(page, 'GET', '/me', 'user')).json()) as { id: string };
  const project = (await (await api(page, 'GET', `/projects/${projectId}`, 'project')).json()) as {
    owner?: string;
  };
  expect(project.owner).toBe(me.id);

  // Cleanup.
  const removed = await api(page, 'DELETE', `/projects/${projectId}`, 'project');
  test.info().annotations.push({ type: 'delete-project', description: String(removed.status()) });

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});

test('jobs and workflows: real lists (empty), workflow wizard', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/jobs`);
  // The jobs screen is not built on `ResourceListPage` (it predates the patterns): it has no
  // list `data-testid`. We check the title and the pagination footer, which are authoritative.
  await expect(page.getByRole('heading', { name: 'Jobs' })).toBeVisible({ timeout: LIVE_TIMEOUT });
  await expect(page.getByText(/sur 0|sur [1-9]/).first()).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-jobs');

  const projects = (await (await api(page, 'GET', '/projects', 'project')).json()) as {
    id: string;
    name: string;
  }[];
  const project = projects.find((item) => item.name === 'trial-orchestrator') ?? projects[0]!;
  expect(project, 'aucun projet dans le tenant : le seed d’un autre chantier est-il en cours ?').toBeTruthy();
  await page.goto(`${ORIGIN}/${TENANT}/projects/${project.id}/workflows`);
  await expect(
    page.getByTestId('workflows-list').or(page.getByTestId('resource-state-empty')).first(),
  ).toBeVisible({ timeout: LIVE_TIMEOUT });
  await shoot(page, 'live-workflows');
  await page.goto(`${ORIGIN}/${TENANT}/projects/${project.id}/workflows/new`);
  await expect(page.getByTestId('workflow-wizard')).toBeVisible();
  await shoot(page, 'live-workflow-new');

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});

test('editor: real graph, canvas, real EXPORT of the PySpark code through the API and low-code', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  await signInLive(page, `/${TENANT}/editor`);
  await expect(
    page.getByTestId('graphs-list').or(page.getByTestId('resource-state-empty')).first(),
  ).toBeVisible({ timeout: LIVE_TIMEOUT });

  // A graph "80 % pre-built" as in the scenario: S3 read → filter → Parquet write.
  const name = `c13-live-${Date.now().toString(36)}`;
  const created = await api(page, 'POST', '/graphs', 'graph', {
    name,
    type: 'lowcode',
    description: 'created by the live smoke of workstream 13',
    metadata: {
      flow: {
        nodes: [
          {
            id: 'conso',
            type: 'readS3',
            kind: 'source',
            label: 'éCO2mix',
            position: { x: 0, y: 0 },
            params: { path: 's3://energie-demo/raw/eco2mix/', format: 'parquet' },
          },
          {
            id: 'filter',
            type: 'filter',
            kind: 'transform',
            label: 'ND',
            position: { x: 300, y: 0 },
            params: { condition: "eolien != 'ND'" },
          },
          {
            id: 'curated',
            type: 'writeParquet',
            kind: 'sink',
            label: 'curated',
            position: { x: 600, y: 0 },
            params: {
              path: 's3://energie-demo/curated/conso',
              partitionBy: 'code_insee_region',
              mode: 'overwrite',
            },
          },
        ],
        edges: [
          { id: 'e1', source: 'conso', target: 'filter' },
          { id: 'e2', source: 'filter', target: 'curated' },
        ],
      },
    },
  });
  expect([200, 201]).toContain(created.status());
  const graph = (await created.json()) as { id: string };

  await page.goto(`${ORIGIN}/${TENANT}/editor/${graph.id}`);
  await expect(page.getByTestId('editor')).toBeVisible();
  await expect(page.locator('.react-flow__node')).toHaveCount(3);
  await expect(page.getByTestId('editor-valid')).toBeVisible();
  await shoot(page, 'live-editor-canvas');

  const exports: string[] = [];
  page.on('response', (response) => {
    const url = new URL(response.url());
    if (url.pathname === '/api/v1/code')
      exports.push(`${response.status()} ${response.headers()['content-type'] ?? ''}`);
  });
  const download = page.waitForEvent('download');
  await page.getByTestId('editor-export').click();
  await page.getByTestId('editor-export-pyspark').click();
  const file = await download;
  expect(file.suggestedFilename()).toContain('pyspark');
  const path = await file.path();
  expect(path).toBeTruthy();
  const { statSync } = await import('node:fs');
  expect(statSync(path!).size).toBeGreaterThan(500);
  expect(exports[0]).toMatch(/^200 application\/zip/u);
  await expect(page.getByText('Code pyspark exporté.')).toBeVisible();
  await shoot(page, 'live-editor-export');

  const removed = await api(page, 'DELETE', `/graphs/${graph.id}`, 'graph');
  test.info().annotations.push({ type: 'delete-graph', description: String(removed.status()) });

  expect(resources).toEqual([]);
  expect(errors).toEqual([]);
});
