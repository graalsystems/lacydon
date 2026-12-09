// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';
import { LIVE, LIVE_TIMEOUT, signInLive, TENANT, watchConsole } from './live';

/**
 * Console « Stockage » (ADR 0120) contre la VRAIE API — pile tout-en-un `dev/up.sh` (console servie par la passerelle,
 * graal-api compose, sans Kubernetes) :
 *
 *   GRAAL_LIVE_ORIGIN=http://localhost:8090 GRAAL_KC_PASSWORD=… pnpm exec playwright test e2e/live/magasins.spec.ts
 *
 * - liste `/$tenant/datastores` : vide, sans 500 ;
 * - assistant de création jusqu'à l'étape réplication, sans rien créer : il faut au locataire un projet et une
 *   infrastructure privée À NAMESPACE (`GRAAL_LIVE_DS_PROJECT`, `GRAAL_LIVE_DS_INFRA` : leurs noms). Sans cluster,
 *   graal-api refuse une telle infrastructure (KUBECONFIG_UNREACHABLE) : la preuve du 2026-11-14 l'a créée contre un
 *   faux apiserver en lecture seule. Sans ces deux variables, le test se saute ;
 * - politique des moteurs (administrateur de la plateforme) : les quatre moteurs, servis par la vraie API.
 *
 * Captures `deviceScaleFactor: 2` : `docs/design/routes/magasins-*-api-reelle.png`. Erreurs de console relevées ; les
 * « Failed to load resource » (réponses 4xx/5xx) sont comptées à part et doivent être absentes aussi.
 */
test.skip(!LIVE, 'GRAAL_KC_PASSWORD absent : smoke live sauté');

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
  await page.screenshot({ path: `${SHOTS}/magasins-${name}.png`, animations: 'disabled' });
}

/** Les réponses de l'API vues par la page : aucune ne doit être un 5xx. */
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

test('liste des magasins : vide, servie par graal-api, sans erreur', async ({ page }) => {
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
  await shoot(page, 'liste-api-reelle');
  expect(calls.filter((call) => /^5\d\d /u.test(call))).toEqual([]);
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});

test('assistant de création jusqu’à la réplication (rien n’est créé)', async ({ page }) => {
  test.skip(!PROJECT || !INFRA, 'GRAAL_LIVE_DS_PROJECT / GRAAL_LIVE_DS_INFRA absents');
  const { errors, resources } = watchConsole(page);
  const calls = watchApi(page);
  await signInLive(page, `/${TENANT}/datastores`);
  await page.getByTestId('resource-list-primary-action').first().click();
  await page.waitForURL((url) => url.pathname === `/${TENANT}/datastores/new`);
  // Les quatre moteurs sont activés par la politique par défaut et servis par Harbor : aucun n'est grisé.
  for (const engine of ['neo4j', 'milvus', 'qdrant', 'opensearch'])
    await expect(page.getByTestId(`datastore-engine-${engine}`)).toBeEnabled({ timeout: LIVE_TIMEOUT });
  await page.getByTestId('datastore-engine-qdrant').click();
  await page.getByTestId('datastore-wizard-next').click();

  await page.locator('#field-name').fill('vecteurs-preuve');
  await choose(page, 'project', PROJECT!);
  await choose(page, 'infrastructure', new RegExp(INFRA!, 'u'));
  await page.getByTestId('datastore-wizard-next').click();

  // Réplication : bornes de la politique effective de Qdrant (1 à 5 réplicas, 3 copies au plus).
  await page.locator('#field-replicas').click();
  await expect(page.getByRole('option', { name: '5 répliques' })).toBeVisible();
  await expect(page.getByRole('option', { name: '6 répliques' })).toHaveCount(0);
  await page.getByRole('option', { name: '3 répliques' }).click();
  await choose(page, 'copies', '2 copies');
  await expect(page.getByTestId('datastore-cost')).toContainText('3 répliques');
  await shoot(page, 'creation-replication-api-reelle');
  expect(calls.filter((call) => call.startsWith('POST') || / POST /u.test(call))).toEqual([]);
  expect(calls.filter((call) => /^5\d\d /u.test(call))).toEqual([]);
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});

test('politique des moteurs : les quatre moteurs, pour l’administrateur de la plateforme', async ({
  page,
}) => {
  const { errors, resources } = watchConsole(page);
  const calls = watchApi(page);
  await signInLive(page, `/${TENANT}/resources/datastore-engines`);
  const list = page.getByTestId('datastore-engines-list');
  for (const engine of ['Neo4j', 'Milvus', 'Qdrant', 'OpenSearch'])
    await expect(list.getByRole('row', { name: new RegExp(engine, 'u') })).toBeVisible({
      timeout: LIVE_TIMEOUT,
    });
  await expect(list.getByRole('row', { name: /Qdrant/u })).toContainText('Disponible');
  await shoot(page, 'politique-api-reelle');
  expect(calls.filter((call) => /^5\d\d /u.test(call))).toEqual([]);
  expect(errors).toEqual([]);
  expect(resources).toEqual([]);
});
