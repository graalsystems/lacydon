// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { z } from 'zod';
import { JSON_MEDIA, JSON_PATCH } from '../api/media.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool, type ToolContext } from './types.ts';
import { id, items, notification, NOTIFY_OPERATIONS, pageQuery, pageShape, paged, pick } from './shared.ts';

/**
 * Magasins GÉRÉS non SQL (ADR 0120, lot 5) : graphe (Neo4j), vecteurs (Qdrant, Milvus), recherche (OpenSearch,
 * Ecphoria — ADR 0126 : mémoire d'agents à recherche hybride, REST authentifié par clés).
 * Trois lectures (`list_datastores`, `get_datastore`, `list_datastore_engines`) et quatre écritures
 * (`create_datastore`, `scale_datastore`, `start_datastore`, `stop_datastore`), aucune destructive : arrêter garde
 * les volumes et `start_datastore` le ramène ; supprimer un magasin reste un geste humain (console), comme régler
 * la politique des moteurs (`PUT /datastore-engines/…`, administrateur de la plateforme) — aucun outil ne l'appelle
 * (`test/contract.test.ts`).
 *
 * Projection stricte : un magasin ne rend JAMAIS de compte ni de secret (graal-api n'en rend pas ; la connexion du
 * projet, `connection_id`, les porte). Le certificat auto-signé est public (à épingler) : il est rendu par
 * `get_datastore` seulement. Les opérations de ce contexte déclarent `application/json` (pas de média `vnd`).
 *
 * Validations bon marché AVANT le réseau (règle 6) : moteur connu, réplicas et copies entiers ; et, pour
 * `create_datastore` et `scale_datastore`, les bornes de la politique EFFECTIVE du locataire (`GET
 * /datastore-engines`) — le serveur reste le juge (400 `DATASTORE_INVALID` nommant le champ). `scale_datastore` ne
 * fait que MONTER (revue de sécurité du 2026-11-14) : une descente draine des membres et supprime leurs volumes
 * (PVC), elle est refusée ici, nommément, avant toute écriture — geste humain, par la console ou l'API.
 */

const ENGINES = ['neo4j', 'milvus', 'qdrant', 'opensearch', 'ecphoria'] as const;
type Engine = (typeof ENGINES)[number];

const DATASTORE_FIELDS = [
  'id',
  'name',
  'description',
  'engine',
  'family',
  'version',
  'status',
  'replication',
  'instance_type',
  'storage_size',
  'storage_class',
  'project_id',
  'infrastructure_id',
  'connection_id',
  'owner',
  'labels',
  'created',
  'updated',
] as const;
const ENGINE_FIELDS = [
  'engine',
  'family',
  'enabled',
  'available',
  'unavailable_reason',
  'min_replicas',
  'default_replicas',
  'max_replicas',
  'max_copies',
  'editions',
  'scope',
  'capability',
  'licence_attested_at',
] as const;

type Store = {
  id?: string;
  name?: string;
  engine?: string;
  status?: string;
  project_id?: string;
  replication?: { replicas?: number; copies?: number };
  options?: {
    engine?: string;
    edition?: string;
    replication_factor?: number;
    embedding?: unknown;
    lexical_profile?: string;
    client_keys?: { name?: string; role?: string }[];
    external_clients?: unknown[];
  };
  endpoints?: unknown[];
  tls_certificate?: string;
};
type EnginePolicy = {
  engine?: string;
  enabled?: boolean;
  available?: boolean;
  unavailable_reason?: string;
  min_replicas?: number;
  max_replicas?: number;
  default_replicas?: number;
  max_copies?: number;
  editions?: string[];
  capability?: {
    max_replicas?: number;
    forbidden_replicas?: number[];
    copies?: boolean;
    max_copies?: number;
    scale_down?: boolean;
  };
};

