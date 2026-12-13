// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { fake } from '../src/testing/fake-api.ts';
import {
  DATASTORE_PLANTED,
  ECPHORIA_PLANTED_FINGERPRINT,
  pinEcphoriaImage,
} from '../src/testing/fake-datastores.ts';
import { DATASTORE_TOOL_NAMES } from '../src/tools/datastores.ts';
import {
  connect,
  FAKE_API_URL,
  FAKE_CLIENT_ID,
  FAKE_CLIENT_SECRET,
  FAKE_PROJECT,
  FAKE_REALM,
  FAKE_TENANT,
  msw,
  testConfig,
  type Harness,
} from './harness.ts';

/**
 * Les sept outils des magasins gérés (ADR 0120, lot 5), par un vrai client MCP contre le faux `graal-api`
 * (`fake-datastores.ts`). ⚠️ Non éprouvés contre le vrai backend (aucune pile live dans ce chantier).
 */
let harness: Harness;
const exercised = new Set<string>();
type Seen = {
  method: string;
  path: string;
  accept: string | null;
  contentType: string | null;
  body: unknown;
};
const seen: Seen[] = [];

async function call(session: Harness, name: string, args: Record<string, unknown> = {}) {
  exercised.add(name);
  return session.call(name, args);
}

beforeAll(() => {
  msw.listen({ onUnhandledRequest: 'error' });
  msw.events.on('request:start', ({ request }) => {
    const url = new URL(request.url);
    if (url.origin !== new URL(FAKE_API_URL).origin || !url.pathname.includes('datastore')) return;
    const clone = request.clone();
    void clone.text().then((text) =>
      seen.push({
        method: request.method,
        path: url.pathname.replace(new URL(FAKE_API_URL).pathname.replace(/\/$/u, ''), ''),
        accept: request.headers.get('accept'),
        contentType: request.headers.get('content-type'),
        body: text ? (JSON.parse(text) as unknown) : undefined,
      }),
    );
  });
});
afterEach(() => msw.resetHandlers());
afterAll(() => {
  msw.events.removeAllListeners();
  msw.close();
});
beforeEach(async () => {
  fake.reset();
  seen.length = 0;
  harness = await connect();
});
afterEach(async () => {
  await harness.close();
});

describe('magasins gérés : lectures', () => {
  it('list_datastores et get_datastore : projection stricte, jamais un secret, en application/json', async () => {
    const list = await call(harness, 'list_datastores');
    expect(list.isError, JSON.stringify(list.payload)).toBe(false);
    expect(list.payload.datastores[0]).toMatchObject({
      id: 'ds_qdrant_docs',
      engine: 'qdrant',
      status: 'running',
      replication: { replicas: 3, copies: 2 },
      connection_id: '0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061',
    });
    // Le certificat (public) n'est rendu que par le détail ; aucun mot de passe ne sort.
    expect(list.payload.datastores[0].tls_certificate).toBeUndefined();
    const detail = await call(harness, 'get_datastore', {
      datastore_id: 'ds_qdrant_docs',
      include_contents: true,
    });
    expect(detail.payload.datastore).toMatchObject({
      tls_certificate: 'certificat-public-du-magasin',
      options: { engine: 'qdrant', replication_factor: 2 },
    });
    expect(detail.payload.datastore.endpoints[0]).toMatchObject({ name: 'rest', port: 6333 });
    expect(detail.payload.contents.objects[0]).toMatchObject({ name: 'notices', kind: 'collection' });
    expect(JSON.stringify([list.payload, detail.payload])).not.toContain(DATASTORE_PLANTED.password);
    expect(seen.every((request) => request.accept === 'application/json')).toBe(true);
  });

  it('list_datastore_engines rend la politique effective et la capacité, avec le motif d’un moteur indisponible', async () => {
    const { payload } = await call(harness, 'list_datastore_engines');
    const milvus = payload.engines.find((engine: { engine: string }) => engine.engine === 'milvus');
    expect(milvus).toMatchObject({ available: false, unavailable_reason: 'engine not implemented yet' });
    const opensearch = payload.engines.find((engine: { engine: string }) => engine.engine === 'opensearch');
    expect(opensearch.capability.forbidden_replicas).toEqual([2]);
  });

  it('un magasin inconnu rend le 404 du contrat, avec une indication', async () => {
    const { payload } = await call(harness, 'get_datastore', { datastore_id: 'ds_absent' });
    expect(payload).toMatchObject({ kind: 'not_found', code: 'DATASTORE_NOT_FOUND' });
  });
});

