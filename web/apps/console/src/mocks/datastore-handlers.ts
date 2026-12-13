// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { adminDb } from './admin-db';
import { managedRefusal } from './data-handlers';
import { applyPatch, page } from './db';
import { NOW } from '@/features/design-lab/fixtures';

/**
 * Magasins GÉRÉS non SQL (ADR 0120) : `/datastores` (liste, création, détail, PATCH = mise à l'échelle,
 * suppression avec ou sans volumes, start/stop, journal, contenu) et la politique des moteurs
 * (`/datastore-engines`, défaut et surcharge par locataire), avec les règles du backend
 * (`DataStoreManager`, `DataStorePolicies`, `DataStoreEngines`, `DataStorePolicyManager`) :
 *
 *   - Qdrant, OpenSearch et Neo4j sont servis par l'installation simulée ; Milvus répond « engine not implemented
 *     yet » (comme un moteur sans bean) : création 501 `datastore.milvus`. `sessionStorage['graal.mock.datastores']
 *     = 'off'` coupe tous les moteurs (501) ; `= 'neo4j-enterprise'` pose pour `graal-admin` une licence Enterprise
 *     attestée.
 *   - Réplication bornée par la politique effective ET la capacité du moteur (400 `DATASTORE_INVALID` nommant le
 *     champ) ; une descente d'échelle répond 501 `datastore.scale-down` (le drapeau du backend est éteint).
 *   - Placement : infrastructure Kubernetes fiable, privée, à namespace propre (400
 *     `INFRASTRUCTURE_WORKLOAD_UNSUPPORTED`, même règle que les entrepôts gérés).
 *   - Politique : administrateur de la plateforme seul (`graal.mock.tenants = 'forbidden'` → 403).
 *
 * Toutes ces opérations déclarent `application/json` (pas de média `vnd`). Validé contre le contrat par
 * `handlers.contract.magasins.ts`.
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const problem = (status: number, code: string, reason: string) =>
  HttpResponse.json({ code, message: reason, reason }, { status, headers: ERROR_HEADERS });
const invalid = (reason: string) => problem(400, 'DATASTORE_INVALID', reason);
const disabled = (feature: string) =>
  HttpResponse.json(
    {
      code: 'feature_disabled',
      message: `feature_disabled: ${feature}`,
      reason: 'Fonction désactivée sur cette installation.',
    },
    { status: 501, headers: ERROR_HEADERS },
  );
const notFound = () => problem(404, 'DATASTORE_NOT_FOUND', 'Data store not found');

const ENGINES = ['neo4j', 'milvus', 'qdrant', 'opensearch', 'ecphoria'] as const;
type Engine = (typeof ENGINES)[number];
const isEngine = (value: unknown): value is Engine =>
  typeof value === 'string' && (ENGINES as readonly string[]).includes(value);
const FAMILY: Record<Engine, string> = {
  neo4j: 'graph',
  milvus: 'vector',
  qdrant: 'vector',
  opensearch: 'search',
  ecphoria: 'search',
};

type Capability = {
  max_replicas: number;
  forbidden_replicas: number[];
  copies: boolean;
  max_copies: number;
  editions: string[];
  scale_down: boolean;
};

/** `DataStoreEngines.capability(engine, edition)` du backend. */
function capability(engine: Engine, edition?: string): Capability {
  const editions = engine === 'neo4j' ? ['community', 'enterprise'] : [];
  switch (engine) {
    case 'qdrant':
      return {
        max_replicas: 7,
        forbidden_replicas: [],
        copies: true,
        max_copies: 7,
        editions,
        scale_down: false,
      };
    case 'opensearch':
      return {
        max_replicas: 9,
        forbidden_replicas: [2],
        copies: true,
        max_copies: 9,
        editions,
        scale_down: false,
      };
    case 'ecphoria':
      // Raft : 2 refusé (pas de quorum), pas de copies à choisir, pas de descente (EcphoriaEngine).
      return {
        max_replicas: 5,
        forbidden_replicas: [2],
        copies: false,
        max_copies: 1,
        editions,
        scale_down: false,
      };
    case 'neo4j':
      return edition === 'community'
        ? {
            max_replicas: 1,
            forbidden_replicas: [],
            copies: false,
            max_copies: 1,
            editions,
            scale_down: false,
          }
        : {
            max_replicas: 7,
            forbidden_replicas: [2],
            copies: true,
            max_copies: 3,
            editions,
            scale_down: false,
          };
    default:
      return {
        max_replicas: 1,
        forbidden_replicas: [],
        copies: false,
        max_copies: 1,
        editions,
        scale_down: false,
      };
  }
}

type Policy = {
  engine: Engine;
  tenant_id?: string;
  enabled: boolean;
  min_replicas: number;
  max_replicas: number;
  default_replicas: number;
  max_copies: number;
  editions: string[];
  licence_reference?: string;
  licence_attested_by?: string;
  licence_attested_at?: string;
  updated: string;
};