/**
 * Les options rendues : Ecphoria ajoute le fournisseur de vecteurs, le profil lexical, les clients externes et les
 * clés clientes par leur NOM et leur rôle seulement (leur empreinte SHA-256 ne sert à aucun agent, le secret
 * n'existe pas côté graal).
 */
function optionsView(options: NonNullable<Store['options']>) {
  return {
    ...pick(options, [
      'engine',
      'edition',
      'replication_factor',
      'embedding',
      'lexical_profile',
      'external_clients',
    ]),
    ...(options.client_keys
      ? { client_keys: options.client_keys.map((key) => pick(key, ['name', 'role'])) }
      : {}),
  };
}

const EMBEDDING_PROVIDERS = ['none', 'ollama', 'openai_compatible', 'local'] as const;
const KEY_ROLES = ['reader', 'writer', 'service', 'admin'] as const;

const storePath = (datastoreId: string) => `/datastores/${encodeURIComponent(datastoreId)}`;
const summary = (store: unknown) => pick(store, DATASTORE_FIELDS);

const DATASTORE_HINTS: Record<number, string> = {
  404: 'No such data store, or not readable with /datastore/read (DATASTORE_NOT_FOUND). List them with `list_datastores`.',
};

async function withHints<T>(call: Promise<T>): Promise<T> {
  try {
    return await call;
  } catch (error) {
    const hint = error instanceof ApiError ? DATASTORE_HINTS[error.status] : undefined;
    if (error instanceof ApiError && hint) {
      const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
        hint?: unknown;
      };
      throw new ApiError(error.status, { ...body, hint: body.hint ?? hint }, error.message);
    }
    throw error;
  }
}

async function readStore(context: ToolContext, datastoreId: string): Promise<Store> {
  const { data } = await withHints(
    context.api.call<Store>({ method: 'GET', path: storePath(datastoreId), accept: JSON_MEDIA }),
  );
  return data ?? {};
}

async function readPolicy(context: ToolContext, engine: string): Promise<EnginePolicy | undefined> {
  const { data } = await context.api.call<EnginePolicy[]>({
    method: 'GET',
    path: '/datastore-engines',
    accept: JSON_MEDIA,
  });
  return (Array.isArray(data) ? data : []).find((item) => item.engine === engine);
}

/** Bornes effectives (politique ∩ capacité, `DataStorePolicies.validateRequest`) ; Neo4j Community : une réplique. */
function checkReplication(
  policy: EnginePolicy,
  edition: string | undefined,
  replicas: number,
  copies: number,
) {
  const capability = policy.capability ?? {};
  const community = policy.engine === 'neo4j' && edition !== 'enterprise';
  const capMax = community ? 1 : (capability.max_replicas ?? 1);
  const min = policy.min_replicas ?? 1;
  const max = Math.min(policy.max_replicas ?? min, capMax);
  if (replicas < min || replicas > max)
    throw new TypeError(
      `replicas must be between ${min} and ${max} for ${policy.engine} (policy of the platform).`,
    );
  if (!community && (capability.forbidden_replicas ?? []).includes(replicas))
    throw new TypeError(`${replicas} replicas do not make a quorum for ${policy.engine}.`);
  const replicates = community ? false : capability.copies === true;
  const maxCopies = replicates ? Math.min(policy.max_copies ?? 1, capability.max_copies ?? 1) : 1;
  if (copies > replicas) throw new TypeError(`copies must be at most replicas (${replicas}).`);
  if (copies > maxCopies) throw new TypeError(`copies must be at most ${maxCopies} for ${policy.engine}.`);
}

type EcphoriaArgs = {
  embedding_provider?: (typeof EMBEDDING_PROVIDERS)[number] | undefined;
  embedding_model?: string | undefined;
  embedding_dimension?: number | undefined;
  embedding_url?: string | undefined;
  lexical_profile?: 'default' | 'multilingual' | undefined;
  client_keys?: { name: string; role: string; sha256: string }[] | undefined;
  external_clients?: { namespace: string; pod_labels: Record<string, string> }[] | undefined;
};

