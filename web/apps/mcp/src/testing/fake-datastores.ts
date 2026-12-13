// SPDX-License-Identifier: Apache-2.0
import { error, FAKE_PROJECT, page, type FakeRequest, type FakeResponse } from './fake-api.ts';
import type { ExtraContext } from './fake-extra.ts';

/**
 * Routes du faux `graal-api` pour les outils des magasins gérés (ADR 0120, lot 5) : `/datastores` (liste, détail,
 * création, PATCH de mise à l'échelle, start/stop, contenu) et `GET /datastore-engines`. Formes : les schémas
 * `DataStore`, `DataStoreEngine`, `DataStoreInspection` de `merged.yaml` ; règles : celles de `DataStoreManager`
 * (réplication bornée, 400 `DATASTORE_INVALID` nommant le champ, 501 `datastore.scale-down` pour une descente).
 *
 * Ce contexte ne sert que `application/json` : un `Accept` qui ne l'admet pas rend 406 (le vrai routeur n'a pas de
 * prédicat, le faux est plus strict exprès, comme `fake-orchestration.ts`). Le magasin porte une valeur PLANTÉE
 * (`DATASTORE_PLANTED`, un mot de passe rangé dans `labels`) : aucune ne doit sortir d'un outil.
 *
 * Chargé par `fake-extra.ts` (cycle d'import voulu, comme `fake-devices.ts`).
 */
export const DATASTORE_PLANTED = { password: 'mot-de-passe-magasin-ne-doit-pas-sortir' } as const;
/** L'empreinte (factice) d'une clé cliente d'Ecphoria : `get_datastore` ne rend que le nom et le rôle de la clé. */
export const ECPHORIA_PLANTED_FINGERPRINT = 'ee'.repeat(32);

type Route = {
  method: string;
  pattern: RegExp;
  operationId: string;
  handle: (request: FakeRequest, params: string[], context: ExtraContext) => FakeResponse;
};

const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ok = (body: unknown, status = 200): FakeResponse => ({ status, headers: JSON_HEADERS, body });
const accepted = (): FakeResponse => ({ status: 202, headers: {}, body: undefined });
const invalid = (reason: string) => error(400, 'DATASTORE_INVALID', reason);
const disabled = (feature: string) => error(501, 'feature_disabled', `feature_disabled: ${feature}`);

type Policy = {
  engine: string;
  family: string;
  enabled: boolean;
  available: boolean;
  unavailable_reason?: string;
  min_replicas: number;
  default_replicas: number;
  max_replicas: number;
  max_copies: number;
  editions: string[];
  scope: 'default';
  capability: {
    max_replicas: number;
    forbidden_replicas: number[];
    copies: boolean;
    max_copies: number;
    editions: string[];
    scale_down: boolean;
  };
};

const ENGINES: Policy[] = [
  {
    engine: 'neo4j',
    family: 'graph',
    enabled: true,
    available: true,
    min_replicas: 1,
    default_replicas: 1,
    max_replicas: 1,
    max_copies: 1,
    editions: ['community'],
    scope: 'default',
    capability: {
      max_replicas: 7,
      forbidden_replicas: [2],
      copies: true,
      max_copies: 3,
      editions: ['community', 'enterprise'],
      scale_down: false,
    },
  },
  {
    engine: 'milvus',
    family: 'vector',
    enabled: true,
    available: false,
    unavailable_reason: 'engine not implemented yet',
    min_replicas: 1,
    default_replicas: 1,
    max_replicas: 1,
    max_copies: 1,
    editions: [],
    scope: 'default',
    capability: {
      max_replicas: 1,
      forbidden_replicas: [],
      copies: false,
      max_copies: 1,
      editions: [],
      scale_down: false,
    },
  },
  {
    engine: 'qdrant',
    family: 'vector',
    enabled: true,
    available: true,
    min_replicas: 1,
    default_replicas: 1,
    max_replicas: 5,
    max_copies: 3,
    editions: [],
    scope: 'default',
    capability: {
      max_replicas: 7,
      forbidden_replicas: [],
      copies: true,
      max_copies: 7,
      editions: [],
      scale_down: false,
    },
  },
  {
    engine: 'opensearch',
    family: 'search',
    enabled: true,
    available: true,
    min_replicas: 1,
    default_replicas: 1,
    max_replicas: 5,
    max_copies: 3,
    editions: [],
    scope: 'default',
    capability: {
      max_replicas: 9,
      forbidden_replicas: [2],
      copies: true,
      max_copies: 9,
      editions: [],
      scale_down: false,
    },
  },
  {
    // ADR 0126 : aucune image par défaut (jamais de condensat inventé) — indisponible tant que l'opérateur n'a pas
    // épinglé `graal.datastore.ecphoria.image` ; `pinEcphoriaImage()` la rend servie pour un test.
    engine: 'ecphoria',
    family: 'search',
    enabled: true,
    available: false,
    unavailable_reason: 'graal.datastore.ecphoria.image is empty',
    min_replicas: 1,
    default_replicas: 1,
    max_replicas: 5,
    max_copies: 1,
    editions: [],
    scope: 'default',
    capability: {
      max_replicas: 5,
      forbidden_replicas: [2],
      copies: false,
      max_copies: 1,
      editions: [],
      scale_down: false,
    },
  },
];