/** `DataStoreEngines.defaultPolicy` : Qdrant et OpenSearch 1..5 (copies ≤ 3), Neo4j Community 1..1, Milvus 1..1. */
function defaultPolicy(engine: Engine): Policy {
  const wide = engine === 'qdrant' || engine === 'opensearch' || engine === 'ecphoria';
  return {
    engine,
    enabled: true,
    min_replicas: 1,
    max_replicas: wide ? 5 : 1,
    default_replicas: 1,
    max_copies: engine === 'ecphoria' ? 1 : wide ? 3 : 1,
    editions: engine === 'neo4j' ? ['community'] : [],
    updated: new Date(NOW.getTime() - 2 * 86_400_000).toISOString(),
  };
}

type Endpoint = { name: string; protocol: string; host: string; port: number; url: string };
export type MockDataStore = {
  id: string;
  name: string;
  description?: string;
  project_id?: string;
  infrastructure_id: string;
  engine: Engine;
  family: string;
  instance_type: string;
  storage_size: string;
  storage_class: string;
  replication: { replicas: number; copies: number };
  options: {
    engine: Engine;
    replication_factor?: number;
    edition?: string;
    embedding?: { provider?: string; model?: string; dimension?: number; url?: string };
    lexical_profile?: string;
    client_keys?: { name: string; role: string; sha256: string }[];
    external_clients?: { namespace: string; pod_labels: Record<string, string> }[];
  };
  owner: string;
  labels?: Record<string, string>;
  version: string;
  status: string;
  endpoints: Endpoint[];
  tls_certificate: string;
  connection_id?: string;
  created: string;
  updated: string;
  /** Mock seulement : instant du dernier démarrage (l'état passe `starting` → `running` après 6 s). */
  startedAt?: number;
};

const VERSIONS: Record<Engine, string> = {
  qdrant: '1.15.5',
  opensearch: '3.2.0',
  neo4j: '2025.10.1',
  milvus: '2.6.2',
  ecphoria: '0.1.0',
};
const PORTS: Record<Engine, { name: string; protocol: string; port: number }[]> = {
  qdrant: [
    { name: 'rest', protocol: 'https', port: 6333 },
    { name: 'grpc', protocol: 'grpc', port: 6334 },
  ],
  opensearch: [{ name: 'rest', protocol: 'https', port: 9200 }],
  neo4j: [
    { name: 'https', protocol: 'https', port: 7473 },
    { name: 'bolt', protocol: 'bolt+s', port: 7687 },
  ],
  milvus: [{ name: 'rest', protocol: 'https', port: 19530 }],
  // Le REST d'Ecphoria ne sert pas le TLS : http dans le cluster, la NetworkPolicy du magasin est la frontière.
  ecphoria: [{ name: 'rest', protocol: 'http', port: 8432 }],
};

/** Un certificat factice, PUBLIC par nature (le vrai est auto-signé par graal) : aucune clé privée ici. */
const FAKE_CERTIFICATE = [
  '-----BEGIN CERTIFICATE-----',
  'MIIBszCCAVmgAwIBAgIUZ3JhYWwtbWFnYXNpbi1tb2NrMAoGCCqGSM49BAMCMCgx',
  'JjAkBgNVBAMMHWRzLmdyYWFsLWVudHJlcG90cy5zdmMgKG1vY2spMB4XDTI2MTEx',
  'NDAwMDAwMFoXDTM2MTExMTAwMDAwMFowKDEmMCQGA1UEAwwdZHMuZ3JhYWwtZW50',
  'cmVwb3RzLnN2YyAobW9jaykwWTATBgcqhkjOPQIBBggqhkjOPQMBBwNCAAQmb2Nr',
  '-----END CERTIFICATE-----',
].join('\n');

const endpointsOf = (engine: Engine, host: string): Endpoint[] =>
  PORTS[engine].map((port) => ({
    ...port,
    host,
    url: `${port.protocol}://${host}:${port.port}`,
  }));