/** `options` d'un Ecphoria (`EcphoriaDataStoreOptions`) : le serveur reste le juge (400 `DATASTORE_INVALID`). */
function ecphoriaOptions(args: EcphoriaArgs) {
  const provider = args.embedding_provider ?? 'none';
  return {
    engine: 'ecphoria',
    embedding: {
      provider,
      ...(args.embedding_model ? { model: args.embedding_model } : {}),
      ...(args.embedding_dimension !== undefined ? { dimension: args.embedding_dimension } : {}),
      ...(args.embedding_url ? { url: args.embedding_url } : {}),
    },
    lexical_profile: args.lexical_profile ?? 'default',
    ...(args.client_keys?.length ? { client_keys: args.client_keys } : {}),
    ...(args.external_clients?.length ? { external_clients: args.external_clients } : {}),
  };
}

export const listDatastores = defineTool({
  name: 'list_datastores',
  title: 'List managed data stores',
  description:
    'List the managed data stores of the tenant (ADR 0120): graph (neo4j), vector (qdrant, milvus) and search ' +
    '(opensearch, ecphoria) engines deployed by graal, with their status read from the cluster (running, starting, degraded, ' +
    'stopped, failed, unknown), replication (replicas, copies), instance type, project and managed connection ' +
    '(`connection_id`, the one a low-code job cites; an ecphoria store can also be bound to a job by a connection ' +
    'binding, role source = read-only key, destination = write key). Never an account nor a secret. Paginated.',
  readOnly: true,
  inputShape: { ...pageShape },
  operations: [{ method: 'GET', path: '/datastores', operationId: 'findDataStores' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/datastores',
      query: pageQuery(args),
      accept: JSON_MEDIA,
    });
    const page = items<{ project_id?: string }>(data);
    // Quand l'Application est limitée à un projet, on ne montre que ses magasins.
    const scoped = context.tenant.projectId
      ? { ...page, items: page.items.filter((store) => store.project_id === context.tenant.projectId) }
      : page;
    return paged(scoped, 'datastores', summary);
  },
});

export const getDatastore = defineTool({
  name: 'get_datastore',
  title: 'Get a managed data store',
  description:
    'Details of one managed data store: engine and edition, status, version, replication, its addresses inside ' +
    'the cluster (`endpoints`), its PUBLIC self-signed certificate to pin (`tls_certificate`), its project and ' +
    'managed connection (`connection_id`). Ecphoria: also its vector provider, lexical profile, declared client ' +
    'keys (names and roles only, never a key nor its fingerprint) and external clients. With `include_contents`, also its collections (qdrant, milvus), ' +
    'indexes (opensearch) or labels (neo4j), read with the read-only account (feature unavailable for an engine ' +
    'that can not be inspected yet). Never an account nor a secret.',
  readOnly: true,
  inputShape: {
    datastore_id: id('Data store id (see `list_datastores`).'),
    include_contents: z
      .boolean()
      .optional()
      .describe('Also read its collections, indexes or labels (one more call).'),
  },
  operations: [
    { method: 'GET', path: '/datastores/{datastoreId}', operationId: 'findDataStoreById' },
    {
      method: 'GET',
      path: '/datastores/{datastoreId}/inspect',
      operationId: 'inspectDataStore',
      when: 'include_contents',
    },
  ],
  async run(context, args) {
    const store = await readStore(context, args.datastore_id);
    if (store.project_id) assertProjectAllowed(context.tenant, store.project_id);
    const datastore = {
      ...summary(store),
      ...(store.options ? { options: optionsView(store.options) } : {}),
      endpoints: (store.endpoints ?? []).map((endpoint) =>
        pick(endpoint, ['name', 'protocol', 'host', 'port', 'url']),
      ),
      ...(store.tls_certificate ? { tls_certificate: store.tls_certificate } : {}),
    };
    if (!args.include_contents) return { datastore };
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `${storePath(args.datastore_id)}/inspect`,
      accept: JSON_MEDIA,
    });
    return { datastore, contents: pick(data, ['engine', 'objects', 'truncated', 'elapsed_ms']) };
  },
});