const ENGINE_NAMES = '[neo4j, milvus, qdrant, opensearch, ecphoria]';

/** Test : l'opérateur a épinglé l'image d'Ecphoria ; `resetDatastores()` la retire. */
export function pinEcphoriaImage(): void {
  const policy = ENGINES.find((item) => item.engine === 'ecphoria');
  if (policy) {
    policy.available = true;
    delete policy.unavailable_reason;
  }
}

type Store = Record<string, unknown> & {
  id: string;
  name: string;
  engine: string;
  status: string;
  project_id: string;
  replication: { replicas: number; copies: number };
};

function seed(): Store[] {
  return [
    {
      id: 'ds_qdrant_docs',
      name: 'embeddings-docs',
      engine: 'qdrant',
      family: 'vector',
      version: '1.15.5',
      status: 'running',
      project_id: FAKE_PROJECT,
      infrastructure_id: 'inf_entrepots',
      instance_type: 'Standard_General_G4_v1',
      storage_size: '20Gi',
      storage_class: 'csi-rbd-sc',
      replication: { replicas: 3, copies: 2 },
      options: { engine: 'qdrant', replication_factor: 2 },
      owner: 'usr_camille',
      labels: { 'graal.systems/project': FAKE_PROJECT, password: DATASTORE_PLANTED.password },
      endpoints: [
        {
          name: 'rest',
          protocol: 'https',
          host: 'ds-6c1e.graal-entrepots.svc',
          port: 6333,
          url: 'https://ds-6c1e.graal-entrepots.svc:6333',
        },
      ],
      tls_certificate: 'certificat-public-du-magasin',
      connection_id: '0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061',
      created: '2026-11-10T08:00:00Z',
      updated: '2026-11-13T08:00:00Z',
    },
    {
      id: 'ds_ecphoria_corpus',
      name: 'memoire-corpus',
      engine: 'ecphoria',
      family: 'search',
      version: '0.1.0',
      status: 'running',
      project_id: FAKE_PROJECT,
      infrastructure_id: 'inf_entrepots',
      instance_type: 'Standard_General_G4_v1',
      storage_size: '10Gi',
      storage_class: 'csi-rbd-sc',
      replication: { replicas: 3, copies: 1 },
      options: {
        engine: 'ecphoria',
        embedding: { provider: 'none' },
        lexical_profile: 'multilingual',
        // Une empreinte factice : le test vérifie qu'aucun outil ne la rend.
        client_keys: [{ name: 'assistant-docs', role: 'reader', sha256: ECPHORIA_PLANTED_FINGERPRINT }],
        external_clients: [{ namespace: 'assistant', pod_labels: { app: 'assistant-docs' } }],
      },
      owner: 'usr_camille',
      labels: { 'graal.systems/project': FAKE_PROJECT },
      endpoints: [
        {
          name: 'rest',
          protocol: 'http',
          host: 'ds-3d9a.graal-entrepots.svc',
          port: 8432,
          url: 'http://ds-3d9a.graal-entrepots.svc:8432',
        },
      ],
      connection_id: '5b8c1d2e-3f4a-4b6c-9d0e-1f2a3b4c5d6e',
      created: '2026-11-12T08:00:00Z',
      updated: '2026-11-13T08:00:00Z',
    },
  ];
}

// Semé à la PREMIÈRE lecture, pas au chargement : FAKE_PROJECT vient de fake-api.ts, dans un cycle d'import
// (fake-extra.ts) où ce module peut s'évaluer AVANT lui (ReferenceError au `exercise` de la CI, 2026-11-14).
let stores: Store[] | undefined;
const current = (): Store[] => (stores ??= seed());
let sequence = 0;

export function resetDatastores(): void {
  stores = seed();
  sequence = 0;
  const ecphoria = ENGINES.find((item) => item.engine === 'ecphoria');
  if (ecphoria) {
    ecphoria.available = false;
    ecphoria.unavailable_reason = 'graal.datastore.ecphoria.image is empty';
  }
}

const acceptsJson = (request: FakeRequest) => {
  const accept = request.headers['accept'] ?? '*/*';
  return accept
    .split(',')
    .some((part) => ['application/json', '*/*', 'application/*'].includes(part.split(';')[0]!.trim()));
};
const json =
  (handle: Route['handle']): Route['handle'] =>
  (request, params, context) =>
    acceptsJson(request)
      ? handle(request, params, context)
      : error(406, 'NOT_ACCEPTABLE', 'application/json only');

const find = (id: string | undefined) => current().find((store) => store.id === id);
const notFound = (id: string | undefined) =>
  error(404, 'DATASTORE_NOT_FOUND', `Data store ${id ?? ''} not found`);

