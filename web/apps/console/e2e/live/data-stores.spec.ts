// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';
import { LIVE, LIVE_TIMEOUT, signInLive, TENANT, watchConsole } from './live';

/**
 * "Storage" console (ADR 0120) against the REAL API — all-in-one stack `dev/up.sh` (console served by the gateway,
 * graal-api compose, without Kubernetes):
 *
 *   GRAAL_LIVE_ORIGIN=http://localhost:8090 GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/data-stores.spec.ts
 *
 * - list `/$tenant/datastores`: empty, no 500;
 * - creation wizard up to the replication step, without creating anything: the tenant needs a project and a
 *   private infrastructure WITH A NAMESPACE (`GRAAL_LIVE_DS_PROJECT`, `GRAAL_LIVE_DS_INFRA`: their names). Without
 *   a cluster, graal-api refuses such an infrastructure (KUBECONFIG_UNREACHABLE): the 2026-11-14 proof created it
 *   against a fake read-only apiserver. Without these two variables, the test skips itself;
 * - engine policy (platform administrator): the four engines, served by the real API.
 *
 * `deviceScaleFactor: 2` captures: `docs/design/routes/stores-*-api-reelle.png`. Console errors are collected; the
 * "Failed to load resource" ones (4xx/5xx responses) are counted separately and must be absent too.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD not set: live smoke test skipped');

const SHOTS = resolve(import.meta.dirname, '../../../../../docs/design/routes');
const PROJECT = process.env['GRAAL_LIVE_DS_PROJECT'];
const INFRA = process.env['GRAAL_LIVE_DS_INFRA'];

test.use({ deviceScaleFactor: 2 });
test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/stores-${name}.png`, animations: 'disabled' });
}

/** The API responses seen by the page: none must be a 5xx. */
function watchApi(page: Page): string[] {
  const calls: string[] = [];
  page.on('response', (response) => {
    const url = new URL(response.url());
    if (url.pathname.startsWith('/api/'))
      calls.push(`${response.status()} ${response.request().method()} ${url.pathname}`);
  });
  return calls;
}

async function choose(page: Page, field: string, option: string | RegExp) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option }).click();
}

test('list of stores: empty, served by graal-api, without errors', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  const calls = watchApi(page);
  const listed = page.waitForResponse(
    (response) => new URL(response.url()).pathname === '/api/v1/datastores',
    {
      timeout: 30_000,
    },
  );
  await signInLive(page, `/${TENANT}/datastores`);
  expect((await listed).status()).toBe(200);
  await expect(page.getByRole('navigation', { name: 'Navigation principale' })).toContainText('Stockage');
  await expect(page.getByTestId('resource-list-primary-action').first()).toBeEnabled({
    timeout: LIVE_TIMEOUT,
  });
  await expect(page.getByTestId('resource-state-error')).toHaveCount(0);
  await shoot(page, 'list-api-real');
  expect(calls.filter((call) => /^5\d\d /u.test(call))).toEqual([]);
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});

test('creation wizard up to replication (nothing is created)', async ({ page }) => {
  test.skip(!PROJECT || !INFRA, 'GRAAL_LIVE_DS_PROJECT / GRAAL_LIVE_DS_INFRA absent');
  const { errors, resources } = watchConsole(page);
  const calls = watchApi(page);
  await signInLive(page, `/${TENANT}/datastores`);
  await page.getByTestId('resource-list-primary-action').first().click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/datastores/new`);
  // The four engines are enabled by the default policy and served by Harbor: none is grayed out.
  for (const engine of ['neo4j', 'milvus', 'qdrant', 'opensearch'])
    await expect(page.getByTestId(`datastore-engine-${engine}`)).toBeEnabled({ timeout: LIVE_TIMEOUT });
  await page.getByTestId('datastore-engine-qdrant').click();
  await page.getByTestId('datastore-wizard-next').click();

  await page.locator('#field-name').fill('vectors-proof');
  await choose(page, 'project', PROJECT!);
  await choose(page, 'infrastructure', new RegExp(INFRA!, 'u'));
  await page.getByTestId('datastore-wizard-next').click();

  // Replication: bounds of Qdrant's effective policy (1 to 5 replicas, 3 copies at most).
  await page.locator('#field-replicas').click();
  await expect(page.getByRole('option', { name: '5 répliques' })).toBeVisible();
  await expect(page.getByRole('option', { name: '6 répliques' })).toHaveCount(0);
  await page.getByRole('option', { name: '3 répliques' }).click();
  await choose(page, 'copies', '2 copies');
  await expect(page.getByTestId('datastore-cost')).toContainText('3 répliques');
  await shoot(page, 'creation-replication-api-real');
  expect(calls.filter((call) => call.startsWith('POST') || / POST /u.test(call))).toEqual([]);
  expect(calls.filter((call) => /^5\d\d /u.test(call))).toEqual([]);
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});

test('engine policy: the four engines, for the platform administrator', async ({ page }) => {
  const { errors, resources } = watchConsole(page);
  const calls = watchApi(page);
  await signInLive(page, `/${TENANT}/resources/datastore-engines`);
  const list = page.getByTestId('datastore-engines-list');
  for (const engine of ['Neo4j', 'Milvus', 'Qdrant', 'OpenSearch'])
    await expect(list.getByRole('row', { name: new RegExp(engine, 'u') })).toBeVisible({
      timeout: LIVE_TIMEOUT,
    });
  await expect(list.getByRole('row', { name: /Qdrant/u })).toContainText('Disponible');
  await shoot(page, 'policy-api-real');
  expect(calls.filter((call) => /^5\d\d /u.test(call))).toEqual([]);
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});