export const listDatastoreEngines = defineTool({
  name: 'list_datastore_engines',
  title: 'List the engines of managed data stores',
  description:
    'For each engine (neo4j, milvus, qdrant, opensearch, ecphoria): whether it can be created now (`available`, else ' +
    '`unavailable_reason`), the EFFECTIVE replication policy of the tenant set by the platform administrator ' +
    '(`min_replicas`, `default_replicas`, `max_replicas`, `max_copies`, `editions`, `scope`: default or tenant) ' +
    'and what the engine supports (`capability`: max replicas, forbidden values such as 2 for opensearch, copies, ' +
    'scale down). ecphoria stays unavailable (`unavailable_reason` naming `graal.datastore.ecphoria.image`, creation ' +
    '501) until the operator of the installation pins its image. Read it before `create_datastore` or `scale_datastore`. The policy itself is set in the console, ' +
    'never by an agent.',
  readOnly: true,
  inputShape: {},
  operations: [{ method: 'GET', path: '/datastore-engines', operationId: 'findDataStoreEngines' }],
  async run(context) {
    const { data } = await context.api.call<unknown[]>({
      method: 'GET',
      path: '/datastore-engines',
      accept: JSON_MEDIA,
    });
    return { engines: (Array.isArray(data) ? data : []).map((engine) => pick(engine, ENGINE_FIELDS)) };
  },
});

