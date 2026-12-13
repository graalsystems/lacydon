// SPDX-License-Identifier: Apache-2.0
import { mkdirSync } from 'node:fs';
import { resolve } from 'node:path';
import { expect, test, type Page } from '@playwright/test';

/**
 * Smokes des magasins GÉRÉS non SQL (ADR 0120, lot 5, 2026-11-14) — tout passe par MSW :
 *
 *   - liste `/$tenant/datastores` (moteur, famille, état, réplication) ;
 *   - création : moteurs indisponibles grisés avec leur motif (Milvus), réplicas et copies bornés par la
 *     politique effective (OpenSearch : 2 refusé), coût (réplicas × type d'instance) AVANT la création, corps
 *     de `POST /datastores` vérifié ;
 *   - détail : connexion gérée liée, adresses et certificat, mise à l'échelle (JSON Patch), contenu ;
 *   - Ecphoria (ADR 0126) : image non épinglée par l'opérateur (état par défaut) → grisé avec son motif, création 501 ;
 *     image épinglée → étape « Options du moteur » (fournisseur de vecteurs, clés saisies par EMPREINTE SHA-256,
 *     clients externes par espace de noms et étiquettes), corps de `POST /datastores` vérifié ; fiche : secrets
 *     listés par leur NOM, jamais leur valeur, clés et clients modifiés par JSON Patch (`/options/client_keys`,
 *     `/options/external_clients`) ;
 *   - politique des moteurs : écran de l'administrateur de la plateforme (attestation Neo4j Enterprise),
 *     absent de la navigation pour un autre utilisateur.
 *
 * Captures en `deviceScaleFactor: 2` dans `docs/design/routes/magasins-*.png`. Aucune erreur de console.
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
  await page.screenshot({ path: `${SHOTS}/magasins-${name}.png`, animations: 'disabled' });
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

test.describe('magasins gérés (ADR 0120)', () => {
  test('liste : moteur, famille, état et réplication de chaque magasin', async ({ page }) => {
    const errors = watchConsole(page);
    await signIn(page, ADMIN, `/${ADMIN}/datastores`);
    const list = page.getByTestId('datastores-list');
    await expect(list.getByRole('row', { name: /embeddings-docs/u })).toContainText('Qdrant');
    await expect(list.getByRole('row', { name: /embeddings-docs/u })).toContainText('En service');
    await expect(list.getByRole('row', { name: /graphe-reseau/u })).toContainText('Arrêté');
    await expect(page.getByRole('navigation', { name: NAV })).toContainText('Stockage');
    await shoot(page, 'liste');
    expect(errors).toEqual([]);
  });

  test('créer un Qdrant à 3 pairs : moteurs grisés, bornes de la politique, coût avant création', async ({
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

    // Étape 1 : Milvus n'est pas servi par l'installation — visible, grisé, avec son motif.
    await expect(page.getByTestId('datastore-engine-milvus')).toBeDisabled();
    await expect(page.getByTestId('datastore-engine-milvus-reason')).toContainText('Pas encore disponible');
    await page.getByTestId('datastore-engine-opensearch').click();
    await page.getByTestId('datastore-wizard-next').click();

    // Étape 2 : les options sont propres au moteur — OpenSearch n'en a pas.
    await expect(page.getByTestId('datastore-options-none')).toBeVisible();
    await page.getByTestId('datastore-wizard-next').click();

    // Étape 3 : placement.
    await page.locator('#field-name').fill('vecteurs-faq');
    await choose(page, 'project', 'meteo-references');
    await choose(page, 'infrastructure', /entrepots-prives/u);
    await shoot(page, 'creation-placement');
    await page.getByTestId('datastore-wizard-next').click();

    // Étape 4 : OpenSearch refuse 2 nœuds (pas de quorum) — la valeur n'est pas proposée.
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
    await expect(page.getByTestId('datastore-review')).toContainText('vecteurs-faq');
    await page.getByTestId('datastore-wizard-finish').click();

    await atPath(page, /\/datastores\/ds_qdrant_/u);
    await expect(page.getByTestId('datastore-detail')).toContainText('vecteurs-faq');
    expect(posted).toEqual([
      {
        name: 'vecteurs-faq',
        project_id: 'prj_meteo',
        infrastructure_id: 'inf_entrepots_prives',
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

  test('détail : connexion liée, adresses, certificat, mise à l’échelle et contenu', async ({ page }) => {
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
      'ds-6c1e0b5f7a2d.graal-entrepots.svc:6333',
    );
    await expect(page.getByTestId('datastore-certificate')).toContainText('BEGIN CERTIFICATE');
    await shoot(page, 'detail-acces');

    await page.getByTestId('tab-scale').click();
    // Descente non prouvée : seules les valeurs ≥ 3 sont proposées.
    await page.locator('#field-replicas').click();
    await expect(page.getByRole('option', { name: '1 réplique' })).toHaveCount(0);
    await page.getByRole('option', { name: '4 répliques' }).click();
    await page.getByTestId('datastore-scale-submit').click();
    await expect(page.getByText('Magasin enregistré.')).toBeVisible();
    expect(patched).toEqual([[{ op: 'replace', path: '/replication/replicas', value: 4 }]]);
    await shoot(page, 'detail-echelle');

    await page.getByTestId('tab-inspect').click();
    await expect(page.getByTestId('datastore-inspect')).toContainText('notices');
    expect(errors).toEqual([]);
  });

  test('Ecphoria : image non épinglée par l’opérateur — grisé avec son motif, rien à créer', async ({
    page,
  }) => {
    const errors = watchConsole(page);
    await signIn(page, ADMIN, `/${ADMIN}/datastores/new`);
    await expect(page.getByTestId('datastore-engine-ecphoria')).toBeDisabled();
    const reason = page.getByTestId('datastore-engine-ecphoria-reason');
    await expect(reason).toContainText('501');
    await expect(reason).toContainText('graal.datastore.<moteur>.image');
    await expect(reason).toContainText('condensat');
    await shoot(page, 'ecphoria-non-epingle');
    expect(errors).toEqual([]);
  });

  test('créer un Ecphoria (image épinglée) : clé par empreinte, client externe, corps vérifié', async ({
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

    // Étape 2 : l'index se fixe maintenant ; les clés se déclarent par leur empreinte, jamais par le secret.
    await expect(page.getByTestId('datastore-ecphoria-options')).toContainText('ne se changent plus');
    await expect(page.getByTestId('ecphoria-fingerprint-help')).toContainText('printf %s "$CLE" | sha256sum');
    await expect(page.getByTestId('ecphoria-fingerprint-help')).toContainText(
      'ne détient jamais la clé d’un client externe',
    );
    await choose(page, 'ecLexicalProfile', 'Multilingue');
    await page.getByTestId('rows-ecClientKeys-add').click();
    await page.getByLabel('Nom de la clé, ligne 1').fill('assistant');
    await page.getByLabel('Empreinte SHA-256, ligne 1').fill('le-secret-en-clair');
    await page.getByTestId('datastore-wizard-next').click();
    // Un secret collé à la place de l'empreinte est refusé avant l'envoi.
    await expect(page.getByTestId('datastore-ecphoria-options')).toContainText('SHA-256 du secret');
    await page.getByLabel('Empreinte SHA-256, ligne 1').fill('ab'.repeat(32));
    await page.getByTestId('rows-ecExternalClients-add').click();
    await page.getByLabel('Espace de noms, ligne 1').fill('assistant');
    await page.getByLabel('Étiquettes de pods, ligne 1').fill('app=assistant-docs');
    await shoot(page, 'ecphoria-options');
    await page.getByTestId('datastore-wizard-next').click();

    // Étape 3 : placement ; étape 4 : Raft, 2 nœuds refusés, pas de copies à choisir.
    await page.locator('#field-name').fill('memoire-faq');
    await choose(page, 'project', 'meteo-references');
    await choose(page, 'infrastructure', /entrepots-prives/u);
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
        name: 'memoire-faq',
        project_id: 'prj_meteo',
        infrastructure_id: 'inf_entrepots_prives',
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

  test('Ecphoria, fiche : secrets par leur nom, clés et clients modifiés par JSON Patch', async ({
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
      'ds-3d9a41c7e0b2.graal-entrepots.svc:8432',
    );
    const secrets = page.getByTestId('datastore-secrets');
    await expect(secrets.getByTestId('datastore-secret-read-only-api-key')).toContainText('source');
    await expect(secrets.getByTestId('datastore-secret-write-api-key')).toContainText('destination');
    await expect(secrets.getByTestId('datastore-secret-admin-api-key')).toContainText('jamais liable');
    // Seule l'empreinte (tronquée) d'une clé cliente s'affiche ; aucune valeur de secret n'existe côté console.
    await expect(page.getByTestId('datastore-declared-keys')).toContainText('assistant-docs');
    await expect(page.getByTestId('datastore-declared-clients')).toContainText('assistant');
    await shoot(page, 'ecphoria-acces');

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

  test('politique des moteurs : l’administrateur de la plateforme atteste une licence Neo4j Enterprise', async ({
    page,
  }) => {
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
    await shoot(page, 'politique');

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
    await shoot(page, 'politique-neo4j');
    await page.getByTestId('tab-summary').click();
    await expect(page.getByTestId('datastore-engine-licence')).toContainText('NEO4J-ENT-2026-0042');
    expect(errors).toEqual([]);
  });

  test('politique des moteurs : absente pour qui n’administre pas la plateforme', async ({ page }) => {
    const errors = watchConsole(page);
    await page.addInitScript(() => sessionStorage.setItem('graal.mock.tenants', 'forbidden'));
    await signIn(page, ADMIN, `/${ADMIN}/datastores`);
    await expect(page.getByRole('navigation', { name: NAV })).not.toContainText('Moteurs de stockage');
    await page.goto(`/${ADMIN}/resources/datastore-engines`);
    await expect(page.getByTestId('resource-state-forbidden')).toBeVisible();
    expect(errors).toEqual([]);
  });
});
