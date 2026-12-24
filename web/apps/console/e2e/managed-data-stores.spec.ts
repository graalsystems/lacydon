// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smoke tests of the non-SQL MANAGED stores (ADR 0120, lot 5, 2026-11-14) — everything goes through MSW:
 *
 *   - list `/$tenant/datastores` (engine, family, state, replication);
 *   - creation: unavailable engines grayed out with their reason (Milvus), replicas and copies bounded by the
 *     effective policy (OpenSearch: 2 refused), cost (replicas × instance type) BEFORE creation, body
 *     of `POST /datastores` checked;
 *   - detail: linked managed connection, addresses and certificate, scaling (JSON Patch), content;
 *   - Ecphoria (ADR 0126): image not pinned by the operator (default state) → grayed out with its reason,
 *     creation 501; image pinned → "Engine options" step (embeddings provider, keys entered by SHA-256
 *     FINGERPRINT, external clients by namespace and labels), body of `POST /datastores` checked; record:
 *     secrets listed by NAME, never their value, keys and clients modified by JSON Patch (`/options/client_keys`,
 *     `/options/external_clients`);
 *   - engine policy: platform administrator screen (Neo4j Enterprise attestation),
 *     absent from the navigation for another user.
 *
 * Captures with `deviceScaleFactor: 2` in `docs/design/routes/stores-*.png`. No console error.
 */
const SHOTS = resolve(import.meta.dirname, '../../../../docs/design/routes');
const ADMIN = 'graal-admin';
const NAV = 'Navigation principale';

test.use({ deviceScaleFactor: 2 });

function watchConsole(page: Page) {
  const errors: string[] = [];
  page.on('console', (message) => {
    if (message.type() === 'error') errors.push(message.text());
  });
  page.on('pageerror', (error) => errors.push(error.message));
  return errors;
}

async function shoot(page: Page, name: string) {
  await page.mouse.move(1439, 899);
  await page.addStyleTag({
    content: `*, *::before, *::after { animation: none !important; transition: none !important; caret-color: transparent !important; }`,
  });
  await page.evaluate(() => document.fonts.ready);
  await page.waitForTimeout(200);
  await page.screenshot({ path: `${SHOTS}/stores-${name}.png`, animations: 'disabled' });
}

async function signIn(page: Page, tenant: string, target: string) {
  await page.goto(`/login?returnTo=${encodeURIComponent(target)}`);
  await page.getByLabel('Organisation').fill(tenant);
  await page.getByRole('button', { name: 'Continuer' }).click();
  await page.waitForURL((url) => url.pathname === target);
  await expect(page.getByRole('navigation', { name: NAV })).toBeVisible();
}

const atPath = (page: Page, path: string | RegExp) =>
  page.waitForURL((url) => (typeof path === 'string' ? url.pathname === path : path.test(url.pathname)));

async function choose(page: Page, field: string, option: string | RegExp) {
  await page.locator(`#field-${field}`).click();
  await page.getByRole('option', { name: option }).click();
}

test.beforeAll(() => mkdirSync(SHOTS, { recursive: true }));