function replicationRefusal(engine: string, replicas: number, copies: number): string | undefined {
  const policy = ENGINES.find((item) => item.engine === engine);
  if (!policy) return `engine must be one of ${ENGINE_NAMES}`;
  const capMax = engine === 'neo4j' ? 1 : policy.capability.max_replicas;
  const max = Math.min(policy.max_replicas, capMax);
  if (replicas < policy.min_replicas || replicas > max)
    return `replication.replicas must be between ${policy.min_replicas} and ${max} for ${engine}`;
  if (policy.capability.forbidden_replicas.includes(replicas))
    return `replication.replicas can not be ${replicas} for ${engine} (no quorum)`;
  if (copies > replicas) return `replication.copies must be at most replication.replicas (${replicas})`;
  if (copies > policy.max_copies)
    return `replication.copies must be at most ${policy.max_copies} for ${engine}`;
  return undefined;
}

export const DATASTORE_ROUTES: Route[] = [
  {
    method: 'GET',
    pattern: /^\/datastore-engines$/,
    operationId: 'findDataStoreEngines',
    handle: json(() => ok(ENGINES)),
  },
  {
    method: 'GET',
    pattern: /^\/datastores$/,
    operationId: 'findDataStores',
    handle: json((request) =>
      ok(
        page([...current()], Number(request.query.get('page') ?? 0), Number(request.query.get('size') ?? 20)),
      ),
    ),
  },
  {
    method: 'POST',
    pattern: /^\/datastores$/,
    operationId: 'createDataStore',
    handle: json((request) => {
      const body = (request.body ?? {}) as Record<string, unknown>;
      const engine = String(body['engine'] ?? '');
      const policy = ENGINES.find((item) => item.engine === engine);
      if (!policy) return invalid(`engine must be one of ${ENGINE_NAMES}`);
      if (!policy.available) return disabled(`datastore.${engine}`);
      if (!body['owner']) return error(400, 'MISSING_OWNER', 'owner is required for a machine token');
      for (const field of ['name', 'infrastructure_id', 'instance_type', 'storage_class'])
        if (!body[field]) return error(400, 'MISSING_PARAMETER', `Parameter ${field} is mandatory`);
      const replication = (body['replication'] ?? {}) as { replicas?: number; copies?: number };
      const replicas = replication.replicas ?? policy.default_replicas;
      const copies = replication.copies ?? 1;
      const refused = replicationRefusal(engine, replicas, copies);
      if (refused) return invalid(refused);
      sequence += 1;
      const store: Store = {
        ...(body as Record<string, unknown>),
        id: `ds_${engine}_${sequence}`,
        name: String(body['name']),
        engine,
        family: policy.family,
        status: 'starting',
        project_id: String(body['project_id'] ?? FAKE_PROJECT),
        replication: { replicas, copies },
        created: '2026-11-14T08:00:00Z',
        updated: '2026-11-14T08:00:00Z',
      };
      stores = [...current(), store];
      return ok(store, 201);
    }),
  },
  {
    method: 'GET',
    pattern: /^\/datastores\/([^/]+)$/,
    operationId: 'findDataStoreById',
    handle: json((_request, [id]) => {
      const store = find(id);
      return store ? ok(store) : notFound(id);
    }),
  },
  {
    method: 'PATCH',
    pattern: /^\/datastores\/([^/]+)$/,
    operationId: 'updateDataStore',
    handle: json((request, [id]) => {
      const store = find(id);
      if (!store) return notFound(id);
      if (!(request.headers['content-type'] ?? '').startsWith('application/json-patch+json'))
        return error(415, 'UNSUPPORTED_MEDIA_TYPE', 'application/json-patch+json only');
      const operations = (Array.isArray(request.body) ? request.body : []) as {
        op: string;
        path: string;
        value?: unknown;
      }[];
      let { replicas, copies } = store.replication;
      for (const operation of operations) {
        if (operation.path === '/replication/replicas') replicas = Number(operation.value);
        else if (operation.path === '/replication/copies') copies = Number(operation.value);
        else return invalid(`${operation.path.slice(1)} can not be changed here`);
      }
      if (replicas < store.replication.replicas) return disabled('datastore.scale-down');
      const refused = replicationRefusal(store.engine, replicas, copies);
      if (refused) return invalid(refused);
      store.replication = { replicas, copies };
      return ok(store);
    }),
  },
  ...(['start', 'stop'] as const).map((action): Route => ({
    method: 'POST',
    pattern: new RegExp(`^\\/datastores\\/([^/]+)\\/${action}$`),
    operationId: action === 'start' ? 'startDataStore' : 'stopDataStore',
    handle: (_request, [id]) => {
      const store = find(id);
      if (!store) return notFound(id);
      store.status = action === 'start' ? 'starting' : 'stopped';
      return accepted();
    },
  })),
  {
    method: 'GET',
    pattern: /^\/datastores\/([^/]+)\/inspect$/,
    operationId: 'inspectDataStore',
    handle: json((_request, [id]) => {
      const store = find(id);
      if (!store) return notFound(id);
      return ok({
        engine: store.engine,
        objects: [{ name: 'notices', kind: 'collection', properties: { points: 18432, dimension: 384 } }],
        truncated: false,
        elapsed_ms: 12,
      });
    }),
  },
];