function seedStores(): MockDataStore[] {
  const at = (days: number) => new Date(NOW.getTime() - days * 86_400_000).toISOString();
  const qdrantHost = 'ds-6c1e0b5f7a2d.graal-entrepots.svc';
  const neo4jHost = 'ds-0a7d3e9b1c5f.graal-entrepots.svc';
  return [
    {
      id: 'ds_qdrant_docs',
      name: 'embeddings-docs',
      description: 'Vecteurs des notices techniques, pour l’assistant documentaire.',
      project_id: 'prj_meteo',
      infrastructure_id: 'inf_entrepots_prives',
      engine: 'qdrant',
      family: 'vector',
      instance_type: 'Standard_General_D4_v1',
      storage_size: '20Gi',
      storage_class: 'csi-rbd-sc',
      replication: { replicas: 3, copies: 2 },
      options: { engine: 'qdrant', replication_factor: 2 },
      owner: 'usr_claire',
      labels: { 'graal.systems/project': 'prj_meteo', domaine: 'meteo' },
      version: VERSIONS.qdrant,
      status: 'running',
      endpoints: endpointsOf('qdrant', qdrantHost),
      tls_certificate: FAKE_CERTIFICATE,
      connection_id: '0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061',
      created: at(4),
      updated: at(1),
    },
    {
      id: 'ds_neo4j_reseau',
      name: 'graphe-reseau',
      description: 'Topologie du réseau et dépendances entre postes sources.',
      project_id: 'prj_meteo',
      infrastructure_id: 'inf_entrepots_prives',
      engine: 'neo4j',
      family: 'graph',
      instance_type: 'Standard_Development_D2_v1',
      storage_size: '10Gi',
      storage_class: 'csi-rbd-sc',
      replication: { replicas: 1, copies: 1 },
      options: { engine: 'neo4j', edition: 'community' },
      owner: 'usr_claire',
      labels: { 'graal.systems/project': 'prj_meteo' },
      version: VERSIONS.neo4j,
      status: 'stopped',
      endpoints: endpointsOf('neo4j', neo4jHost),
      tls_certificate: FAKE_CERTIFICATE,
      connection_id: '7f3a2b10-4c5d-4e6f-8a9b-0c1d2e3f4a5b',
      created: at(9),
      updated: at(2),
    },
    {
      id: 'ds_ecphoria_corpus',
      name: 'memoire-corpus',
      description: 'Mémoire documentaire du corpus : recherche hybride pour les agents.',
      project_id: 'prj_meteo',
      infrastructure_id: 'inf_entrepots_prives',
      engine: 'ecphoria',
      family: 'search',
      instance_type: 'Standard_Development_D2_v1',
      storage_size: '10Gi',
      storage_class: 'csi-rbd-sc',
      replication: { replicas: 3, copies: 1 },
      options: {
        engine: 'ecphoria',
        embedding: {
          provider: 'ollama',
          model: 'nomic-embed-text',
          dimension: 768,
          url: 'http://ollama.ia.svc:11434',
        },
        lexical_profile: 'multilingual',
        // Empreinte d'une clé factice (mock) : jamais un secret.
        client_keys: [{ name: 'assistant-docs', role: 'reader', sha256: 'ab'.repeat(32) }],
        external_clients: [{ namespace: 'assistant', pod_labels: { app: 'assistant-docs' } }],
      },
      owner: 'usr_claire',
      labels: { 'graal.systems/project': 'prj_meteo' },
      version: VERSIONS.ecphoria,
      status: 'running',
      endpoints: endpointsOf('ecphoria', 'ds-3d9a41c7e0b2.graal-entrepots.svc'),
      tls_certificate: FAKE_CERTIFICATE,
      connection_id: '5b8c1d2e-3f4a-4b6c-9d0e-1f2a3b4c5d6e',
      created: at(3),
      updated: at(1),
    },
  ];
}

type State = {
  stores: MockDataStore[];
  policies: Policy[];
  sequence: number;
  denied: boolean;
  ecphoriaPinned: boolean;
};
const fresh = (): State => ({
  stores: seedStores(),
  policies: [],
  sequence: 0,
  denied: false,
  ecphoriaPinned: false,
});
let state = fresh();

export function resetDatastoreDb(): void {
  state = fresh();
}

/** Tests de contrat : l'appelant n'est PAS administrateur de la plateforme (remis à zéro par `resetDatastoreDb`). */
export function denyPlatformAdmin(): void {
  state.denied = true;
}

/** Tests de contrat : une surcharge du locataire déjà posée (pour la retirer). */
export function seedTenantPolicy(tenant: string, engine: Engine): void {
  state.policies = [...state.policies, { ...defaultPolicy(engine), tenant_id: tenant, max_replicas: 3 }];
}

const scenario = () =>
  typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem('graal.mock.datastores');
const platformAdmin = () =>
  !state.denied &&
  (typeof sessionStorage === 'undefined' || sessionStorage.getItem('graal.mock.tenants') !== 'forbidden');

/** Tests de contrat : l'opérateur a épinglé l'image d'Ecphoria (`graal.datastore.ecphoria.image`). */
export function pinEcphoriaImage(): void {
  state.ecphoriaPinned = true;
}

/**
 * Ce que sert l'installation simulée : Milvus n'a pas de moteur, `off` coupe tout. Ecphoria n'a AUCUNE image par
 * défaut (jamais de condensat inventé) : il reste indisponible — motif `graal.datastore.ecphoria.image is empty`,
 * création 501 — tant que l'opérateur ne l'a pas épinglée (`sessionStorage['graal.mock.datastores'] = 'ecphoria'`).
 */
function unavailable(engine: Engine): string | undefined {
  if (scenario() === 'off') return 'graal.datastore.' + engine + '.image is empty';
  if (engine === 'ecphoria' && !state.ecphoriaPinned && scenario() !== 'ecphoria')
    return 'graal.datastore.ecphoria.image is empty';
  return engine === 'milvus' ? 'engine not implemented yet' : undefined;
}