describe('magasins gérés : écritures', () => {
  it('create_datastore : bornes vérifiées AVANT le réseau, corps du contrat, owner du jeton machine', async () => {
    const tooMany = await call(harness, 'create_datastore', {
      project_id: FAKE_PROJECT,
      name: 'vecteurs',
      engine: 'qdrant',
      infrastructure_id: 'inf_entrepots',
      instance_type: 'Standard_General_G4_v1',
      storage_class: 'csi-rbd-sc',
      replicas: 9,
    });
    expect(tooMany.isError).toBe(true);
    expect(JSON.stringify(tooMany.payload)).toMatch(/between 1 and 5/u);
    const quorum = await call(harness, 'create_datastore', {
      project_id: FAKE_PROJECT,
      name: 'recherche',
      engine: 'opensearch',
      infrastructure_id: 'inf_entrepots',
      instance_type: 'Standard_General_G4_v1',
      storage_class: 'csi-rbd-sc',
      replicas: 2,
    });
    expect(JSON.stringify(quorum.payload)).toMatch(/quorum/u);
    const milvus = await call(harness, 'create_datastore', {
      project_id: FAKE_PROJECT,
      name: 'm',
      engine: 'milvus',
      infrastructure_id: 'inf_entrepots',
      instance_type: 'Standard_General_G4_v1',
      storage_class: 'csi-rbd-sc',
    });
    expect(JSON.stringify(milvus.payload)).toMatch(/not implemented/u);
    expect(seen.filter((request) => request.method === 'POST')).toEqual([]);

    const created = await call(harness, 'create_datastore', {
      project_id: FAKE_PROJECT,
      name: 'vecteurs-faq',
      engine: 'qdrant',
      infrastructure_id: 'inf_entrepots',
      instance_type: 'Standard_General_G4_v1',
      storage_class: 'csi-rbd-sc',
      replicas: 3,
      copies: 2,
    });
    expect(created.isError, JSON.stringify(created.payload)).toBe(false);
    expect(created.payload).toMatchObject({
      datastore: { engine: 'qdrant', status: 'starting' },
      notified: true,
    });
    const post = seen.find((request) => request.method === 'POST' && request.path === '/datastores');
    expect(post?.contentType).toMatch(/^application\/json/u);
    expect(post?.body).toMatchObject({
      name: 'vecteurs-faq',
      project_id: FAKE_PROJECT,
      engine: 'qdrant',
      storage_size: '10Gi',
      replication: { replicas: 3, copies: 2 },
      options: { engine: 'qdrant' },
    });
    expect((post?.body as { owner?: string }).owner).toBeTruthy();
  });

  it('Ecphoria (ADR 0126) : indisponible tant que l’image n’est pas épinglée ; refus avant le réseau', async () => {
    const { payload } = await call(harness, 'list_datastore_engines');
    const ecphoria = payload.engines.find((engine: { engine: string }) => engine.engine === 'ecphoria');
    expect(ecphoria).toMatchObject({
      available: false,
      unavailable_reason: 'graal.datastore.ecphoria.image is empty',
    });
    expect(ecphoria.capability.forbidden_replicas).toEqual([2]);
    const refused = await call(harness, 'create_datastore', {
      project_id: FAKE_PROJECT,
      name: 'memoire',
      engine: 'ecphoria',
      infrastructure_id: 'inf_entrepots',
      instance_type: 'Standard_General_G4_v1',
      storage_class: 'csi-rbd-sc',
    });
    expect(refused.isError).toBe(true);
    expect(JSON.stringify(refused.payload)).toMatch(/ecphoria can not be created on this installation/u);
    expect(seen.filter((request) => request.method === 'POST')).toEqual([]);
  });

  it('create_datastore Ecphoria (image épinglée) : options du contrat, clés par empreinte seulement', async () => {
    pinEcphoriaImage();
    const base = {
      project_id: FAKE_PROJECT,
      name: 'memoire-faq',
      engine: 'ecphoria',
      infrastructure_id: 'inf_entrepots',
      instance_type: 'Standard_General_G4_v1',
      storage_class: 'csi-rbd-sc',
    };
    // Un secret collé à la place de l'empreinte : refusé par le schéma, rien n'est envoyé.
    // (la validation du schéma répond en texte brut « MCP error … », que le harnais ne sait pas lire en JSON)
    await expect(
      call(harness, 'create_datastore', {
        ...base,
        client_keys: [{ name: 'assistant', role: 'reader', sha256: 'le-secret-en-clair' }],
      }),
    ).rejects.toThrow();
    // Les options d'Ecphoria ne vont pas à un autre moteur.
    const wrongEngine = await call(harness, 'create_datastore', {
      ...base,
      engine: 'qdrant',
      lexical_profile: 'multilingual',
    });
    expect(JSON.stringify(wrongEngine.payload)).toMatch(/for ecphoria only/u);
    expect(seen.filter((request) => request.method === 'POST')).toEqual([]);

    const created = await call(harness, 'create_datastore', {
      ...base,
      replicas: 3,
      lexical_profile: 'multilingual',
      embedding_provider: 'ollama',
      embedding_model: 'nomic-embed-text',
      embedding_url: 'http://ollama.ia.svc:11434',
      client_keys: [{ name: 'assistant', role: 'reader', sha256: 'ab'.repeat(32) }],
      external_clients: [{ namespace: 'assistant', pod_labels: { app: 'assistant-docs' } }],
    });
    expect(created.isError, JSON.stringify(created.payload)).toBe(false);
    const post = seen.find((request) => request.method === 'POST' && request.path === '/datastores');
    expect(post?.body).toMatchObject({
      engine: 'ecphoria',
      replication: { replicas: 3, copies: 1 },
      options: {
        engine: 'ecphoria',
        embedding: { provider: 'ollama', model: 'nomic-embed-text', url: 'http://ollama.ia.svc:11434' },
        lexical_profile: 'multilingual',
        client_keys: [{ name: 'assistant', role: 'reader', sha256: 'ab'.repeat(32) }],
        external_clients: [{ namespace: 'assistant', pod_labels: { app: 'assistant-docs' } }],
      },
    });
  });

  it('get_datastore Ecphoria : fournisseur, profil, clients ; les clés par nom et rôle, jamais l’empreinte', async () => {
    const { payload, isError } = await call(harness, 'get_datastore', { datastore_id: 'ds_ecphoria_corpus' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datastore.options).toEqual({
      engine: 'ecphoria',
      embedding: { provider: 'none' },
      lexical_profile: 'multilingual',
      external_clients: [{ namespace: 'assistant', pod_labels: { app: 'assistant-docs' } }],
      client_keys: [{ name: 'assistant-docs', role: 'reader' }],
    });
    expect(payload.datastore.endpoints[0]).toMatchObject({ protocol: 'http', port: 8432 });
    expect(JSON.stringify(payload)).not.toContain(ECPHORIA_PLANTED_FINGERPRINT);
  });

  it('scale_datastore : un JSON Patch de la réplication pour MONTER', async () => {
    const up = await call(harness, 'scale_datastore', { datastore_id: 'ds_qdrant_docs', replicas: 4 });
    expect(up.isError, JSON.stringify(up.payload)).toBe(false);
    expect(up.payload).toMatchObject({ previous_replicas: 3, datastore: { replication: { replicas: 4 } } });
    const patch = seen.find((request) => request.method === 'PATCH');
    expect(patch?.contentType).toMatch(/^application\/json-patch\+json/u);
    expect(patch?.body).toEqual([{ op: 'replace', path: '/replication/replicas', value: 4 }]);
  });

  it('scale_datastore refuse une DESCENTE avant tout appel d’écriture (elle supprime des PVC : console et API seulement)', async () => {
    const down = await call(harness, 'scale_datastore', { datastore_id: 'ds_qdrant_docs', replicas: 2 });
    expect(down.isError).toBe(true);
    expect(JSON.stringify(down.payload)).toMatch(/does not scale down \(3 → 2 replicas\)/u);
    expect(JSON.stringify(down.payload)).toMatch(/reserved to the console and the API/u);
    // Ni PATCH, ni lecture de la politique : seule la lecture du magasin (garde de projet, réplicas courantes) a eu lieu.
    expect(seen.filter((request) => request.method !== 'GET')).toEqual([]);
    expect(seen.some((request) => request.path.includes('/datastore-engines'))).toBe(false);
    // Les mêmes réplicas : pas une descente (le serveur juge le reste).
    const same = await call(harness, 'scale_datastore', { datastore_id: 'ds_qdrant_docs', replicas: 3 });
    expect(JSON.stringify(same.payload)).not.toMatch(/does not scale down/u);
  });

  it('stop_datastore puis start_datastore : 202, notification de l’agent, magasin gardé', async () => {
    const stop = await call(harness, 'stop_datastore', { datastore_id: 'ds_qdrant_docs' });
    expect(stop.payload).toMatchObject({ accepted: true, previous_status: 'running', notified: true });
    const start = await call(harness, 'start_datastore', { datastore_id: 'ds_qdrant_docs' });
    expect(start.payload.previous_status).toBe('stopped');
    const last = fake.notifications().at(-1) as { vars?: Record<string, string> };
    expect(last.vars).toMatchObject({ action: 'start_datastore', actor_kind: 'agent' });
  });

  it('un magasin d’un autre projet est refusé avant la bascule', async () => {
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: 'prj_meteo',
          },
        ]),
      }),
    );
    const { payload } = await restricted.call('stop_datastore', { datastore_id: 'ds_qdrant_docs' });
    expect(payload.kind).toBe('out_of_scope');
    expect(seen.some((request) => request.path.endsWith('/stop'))).toBe(false);
    await restricted.close();
  });
});

describe('couverture', () => {
  it('chaque outil des magasins gérés est appelé par ce fichier', () => {
    expect(DATASTORE_TOOL_NAMES.filter((name) => !exercised.has(name))).toEqual([]);
  });
});