test.describe('managed stores (ADR 0120)', () => {
  test('list: engine, family, state and replication of each store', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, ADMIN, `/${ADMIN}/datastores`);
    const list = page.getByTestId('datastores-list');
    await expect(list.getByRole('row', { name: /embeddings-docs/u })).toContainText('Qdrant');
    await expect(list.getByRole('row', { name: /embeddings-docs/u })).toContainText('En service');
    await expect(list.getByRole('row', { name: /graph-reseau/u })).toContainText('Arrêté');
    await expect(page.getByRole('navigation', { name: NAV })).toContainText('Stockage');
    await shoot(page, 'list');
    expect(errors).toEqual([]);
  });

  test('create a Qdrant with 3 peers: grayed-out engines, policy bounds, cost before creation', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    const posted: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && new URL(request.url()).pathname.endsWith('/datastores'))
        posted.push(request.postDataJSON());
    });
    await signIn(page, ADMIN, `/${ADMIN}/datastores`);
    await page.getByTestId('resource-list-primary-action').first().click();
    await atPath(page, `/${ADMIN}/datastores/new`);

    // Step 1: Milvus is not served by the installation — visible, grayed out, with its reason.
    await expect(page.getByTestId('datastore-engine-milvus')).toBeDisabled();
    await expect(page.getByTestId('datastore-engine-milvus-reason')).toContainText('Pas encore disponible');
    await page.getByTestId('datastore-engine-opensearch').click();
    await page.getByTestId('datastore-wizard-next').click();

    // Step 2: options are specific to the engine — OpenSearch has none.
    await expect(page.getByTestId('datastore-options-none')).toBeVisible();
    await page.getByTestId('datastore-wizard-next').click();

    // Step 3: placement.
    await page.locator('#field-name').fill('faq-vectors');
    await choose(page, 'project', 'meteo-references');
    await choose(page, 'infrastructure', /private-warehouses/u);
    await shoot(page, 'creation-placement');
    await page.getByTestId('datastore-wizard-next').click();

    // Step 4: OpenSearch refuses 2 nodes (no quorum) — the value is not offered.
    await page.locator('#field-replicas').click();
    await expect(page.getByRole('option', { name: '2 répliques' })).toHaveCount(0);
    await page.keyboard.press('Escape');
    for (let step = 0; step < 3; step += 1) await page.getByTestId('datastore-wizard-previous').click();
    await page.getByTestId('datastore-engine-qdrant').click();
    for (let step = 0; step < 3; step += 1) await page.getByTestId('datastore-wizard-next').click();
    await choose(page, 'replicas', '3 répliques');
    await choose(page, 'copies', '2 copies');
    const cost = page.getByTestId('datastore-cost');
    await expect(cost).toContainText('3 répliques × Standard_Development_D2_v1');
    await shoot(page, 'creation-replication');
    await page.getByTestId('datastore-wizard-next').click();
    await expect(page.getByTestId('datastore-review')).toContainText('faq-vectors');
    await page.getByTestId('datastore-wizard-finish').click();

    await atPath(page, /\/datastores\/ds_qdrant_/u);
    await expect(page.getByTestId('datastore-detail')).toContainText('faq-vectors');
    expect(posted).toEqual([
      {
        name: 'faq-vectors',
        project_id: 'prj_meteo',
        infrastructure_id: 'inf_private_warehouses',
        engine: 'qdrant',
        instance_type: 'Standard_Development_D2_v1',
        storage_size: '10Gi',
        storage_class: 'csi-rbd-sc',
        replication: { replicas: 3, copies: 2 },
        options: { engine: 'qdrant' },
      },
    ]);
    expect(errors).toEqual([]);
  });

  test('detail: linked connection, addresses, certificate, scaling and content', async ({ page }) => {
    const errors = watchConsole(page);
    const patched: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH') patched.push(request.postDataJSON());
    });
    await signIn(page, ADMIN, `/${ADMIN}/datastores`);
    await page.getByRole('link', { name: 'embeddings-docs' }).first().click();
    await atPath(page, `/${ADMIN}/datastores/ds_qdrant_docs`);
    await expect(page.getByTestId('datastore-connection')).toContainText('embeddings-docs');
    await expect(page.getByTestId('datastore-replication')).toContainText('3 réplique(s), 2 copie(s)');
    await shoot(page, 'detail');

    await page.getByTestId('tab-access').click();
    await expect(page.getByTestId('datastore-endpoints')).toContainText(
      'ds-6c1e0b5f7a2d.graal-warehouses.svc:6333',
    );
    await expect(page.getByTestId('datastore-certificate')).toContainText('BEGIN CERTIFICATE');
    await shoot(page, 'detail-access');

    await page.getByTestId('tab-scale').click();
    // Scale-down not proven: only values ≥ 3 are offered.
    await page.locator('#field-replicas').click();
    await expect(page.getByRole('option', { name: '1 réplique' })).toHaveCount(0);
    await page.getByRole('option', { name: '4 répliques' }).click();
    await page.getByTestId('datastore-scale-submit').click();
    await expect(page.getByText('Magasin enregistré.')).toBeVisible();
    expect(patched).toEqual([[{ op: 'replace', path: '/replication/replicas', value: 4 }]]);
    await shoot(page, 'detail-scale');

    await page.getByTestId('tab-inspect').click();
    await expect(page.getByTestId('datastore-inspect')).toContainText('notices');
    expect(errors).toEqual([]);
  });

  test('Ecphoria: image not pinned by the operator — grayed out with its reason, nothing to create', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, ADMIN, `/${ADMIN}/datastores/new`);
    await expect(page.getByTestId('datastore-engine-ecphoria')).toBeDisabled();
    const reason = page.getByTestId('datastore-engine-ecphoria-reason');
    await expect(reason).toContainText('501');
    await expect(reason).toContainText('graal.datastore.<moteur>.image');
    await expect(reason).toContainText('condensat');
    await shoot(page, 'ecphoria-non-pinned');
    expect(errors).toEqual([]);
  });

  test('create an Ecphoria (pinned image): key by fingerprint, external client, body verified', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.datastores', 'ecphoria'));
    const posted: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'POST' && new URL(request.url()).pathname.endsWith('/datastores'))
        posted.push(request.postDataJSON());
    });
    await signIn(page, ADMIN, `/${ADMIN}/datastores/new`);
    await page.getByTestId('datastore-engine-ecphoria').click();
    await page.getByTestId('datastore-wizard-next').click();

    // Step 2: the index is set now; keys are declared by their fingerprint, never by the secret.
    await expect(page.getByTestId('datastore-ecphoria-options')).toContainText('ne se changent plus');
    await expect(page.getByTestId('ecphoria-fingerprint-help')).toContainText('printf %s "$KEY" | sha256sum');
    await expect(page.getByTestId('ecphoria-fingerprint-help')).toContainText(
      'ne détient jamais la clé d’un client externe',
    );
    await choose(page, 'ecLexicalProfile', 'Multilingue');
    await page.getByTestId('rows-ecClientKeys-add').click();
    await page.getByLabel('Nom de la clé, ligne 1').fill('assistant');
    await page.getByLabel('Empreinte SHA-256, ligne 1').fill('the-cleartext-secret');
    await page.getByTestId('datastore-wizard-next').click();
    // A secret pasted instead of the fingerprint is refused before sending.
    await expect(page.getByTestId('datastore-ecphoria-options')).toContainText('SHA-256 du secret');
    await page.getByLabel('Empreinte SHA-256, ligne 1').fill('ab'.repeat(32));
    await page.getByTestId('rows-ecExternalClients-add').click();
    await page.getByLabel('Espace de noms, ligne 1').fill('assistant');
    await page.getByLabel('Étiquettes de pods, ligne 1').fill('app=assistant-docs');
    await shoot(page, 'ecphoria-options');
    await page.getByTestId('datastore-wizard-next').click();

    // Step 3: placement; step 4: Raft, 2 nodes refused, no copies to choose.
    await page.locator('#field-name').fill('faq-memory');
    await choose(page, 'project', 'meteo-references');
    await choose(page, 'infrastructure', /private-warehouses/u);
    await page.getByTestId('datastore-wizard-next').click();
    await page.locator('#field-replicas').click();
    await expect(page.getByRole('option', { name: '2 répliques' })).toHaveCount(0);
    await page.getByRole('option', { name: '3 répliques' }).click();
    await page.getByTestId('datastore-wizard-next').click();
    await expect(page.getByTestId('datastore-review')).toContainText('assistant (Lecture)');
    await page.getByTestId('datastore-wizard-finish').click();

    await atPath(page, /\/datastores\/ds_ecphoria_/u);
    expect(posted).toEqual([
      {
        name: 'faq-memory',
        project_id: 'prj_meteo',
        infrastructure_id: 'inf_private_warehouses',
        engine: 'ecphoria',
        instance_type: 'Standard_Development_D2_v1',
        storage_size: '10Gi',
        storage_class: 'csi-rbd-sc',
        replication: { replicas: 3, copies: 1 },
        options: {
          engine: 'ecphoria',
          embedding: { provider: 'none' },
          lexical_profile: 'multilingual',
          client_keys: [{ name: 'assistant', role: 'reader', sha256: 'ab'.repeat(32) }],
          external_clients: [{ namespace: 'assistant', pod_labels: { app: 'assistant-docs' } }],
        },
      },
    ]);
    expect(errors).toEqual([]);
  });

  test('Ecphoria, detail page: secrets by name, keys and clients modified through JSON Patch', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    const patched: unknown[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PATCH') patched.push(request.postDataJSON());
    });
    await signIn(page, ADMIN, `/${ADMIN}/datastores/ds_ecphoria_corpus`);
    await expect(page.getByTestId('datastore-ecphoria-provider')).toContainText(
      'Ollama · nomic-embed-text · 768',
    );

    await page.getByTestId('tab-access').click();
    await expect(page.getByTestId('datastore-endpoints')).toContainText(
      'ds-3d9a41c7e0b2.graal-warehouses.svc:8432',
    );
    const secrets = page.getByTestId('datastore-secrets');
    await expect(secrets.getByTestId('datastore-secret-read-only-api-key')).toContainText('source');
    await expect(secrets.getByTestId('datastore-secret-write-api-key')).toContainText('destination');
    await expect(secrets.getByTestId('datastore-secret-admin-api-key')).toContainText('jamais liable');
    // Only the (truncated) fingerprint of a client key is displayed; no secret value exists on the console side.
    await expect(page.getByTestId('datastore-declared-keys')).toContainText('assistant-docs');
    await expect(page.getByTestId('datastore-declared-clients')).toContainText('assistant');
    await shoot(page, 'ecphoria-access');

    await page.getByTestId('tab-clients').click();
    await expect(page.getByTestId('datastore-clients-note')).toContainText('redémarre ses pods une fois');
    await page.getByTestId('rows-ecClientKeys-add').click();
    await page.getByLabel('Nom de la clé, ligne 2').fill('ingestion');
    await page.getByLabel('Rôle de la clé, ligne 2').click();
    await page.getByRole('option', { name: 'Écriture' }).click();
    await page.getByLabel('Empreinte SHA-256, ligne 2').fill('cd'.repeat(32));
    await page.getByTestId('rows-ecExternalClients-0-remove').click();
    await shoot(page, 'ecphoria-clients');
    await page.getByTestId('datastore-clients-submit').click();
    await expect(page.getByText('Magasin enregistré.')).toBeVisible();
    expect(patched).toEqual([
      [
        {
          op: 'replace',
          path: '/options/client_keys',
          value: [
            { name: 'assistant-docs', role: 'reader', sha256: 'ab'.repeat(32) },
            { name: 'ingestion', role: 'writer', sha256: 'cd'.repeat(32) },
          ],
        },
        { op: 'remove', path: '/options/external_clients' },
      ],
    ]);
    expect(errors).toEqual([]);
  });

  test('engine policy: the platform administrator attests a Neo4j Enterprise license', async ({ page }) => {
    const errors = watchConsole(page);
    const put: { url: string; body: unknown }[] = [];
    page.on('request', (request) => {
      if (request.method() === 'PUT')
        put.push({ url: new URL(request.url()).pathname, body: request.postDataJSON() });
    });
    await signIn(page, ADMIN, `/${ADMIN}/resources/datastore-engines`);
    const list = page.getByTestId('datastore-engines-list');
    await expect(list.getByRole('row', { name: /Milvus/u })).toContainText('Pas encore servi');
    await expect(list.getByRole('row', { name: /Qdrant/u })).toContainText('Disponible');
    await shoot(page, 'policy');

    await list.getByRole('row', { name: /Neo4j/u }).getByRole('link').first().click();
    await atPath(page, `/${ADMIN}/resources/datastore-engines/neo4j`);
    await page.getByTestId('tab-tenant').click();
    await page.locator('#field-maxReplicas').fill('5');
    await page.locator('#field-defaultReplicas').fill('3');
    await page.locator('#field-enterprise').click();
    await page.locator('#field-licenceReference').fill('NEO4J-ENT-2026-0042');
    await page.getByTestId('policy-tenant-submit').click();
    await expect(page.getByTestId('policy-tenant-reset')).toBeVisible();
    expect(put).toEqual([
      {
        url: `/api/v1/tenants/${ADMIN}/datastore-engines/neo4j`,
        body: {
          enabled: true,
          min_replicas: 1,
          default_replicas: 3,
          max_replicas: 5,
          max_copies: 1,
          editions: ['community', 'enterprise'],
          licence_reference: 'NEO4J-ENT-2026-0042',
        },
      },
    ]);
    await shoot(page, 'policy-neo4j');
    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('datastore-engine-licence')).toContainText('NEO4J-ENT-2026-0042');
    expect(errors).toEqual([]);
  });

  test('engine policy: absent for anyone who does not administer the platform', async ({ page }) => {
    const errors = watchConsole(page);
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    await signIn(page, ADMIN, `/${ADMIN}/datastores`);
    await expect(page.getByRole('navigation', { name: NAV })).not.toContainText('Moteurs de stockage');
    await page.goto(`/${ADMIN}/resources/datastore-engines`);
    await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
    expect(errors).toEqual([]);
  });
});