/** La ligne du locataire, sinon le défaut (`DataStorePolicies.effective`). */
function effective(engine: Engine, tenant: string | null): Policy & { scope: 'default' | 'tenant' } {
  const own = state.policies.find((policy) => policy.engine === engine && policy.tenant_id === tenant);
  if (own) return { ...own, scope: 'tenant' };
  if (scenario() === 'neo4j-enterprise' && engine === 'neo4j' && tenant === 'graal-admin')
    return {
      ...defaultPolicy('neo4j'),
      tenant_id: 'graal-admin',
      max_replicas: 5,
      max_copies: 3,
      editions: ['community', 'enterprise'],
      licence_reference: 'NEO4J-ENT-2026-0042',
      licence_attested_by: 'usr_camille',
      licence_attested_at: new Date(NOW.getTime() - 86_400_000).toISOString(),
      scope: 'tenant',
    };
  const fallback = state.policies.find(
    (policy) => policy.engine === engine && policy.tenant_id === undefined,
  );
  return { ...(fallback ?? defaultPolicy(engine)), scope: 'default' };
}

function engineView(engine: Engine, tenant: string | null) {
  const policy = effective(engine, tenant);
  const reason = policy.enabled ? unavailable(engine) : 'disabled by the platform';
  const view: Record<string, unknown> = {
    ...policy,
    family: FAMILY[engine],
    capability: capability(engine),
    available: reason === undefined,
  };
  if (reason) view['unavailable_reason'] = reason;
  if (policy.scope === 'default') delete view['tenant_id'];
  return view;
}

/** `DataStorePolicies.validatePolicy` : la politique écrite, ou le motif du refus. */
function validatePolicy(engine: Engine, body: Record<string, unknown>, tenant?: string): Policy | string {
  const defaults = defaultPolicy(engine);
  const cap = capability(engine);
  const number = (key: string) => (typeof body[key] === 'number' ? (body[key] as number) : undefined);
  const min = number('min_replicas') ?? defaults.min_replicas;
  const max = number('max_replicas') ?? Math.max(min, defaults.max_replicas);
  const preferred = number('default_replicas') ?? min;
  const copies = number('max_copies') ?? Math.min(defaults.max_copies, max);
  if (min < 1) return 'min_replicas must be at least 1';
  if (max > cap.max_replicas)
    return `max_replicas must be at most ${cap.max_replicas} (what ${engine} supports)`;
  if (max < min) return `max_replicas must be at least min_replicas (${min})`;
  if (preferred < min || preferred > max)
    return `default_replicas must be between min_replicas and max_replicas (${min}..${max})`;
  if (cap.forbidden_replicas.includes(preferred))
    return `default_replicas can not be ${preferred} for ${engine} (no quorum)`;
  const ceiling = Math.min(max, cap.max_copies);
  if (copies < 1 || copies > ceiling) return `max_copies must be between 1 and ${ceiling}`;
  const asked = Array.isArray(body['editions']) ? (body['editions'] as unknown[]).map(String) : [];
  for (const edition of asked)
    if (!cap.editions.includes(edition))
      return cap.editions.length === 0
        ? `editions: ${engine} has no edition`
        : `editions: must be among ${cap.editions.join(', ')}`;
  const editions = asked.length === 0 && engine === 'neo4j' ? ['community'] : [...new Set(asked)];
  return {
    engine,
    ...(tenant ? { tenant_id: tenant } : {}),
    enabled: body['enabled'] !== false,
    min_replicas: min,
    max_replicas: max,
    default_replicas: preferred,
    max_copies: copies,
    editions,
    updated: new Date().toISOString(),
  };
}

const view = (store: MockDataStore) => {
  const status =
    store.status === 'starting' && store.startedAt !== undefined && Date.now() - store.startedAt > 6_000
      ? 'running'
      : store.status;
  if (status !== store.status) store.status = status;
  const copy: Record<string, unknown> = { ...store };
  delete copy['startedAt'];
  return copy;
};

const find = (id: string) => state.stores.find((store) => store.id === id);
const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

/** `DataStorePolicies.validateRequest` : la réplication, ou le motif du refus. */
function validateReplication(
  engine: Engine,
  policy: Policy,
  edition: string | undefined,
  replicas: number,
  copies: number,
): string | undefined {
  const cap = capability(engine, edition);
  const max = Math.min(policy.max_replicas, cap.max_replicas);
  if (replicas < policy.min_replicas || replicas > max)
    return `replication.replicas must be between ${policy.min_replicas} and ${max} for ${engine}${edition ? ` ${edition}` : ''}`;
  if (cap.forbidden_replicas.includes(replicas))
    return `replication.replicas can not be ${replicas} for ${engine} (no quorum)`;
  if (copies < 1) return 'replication.copies must be at least 1';
  if (!cap.copies && copies > 1)
    return `replication.copies must be 1: ${engine}${edition ? ` ${edition}` : ''} does not replicate data`;
  if (copies > replicas) return `replication.copies must be at most replication.replicas (${replicas})`;
  const maxCopies = Math.min(policy.max_copies, cap.max_copies);
  if (copies > maxCopies) return `replication.copies must be at most ${maxCopies} for ${engine}`;
  return undefined;
}

/** Le nom, la description ou les étiquettes changent-ils ? (le reste d'un PATCH Ecphoria identique est sans effet) */
const changedDefinition = (before: MockDataStore, after: MockDataStore) =>
  JSON.stringify([before.name, before.description, before.labels, before.project_id]) !==
  JSON.stringify([after.name, after.description, after.labels, after.project_id]);