export const createDatastore = defineTool({
  name: 'create_datastore',
  title: 'Create a managed data store',
  description:
    'Deploy a managed data store (ADR 0120) on a trusted infrastructure private to the tenant (see ' +
    '`list_infrastructures`), attached to a project that receives its managed connection. `replicas` and ' +
    '`copies` must stay within the effective policy (`list_datastore_engines`): checked here before the call, ' +
    'and by graal-api. Every replica counts in the run quotas (vCPU, memory of `instance_type`). Neo4j: ' +
    '`edition` community (one instance) or enterprise (only with a licence attested by the platform). ' +
    'Ecphoria (agent memory, hybrid search): the vector provider and lexical profile are FIXED at creation; client ' +
    'keys are declared by their SHA-256 fingerprint only (`printf %s "$KEY" | sha256sum`), graal never holds a ' +
    'client secret; `external_clients` opens the client port to pods of other namespaces (labels required). ' +
    'Asynchronous: follow its status with `get_datastore`.',
  readOnly: false,
  inputShape: {
    project_id: id('Project receiving the managed connection of the data store.'),
    name: z.string().min(1).max(255).describe('Name of the data store.'),
    engine: z
      .enum(ENGINES)
      .describe('neo4j (graph), qdrant or milvus (vectors), opensearch or ecphoria (search, agent memory).'),
    infrastructure_id: id(
      'Trusted Kubernetes infrastructure private to the tenant (see `list_infrastructures`).',
    ),
    instance_type: id('Instance type of EACH replica (see `list_instance_types`).'),
    storage_class: z
      .string()
      .regex(/^[a-z0-9]([-a-z0-9.]{0,251}[a-z0-9])?$/u)
      .describe('Storage class of the volumes (Ceph RBD, csi-rbd-sc on the platform).'),
    storage_size: z
      .string()
      .regex(/^[1-9][0-9]{0,5}(Mi|Gi|Ti)$/u)
      .optional()
      .describe('Volume per replica, a Kubernetes quantity (default 10Gi).'),
    replicas: z.number().int().min(1).max(16).optional().describe('Replicas (default: the policy default).'),
    copies: z
      .number()
      .int()
      .min(1)
      .max(16)
      .optional()
      .describe('Default replication factor of the data (default 1).'),
    edition: z.enum(['community', 'enterprise']).optional().describe('Neo4j only (default community).'),
    embedding_provider: z
      .enum(EMBEDDING_PROVIDERS)
      .optional()
      .describe(
        'Ecphoria only, fixed at creation: who computes the vectors (default none: lexical search only).',
      ),
    embedding_model: z.string().max(200).optional().describe('Ecphoria only (not with provider none).'),
    embedding_dimension: z.number().int().min(1).max(8192).optional().describe('Ecphoria only.'),
    embedding_url: z
      .string()
      .max(2048)
      .regex(/^https?:\/\/\S+$/u)
      .optional()
      .describe('Ecphoria only: http(s) address of the provider (ollama, openai_compatible).'),
    lexical_profile: z
      .enum(['default', 'multilingual'])
      .optional()
      .describe('Ecphoria only, fixed at creation (default `default`).'),
    client_keys: z
      .array(
        z.object({
          name: z.string().regex(/^[a-z0-9]([a-z0-9_-]{0,61}[a-z0-9])?$/u),
          role: z.enum(KEY_ROLES),
          sha256: z
            .string()
            .regex(/^[0-9a-f]{64}$/u)
            .describe('SHA-256 of the key, 64 lowercase hex characters. NEVER the key itself.'),
        }),
      )
      .max(20)
      .optional()
      .describe('Ecphoria only: API keys accepted by the store, declared by fingerprint.'),
    external_clients: z
      .array(
        z.object({
          namespace: z.string().regex(/^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$/u),
          pod_labels: z.record(z.string(), z.string()).refine((labels) => Object.keys(labels).length >= 1, {
            message: 'pod_labels must not be empty (an empty selector would open the whole namespace)',
          }),
        }),
      )
      .max(20)
      .optional()
      .describe('Ecphoria only: pods of other namespaces admitted on the client port.'),
    description: z.string().max(2000).optional(),
  },
  operations: [
    {
      method: 'GET',
      path: '/datastore-engines',
      operationId: 'findDataStoreEngines',
      when: 'bornes avant création',
    },
    { method: 'POST', path: '/datastores', operationId: 'createDataStore' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    if (args.edition && args.engine !== 'neo4j') throw new TypeError('`edition` is for neo4j only.');
    const ecphoriaOnly = [
      args.embedding_provider,
      args.embedding_model,
      args.embedding_dimension,
      args.embedding_url,
      args.lexical_profile,
      args.client_keys,
      args.external_clients,
    ];
    if (args.engine !== 'ecphoria' && ecphoriaOnly.some((value) => value !== undefined))
      throw new TypeError(
        'embedding_*, lexical_profile, client_keys and external_clients are for ecphoria only.',
      );
    if ((args.embedding_provider ?? 'none') === 'none' && (args.embedding_model || args.embedding_url))
      throw new TypeError('embedding_model and embedding_url are meaningless with provider none.');
    const policy = await readPolicy(context, args.engine);
    if (!policy?.available)
      throw new TypeError(
        `${args.engine} can not be created on this installation: ${policy?.unavailable_reason ?? 'unknown engine'}.`,
      );
    const edition = args.engine === 'neo4j' ? (args.edition ?? 'community') : undefined;
    if (edition && !(policy.editions ?? []).includes(edition))
      throw new TypeError(
        `neo4j ${edition} is not allowed for this tenant (allowed: ${(policy.editions ?? []).join(', ')}).`,
      );
    const replicas = args.replicas ?? policy.default_replicas ?? 1;
    const copies = args.copies ?? 1;
    checkReplication(policy, edition, replicas, copies);
    const owner = await context.api.principal();
    const { data } = await context.api.call<Store>({
      method: 'POST',
      path: '/datastores',
      contentType: JSON_MEDIA,
      accept: JSON_MEDIA,
      body: {
        name: args.name,
        project_id: args.project_id,
        infrastructure_id: args.infrastructure_id,
        engine: args.engine,
        instance_type: args.instance_type,
        storage_class: args.storage_class,
        storage_size: args.storage_size ?? '10Gi',
        replication: { replicas, copies },
        options:
          args.engine === 'ecphoria'
            ? ecphoriaOptions(args)
            : edition
              ? { engine: args.engine, edition }
              : { engine: args.engine },
        ...(args.description ? { description: args.description } : {}),
        ...(owner ? { owner } : {}),
      },
    });
    const notified = await context.notify({
      icon: 'database',
      subject: `Magasin créé : ${args.name}`,
      body: `Un agent MCP a créé le magasin ${args.engine} « ${args.name} » (${replicas} réplique(s)).`,
      vars: { action: 'create_datastore', datastore_id: data?.id ?? '', engine: args.engine },
      to: await recipientsFor(context.api, args.project_id),
    });
    return {
      datastore: summary(data),
      datastore_id: data?.id ?? null,
      ...notification(notified),
      next: 'get_datastore until status is running; its connection_id is the one a low-code job cites (or binds, for ecphoria, with a connection binding: source = read-only key, destination = write key).',
    };
  },
});

export const scaleDatastore = defineTool({
  name: 'scale_datastore',
  title: 'Scale a managed data store',
  description:
    'Scale UP a managed data store (more replicas, and optionally the default copies), within the effective policy ' +
    '(`list_datastore_engines`); scaling up happens in place and goes through the run quotas. `replicas` below the ' +
    'current count is REFUSED here, before any call: scaling down drains members and deletes their volumes (PVC), ' +
    'so it stays a human gesture in the console or the API. Nothing else of the data store changes.',
  readOnly: false,
  inputShape: {
    datastore_id: id('Data store id (see `list_datastores`).'),
    replicas: z.number().int().min(1).max(16).describe('Target replicas.'),
    copies: z
      .number()
      .int()
      .min(1)
      .max(16)
      .optional()
      .describe('Default replication factor (unchanged if omitted).'),
  },
  operations: [
    {
      method: 'GET',
      path: '/datastores/{datastoreId}',
      operationId: 'findDataStoreById',
      when: 'lecture avant mise à l’échelle (garde de projet, bornes)',
    },
    { method: 'GET', path: '/datastore-engines', operationId: 'findDataStoreEngines', when: 'bornes' },
    { method: 'PATCH', path: '/datastores/{datastoreId}', operationId: 'updateDataStore' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const before = await readStore(context, args.datastore_id);
    if (before.project_id) assertProjectAllowed(context.tenant, before.project_id);
    // Revue de sécurité du 2026-11-14 : la DESCENTE supprime les volumes des membres retirés — jamais par un agent.
    const current = before.replication?.replicas ?? 1;
    if (args.replicas < current)
      throw new TypeError(
        `scale_datastore does not scale down (${current} → ${args.replicas} replicas): scaling down drains ` +
          'members and deletes their volumes (PVC), so it is reserved to the console and the API.',
      );
    const copies = args.copies ?? before.replication?.copies ?? 1;
    const policy = before.engine ? await readPolicy(context, before.engine) : undefined;
    if (policy) checkReplication(policy, before.options?.edition, args.replicas, copies);
    const patch = [
      { op: 'replace', path: '/replication/replicas', value: args.replicas },
      ...(args.copies !== undefined
        ? [{ op: 'replace', path: '/replication/copies', value: args.copies }]
        : []),
    ];
    const { data } = await context.api.call<Store>({
      method: 'PATCH',
      path: storePath(args.datastore_id),
      contentType: JSON_PATCH,
      accept: JSON_MEDIA,
      body: patch,
    });
    const name = data?.name ?? before.name ?? args.datastore_id;
    const notified = await context.notify({
      icon: 'database',
      subject: `Magasin à ${args.replicas} réplique(s) : ${name}`,
      body: `Un agent MCP a porté le magasin « ${name} » de ${before.replication?.replicas ?? '?'} à ${args.replicas} réplique(s).`,
      vars: { action: 'scale_datastore', datastore_id: args.datastore_id, replicas: String(args.replicas) },
      to: await recipientsFor(context.api, before.project_id),
    });
    return {
      datastore: summary(data),
      previous_replicas: before.replication?.replicas ?? null,
      ...notification(notified),
      next: 'get_datastore to follow its status.',
    };
  },
});

/** Lit le magasin (garde de projet), demande la bascule, notifie : `start` et `stop` ne diffèrent que du sens. */
async function toggleDatastore(context: ToolContext, datastoreId: string, action: 'start' | 'stop') {
  const before = await readStore(context, datastoreId);
  if (before.project_id) assertProjectAllowed(context.tenant, before.project_id);
  // 202 : la plateforme remet toutes les répliques (start) ou zéro (stop) ; l'état se lit ensuite.
  await context.api.call<unknown>({
    method: 'POST',
    path: `${storePath(datastoreId)}/${action}`,
    accept: '*/*',
  });
  const name = before.name ?? datastoreId;
  const notified = await context.notify({
    icon: action === 'start' ? 'play' : 'pause',
    subject: `Magasin ${action === 'start' ? 'démarré' : 'arrêté'} : ${name}`,
    body:
      action === 'start'
        ? `Un agent MCP a démarré le magasin « ${name} ».`
        : `Un agent MCP a arrêté le magasin « ${name} » ; ses volumes sont gardés.`,
    vars: { action: `${action}_datastore`, datastore_id: datastoreId, engine: before.engine ?? '' },
    to: await recipientsFor(context.api, before.project_id),
  });
  return {
    datastore: pick(before, ['id', 'name', 'engine', 'project_id']),
    datastore_id: datastoreId,
    accepted: true,
    previous_status: before.status ?? null,
    ...notification(notified),
    next: 'get_datastore to follow its status.',
  };
}

const TOGGLE_OPERATIONS = (action: 'start' | 'stop') =>
  [
    {
      method: 'GET',
      path: '/datastores/{datastoreId}',
      operationId: 'findDataStoreById',
      when: 'lecture avant bascule (garde de projet)',
    },
    {
      method: 'POST',
      path: `/datastores/{datastoreId}/${action}`,
      operationId: action === 'start' ? 'startDataStore' : 'stopDataStore',
    },
    ...NOTIFY_OPERATIONS,
  ] as const;

export const startDatastore = defineTool({
  name: 'start_datastore',
  title: 'Start a stopped data store',
  description:
    'Start a stopped managed data store again: all its replicas come back on their volumes, and it counts again ' +
    'in the run quotas. Asynchronous — follow it with `get_datastore`. Requires /datastore/edit.',
  readOnly: false,
  idempotent: true,
  inputShape: { datastore_id: id('Data store id (see `list_datastores`).') },
  operations: [...TOGGLE_OPERATIONS('start')],
  run: (context, args) => toggleDatastore(context, args.datastore_id, 'start'),
});

export const stopDatastore = defineTool({
  name: 'stop_datastore',
  title: 'Stop a data store (volumes kept)',
  description:
    'Stop a managed data store (zero replica) to free its resources and its quota. Its volumes are KEPT and ' +
    '`start_datastore` brings it back: nothing is deleted (deleting a data store is done in the console). ' +
    'Requires /datastore/edit.',
  readOnly: false,
  idempotent: true,
  inputShape: { datastore_id: id('Data store id (see `list_datastores`).') },
  operations: [...TOGGLE_OPERATIONS('stop')],
  run: (context, args) => toggleDatastore(context, args.datastore_id, 'stop'),
});

export const datastoreReadTools = [listDatastores, getDatastore, listDatastoreEngines];
export const datastoreWriteTools = [createDatastore, scaleDatastore, startDatastore, stopDatastore];

/** Les noms des sept outils, éprouvés par `test/tools-datastores.test.ts`. */
export const DATASTORE_TOOL_NAMES: string[] = [...datastoreReadTools, ...datastoreWriteTools].map(
  (tool) => tool.name,
);

export type { Engine as DatastoreEngine };