const NAME = /^[a-z0-9]([a-z0-9_-]{0,61}[a-z0-9])?$/u;
const SHA256 = /^[0-9a-f]{64}$/u;
const DNS_LABEL = /^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$/u;
const LABEL_NAME = /^[A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?$/u;
const LABEL_VALUE = /^([A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?)?$/u;
const KEY_ROLES = ['reader', 'writer', 'service', 'admin'];

type EcphoriaOptions = NonNullable<MockDataStore['options']> & { engine: 'ecphoria' };

/** `EcphoriaDataStoreOptions.validate()` : les options normalisées, ou le motif du refus (400 `DATASTORE_INVALID`). */
function validateEcphoria(options: Record<string, unknown>): EcphoriaOptions | string {
  const lexical = text(options['lexical_profile']) || 'default';
  if (!['default', 'multilingual'].includes(lexical))
    return 'options.lexical_profile must be one of [default, multilingual]';
  const embedding = (options['embedding'] ?? {}) as Record<string, unknown>;
  const provider = text(embedding['provider']) || 'none';
  if (!['none', 'ollama', 'openai_compatible', 'local'].includes(provider))
    return 'options.embedding.provider must be one of [none, ollama, openai_compatible, local]';
  const dimension = embedding['dimension'];
  if (
    dimension !== undefined &&
    (!Number.isInteger(dimension) || (dimension as number) < 1 || (dimension as number) > 8192)
  )
    return 'options.embedding.dimension must be between 1 and 8192';
  const url = text(embedding['url']);
  if (url && !/^https?:\/\/[^\s"'\\]{1,2040}$/u.test(url))
    return 'options.embedding.url must be an http(s) address (2048 characters at most, no whitespace or quote)';
  if (provider === 'none' && (text(embedding['model']) || url))
    return 'options.embedding.model and url are meaningless with provider none';
  const keys = (options['client_keys'] ?? []) as Record<string, unknown>[];
  if (keys.length > 20) return 'options.client_keys holds at most 20 keys';
  const names = new Set<string>();
  for (const [index, key] of keys.entries()) {
    const at = `options.client_keys[${index}]`;
    const name = text(key['name']);
    if (!NAME.test(name))
      return `${at}.name must be 1 to 63 lowercase letters, digits, '-' or '_', starting and ending with a letter or digit`;
    if (names.has(name)) return `${at}.name '${name}' is already used by another client key`;
    names.add(name);
    if (!KEY_ROLES.includes(text(key['role']))) return `${at}.role must be one of [${KEY_ROLES.join(', ')}]`;
    if (!SHA256.test(text(key['sha256'])))
      return `${at}.sha256 must be exactly 64 lowercase hexadecimal characters (the SHA-256 of the secret, never the secret)`;
  }
  const clients = (options['external_clients'] ?? []) as Record<string, unknown>[];
  if (clients.length > 20) return 'options.external_clients holds at most 20 entries';
  for (const [index, client] of clients.entries()) {
    const at = `options.external_clients[${index}]`;
    if (!DNS_LABEL.test(text(client['namespace'])))
      return `${at}.namespace must be a DNS label (lowercase letters, digits and '-', 63 characters at most)`;
    const labels = (client['pod_labels'] ?? {}) as Record<string, string>;
    const entries = Object.entries(labels);
    if (entries.length === 0)
      return `${at}.pod_labels is required: an empty selector would open the whole namespace ${text(client['namespace'])}`;
    if (entries.length > 10) return `${at}.pod_labels holds at most 10 labels`;
    for (const [key, value] of entries) {
      if (!LABEL_NAME.test(key)) return `${at}.pod_labels has an invalid label name '${key}'`;
      if (!LABEL_VALUE.test(String(value)))
        return `${at}.pod_labels['${key}'] is not a valid label value (63 characters at most)`;
    }
  }
  return {
    engine: 'ecphoria',
    embedding: {
      provider,
      ...(text(embedding['model']) ? { model: text(embedding['model']) } : {}),
      ...(typeof dimension === 'number' ? { dimension } : {}),
      ...(url ? { url } : {}),
    },
    lexical_profile: lexical,
    ...(keys.length > 0
      ? {
          client_keys: keys.map((k) => ({
            name: text(k['name']),
            role: text(k['role']),
            sha256: text(k['sha256']),
          })),
        }
      : {}),
    ...(clients.length > 0
      ? {
          external_clients: clients.map((c) => ({
            namespace: text(c['namespace']),
            pod_labels: c['pod_labels'] as Record<string, string>,
          })),
        }
      : {}),
  };
}

const LOG_LINES: Record<Engine, string[]> = {
  qdrant: [
    'INFO storage::content_manager::consensus: Raft peer joined the cluster',
    'INFO qdrant: TLS enabled for REST and gRPC APIs',
    'INFO actix_web::middleware::logger: "POST /collections/notices/points/scroll HTTP/1.1" 200',
    'INFO collection::shards::replica_set: shard 0 replicated on 2 peers',
  ],
  opensearch: [
    '[INFO ][o.o.c.c.Coordinator] cluster-manager node changed',
    '[INFO ][o.o.s.c.ConfigurationRepository] security index ready',
    '[INFO ][o.o.c.r.a.AllocationService] Cluster health status changed from [YELLOW] to [GREEN]',
  ],
  neo4j: [
    'INFO  Starting...',
    'INFO  Bolt enabled on 0.0.0.0:7687.',
    'INFO  HTTPS enabled on 0.0.0.0:7473.',
    'INFO  Started.',
  ],
  milvus: ['[INFO] Milvus standalone started'],
  ecphoria: [
    'INFO ecphoria_server: listening on 0.0.0.0:8432 (REST, MCP)',
    'INFO ecphoria_cluster: raft group joined, leader elected',
    'INFO ecphoria_gateway::auth: 2 api keys loaded from the keys Secret',
  ],
};

const INSPECTIONS: Record<Engine, { name: string; kind: string; properties: Record<string, unknown> }[]> = {
  qdrant: [
    {
      name: 'notices',
      kind: 'collection',
      properties: { points: 18_432, dimension: 384, distance: 'Cosine', replication_factor: 2 },
    },
    {
      name: 'faq',
      kind: 'collection',
      properties: { points: 1_204, dimension: 384, distance: 'Cosine', replication_factor: 2 },
    },
  ],
  opensearch: [{ name: 'documents', kind: 'index', properties: { docs: 52_000, replicas: 1 } }],
  neo4j: [
    { name: 'Poste', kind: 'label', properties: { nodes: 2_311 } },
    { name: 'ALIMENTE', kind: 'relationship', properties: { relationships: 4_870 } },
  ],
  milvus: [],
  ecphoria: [{ name: 'documents', kind: 'index', properties: { documents: 479, memories: 1_204 } }],
};

export function datastoreHandlers() {
  return [
    // ── Politique des moteurs (décision D4) ─────────────────────────────────
    http.get(route('/datastore-engines'), ({ request }) =>
      HttpResponse.json(
        ENGINES.map((engine) => engineView(engine, request.headers.get('X-Tenant'))),
        { headers: JSON_HEADERS },
      ),
    ),

    http.put(route('/datastore-engines/:engine'), async ({ params, request }) => {
      if (!platformAdmin()) return problem(403, 'UNAUTHORIZED', 'platform administrator only');
      const engine = String(params['engine']);
      if (!isEngine(engine)) return invalid(`engine must be one of ${ENGINES.join(', ')}`);
      const body = (await request.json()) as Record<string, unknown>;
      if (text(body['licence_reference']))
        return invalid(
          `licence_reference is attested per tenant: PUT /tenants/{tenantId}/datastore-engines/${engine}`,
        );
      const policy = validatePolicy(engine, body);
      if (typeof policy === 'string') return invalid(policy);
      if (policy.editions.includes('enterprise'))
        return invalid('editions: enterprise is allowed per tenant, with an attested licence');
      state.policies = [
        ...state.policies.filter((item) => !(item.engine === engine && !item.tenant_id)),
        policy,
      ];
      return HttpResponse.json(engineView(engine, null), { headers: JSON_HEADERS });
    }),

    http.put(route('/tenants/:tenantId/datastore-engines/:engine'), async ({ params, request }) => {
      if (!platformAdmin()) return problem(403, 'UNAUTHORIZED', 'platform administrator only');
      const engine = String(params['engine']);
      const tenant = String(params['tenantId']);
      if (!isEngine(engine)) return invalid(`engine must be one of ${ENGINES.join(', ')}`);
      if (tenant === 'inconnu') return problem(404, 'TENANT_NOT_FOUND', `Tenant ${tenant} not found`);
      const body = (await request.json()) as Record<string, unknown>;
      const policy = validatePolicy(engine, body, tenant);
      if (typeof policy === 'string') return invalid(policy);
      const licence = text(body['licence_reference']);
      if (licence.length > 255) return invalid('licence_reference is 255 characters at most');
      if (licence) {
        policy.licence_reference = licence;
        policy.licence_attested_by = 'usr_camille';
        policy.licence_attested_at = new Date().toISOString();
      }
      if (policy.editions.includes('enterprise') && !licence)
        return invalid('editions: enterprise needs a licence_reference (BYOL)');
      state.policies = [
        ...state.policies.filter((item) => !(item.engine === engine && item.tenant_id === tenant)),
        policy,
      ];
      return HttpResponse.json(engineView(engine, tenant), { headers: JSON_HEADERS });
    }),

    http.delete(route('/tenants/:tenantId/datastore-engines/:engine'), ({ params }) => {
      if (!platformAdmin()) return problem(403, 'UNAUTHORIZED', 'platform administrator only');
      const engine = String(params['engine']);
      const tenant = String(params['tenantId']);
      if (tenant === 'inconnu') return problem(404, 'TENANT_NOT_FOUND', `Tenant ${tenant} not found`);
      const before = state.policies.length;
      state.policies = state.policies.filter(
        (item) => !(item.engine === engine && item.tenant_id === tenant),
      );
      return state.policies.length < before
        ? new HttpResponse(null, { status: 204 })
        : problem(404, 'DATASTORE_ENGINE_POLICY_NOT_FOUND', `No policy of ${engine} for tenant ${tenant}`);
    }),

    // ── Magasins ────────────────────────────────────────────────────────────
    http.get(route('/datastores'), ({ request }) => {
      const url = new URL(request.url);
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 20);
      return HttpResponse.json(page(state.stores.map(view), number, size), { headers: JSON_HEADERS });
    }),

    http.get(route('/datastores/:datastoreId'), ({ params }) => {
      const store = find(String(params['datastoreId']));
      return store ? HttpResponse.json(view(store), { headers: JSON_HEADERS }) : notFound();
    }),

    http.post(route('/datastores'), async ({ request }) => {
      const tenant = request.headers.get('X-Tenant');
      const body = (await request.json()) as Record<string, unknown>;
      const engine = text(body['engine']).toLowerCase();
      if (!engine) return invalid(`engine is required, one of [${ENGINES.join(', ')}]`);
      if (!isEngine(engine)) return invalid(`engine must be one of [${ENGINES.join(', ')}]`);
      const name = text(body['name']);
      if (!name || name.length > 255) return invalid('name is required (255 characters at most)');
      const options = (body['options'] ?? { engine }) as Record<string, unknown>;
      if (options['engine'] !== engine)
        return invalid(`options.engine must be the engine of the data store (${engine})`);
      const edition = engine === 'neo4j' ? text(options['edition']) || 'community' : undefined;
      const ecphoria = engine === 'ecphoria' ? validateEcphoria(options) : undefined;
      if (typeof ecphoria === 'string') return invalid(ecphoria);
      const policy = effective(engine, tenant);
      if (!policy.enabled) return disabled(`datastore.${engine}`);
      if (edition === 'enterprise' && !policy.licence_reference)
        return disabled('datastore.neo4j-enterprise');
      if (edition && !['community', 'enterprise'].includes(edition))
        return invalid('options.edition must be among [community, enterprise]');
      if (edition && !policy.editions.includes(edition))
        return invalid(
          `options.edition ${edition} is not allowed by the platform for neo4j (allowed: [${policy.editions.join(', ')}])`,
        );
      const replication = (body['replication'] ?? {}) as Record<string, unknown>;
      const replicas =
        typeof replication['replicas'] === 'number' ? replication['replicas'] : policy.default_replicas;
      const copies = typeof replication['copies'] === 'number' ? replication['copies'] : 1;
      const refused = validateReplication(engine, policy, edition, replicas, copies);
      if (refused) return invalid(refused);
      if (unavailable(engine)) return disabled(`datastore.${engine}`);
      const infrastructureId = text(body['infrastructure_id']);
      if (!infrastructureId)
        return problem(400, 'MISSING_PARAMETER', 'Parameter infrastructure_id is mandatory');
      const infrastructure = adminDb.infrastructure(tenant, infrastructureId);
      if (!infrastructure)
        return problem(400, 'INFRASTRUCTURE_NOT_FOUND', `Infrastructure ${infrastructureId} doesn't exist`);
      const refusal = managedRefusal(infrastructure, 'datastore');
      if (refusal) return problem(400, 'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED', refusal);
      if (!text(body['instance_type']))
        return problem(400, 'MISSING_PARAMETER', 'Parameter instance_type is mandatory');
      if (!text(body['storage_class']))
        return problem(400, 'MISSING_PARAMETER', 'Parameter storage_class is mandatory');
      const storageSize = text(body['storage_size']) || '10Gi';
      if (!/^[1-9][0-9]{0,5}(Mi|Gi|Ti)$/u.test(storageSize))
        return invalid(`storage_size must be a Kubernetes quantity such as 10Gi, got ${storageSize}`);
      state.sequence += 1;
      const id = `ds_${engine}_${state.sequence.toString().padStart(3, '0')}`;
      const host = `ds-${id.replace(/_/gu, '-')}.${infrastructure.target?.namespace ?? 'graal-entrepots'}.svc`;
      const project = text(body['project_id']) || undefined;
      const now = new Date().toISOString();
      const store: MockDataStore = {
        id,
        name,
        ...(text(body['description']) ? { description: text(body['description']) } : {}),
        ...(project ? { project_id: project } : {}),
        infrastructure_id: infrastructureId,
        engine,
        family: FAMILY[engine],
        instance_type: text(body['instance_type']),
        storage_size: storageSize,
        storage_class: text(body['storage_class']),
        replication: { replicas, copies },
        options: ecphoria
          ? ecphoria
          : engine === 'qdrant'
            ? { engine, replication_factor: copies }
            : edition
              ? { engine, edition }
              : { engine },
        owner: 'usr_camille',
        labels: {
          ...((body['labels'] as Record<string, string> | undefined) ?? {}),
          ...(project ? { 'graal.systems/project': project } : {}),
        },
        version: VERSIONS[engine],
        status: 'starting',
        endpoints: endpointsOf(engine, host),
        tls_certificate: FAKE_CERTIFICATE,
        created: now,
        updated: now,
        startedAt: Date.now(),
      };
      state.stores = [...state.stores, store];
      return HttpResponse.json(view(store), {
        status: 201,
        headers: { ...JSON_HEADERS, Location: `/api/v1/datastores/${id}` },
      });
    }),

    http.patch(route('/datastores/:datastoreId'), async ({ params, request }) => {
      const store = find(String(params['datastoreId']));
      if (!store) return notFound();
      const operations = (await request.json()) as { op: string; path: string; value?: unknown }[];
      const next = JSON.parse(JSON.stringify(store)) as MockDataStore;
      for (const operation of operations) applyPatch(next as unknown as Record<string, unknown>, operation);
      for (const field of [
        'engine',
        'infrastructure_id',
        'instance_type',
        'storage_size',
        'storage_class',
      ] as const)
        if (next[field] !== store[field]) return invalid(`${field} can not be changed`);
      if (next.options?.edition !== store.options?.edition)
        return invalid('options.edition can not be changed');
      if (!text(next.name)) return invalid('name is required (255 characters at most)');
      let accessChanged = false;
      if (store.engine === 'ecphoria') {
        const checked = validateEcphoria(next.options as unknown as Record<string, unknown>);
        if (typeof checked === 'string') return invalid(checked);
        const index = (options: MockDataStore['options']) =>
          JSON.stringify([options.embedding, options.lexical_profile ?? 'default']);
        if (index(checked) !== index(store.options))
          return problem(
            400,
            'DATASTORE_OPTIONS_IMMUTABLE',
            'Data store options can not be changed after creation: options.embedding and options.lexical_profile (the vector index depends on them); only options.client_keys and options.external_clients change',
          );
        const access = (options: MockDataStore['options']) =>
          JSON.stringify([options.client_keys ?? [], options.external_clients ?? []]);
        accessChanged = access(checked) !== access(store.options);
        next.options = checked;
      }
      const replicas = next.replication?.replicas ?? store.replication.replicas;
      const copies = next.replication?.copies ?? store.replication.copies;
      if (replicas < store.replication.replicas) return disabled('datastore.scale-down');
      const refused = validateReplication(
        store.engine,
        effective(store.engine, request.headers.get('X-Tenant')),
        store.options.edition,
        replicas,
        copies,
      );
      if (refused) return invalid(refused);
      const scaled = replicas !== store.replication.replicas;
      Object.assign(store, next, {
        replication: { replicas, copies },
        ...(store.engine === 'qdrant' ? { options: { ...next.options, replication_factor: copies } } : {}),
        // Ecphoria : un PATCH identique ne touche à rien (ni Secret, ni NetworkPolicy, ni redémarrage).
        ...(store.engine === 'ecphoria' && !accessChanged && !scaled && !changedDefinition(store, next)
          ? {}
          : { updated: new Date().toISOString() }),
        ...((scaled || accessChanged) && store.status === 'running'
          ? { status: 'starting', startedAt: Date.now() }
          : {}),
      });
      return HttpResponse.json(view(store), { headers: JSON_HEADERS });
    }),

    http.delete(route('/datastores/:datastoreId'), ({ params, request }) => {
      const purge = new URL(request.url).searchParams.get('purge') ?? 'false';
      if (purge !== 'true' && purge !== 'false')
        return problem(
          400,
          'WRONG_TYPE_PARAMETER',
          `Parameter purge is expected to be a boolean, got value: ${purge}`,
        );
      const id = String(params['datastoreId']);
      if (!find(id)) return notFound();
      state.stores = state.stores.filter((store) => store.id !== id);
      return new HttpResponse(null, { status: 202 });
    }),

    ...(['start', 'stop'] as const).map((action) =>
      http.post(route(`/datastores/:datastoreId/${action}`), ({ params }) => {
        const store = find(String(params['datastoreId']));
        if (!store) return notFound();
        if (unavailable(store.engine)) return disabled(`datastore.${store.engine}`);
        Object.assign(
          store,
          action === 'start'
            ? { status: 'starting', startedAt: Date.now() }
            : { status: 'stopped', startedAt: undefined },
          { updated: new Date().toISOString() },
        );
        return new HttpResponse(null, { status: 202 });
      }),
    ),

    http.get(route('/datastores/:datastoreId/logs'), ({ params }) => {
      const store = find(String(params['datastoreId']));
      if (!store) return notFound();
      const lines = LOG_LINES[store.engine];
      const entries = Array.from({ length: store.replication.replicas }, (_, pod) =>
        lines.map((message, index) => ({
          at: new Date(NOW.getTime() - (lines.length - index) * 4_000 - pod * 1_000).toISOString(),
          message,
          source: `ds-${store.id.replace(/_/gu, '-')}-${pod}`,
          level: 'INFO',
        })),
      ).flat();
      return HttpResponse.json(entries, { headers: JSON_HEADERS });
    }),

    http.get(route('/datastores/:datastoreId/inspect'), ({ params }) => {
      const store = find(String(params['datastoreId']));
      if (!store) return notFound();
      if (store.engine === 'milvus') return disabled('datastore.milvus.inspect');
      if (store.status === 'stopped') return invalid('the data store is not deployed yet');
      return HttpResponse.json(
        { engine: store.engine, objects: INSPECTIONS[store.engine], truncated: false, elapsed_ms: 42 },
        { headers: JSON_HEADERS },
      );
    }),
  ];
}
