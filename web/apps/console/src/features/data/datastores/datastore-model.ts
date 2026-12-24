// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import { formatBytes, formatCpus, parseDataSize, type InstanceTypeSize } from '@/lib/instance-type-format';
import {
  DATASTORE_STATUSES,
  isDataStoreEngine,
  type ContractDataStore,
  type ContractDataStoreEngine,
  type DataStoreEngineId,
  type DataStoreFamily,
  type DataStoreStatus,
  type Neo4jEdition,
} from './datastore-api';

/**
 * MANAGED stores (ADR 0120) — pure logic, tested by `datastore-model.test.ts`.
 *
 * The replication bounds come from TWO sources that `GET /datastore-engines` returns together:
 *   - the tenant's effective POLICY (set by the platform administrator, decision D4):
 *     `min_replicas`, `max_replicas`, `default_replicas`, `max_copies`, `editions`, `enabled`;
 *   - the engine's CAPABILITY (`capability`): maximum replicas, forbidden values (OpenSearch and Neo4j
 *     Enterprise: 2, no quorum), copies or not, maximum copies.
 * The console bounds the choice by both (the backend's `DataStorePolicies.validateRequest` remains the judge, 400
 * `DATASTORE_INVALID` naming the field). Neo4j: the capability returned is that of ALL editions
 * (Enterprise); Community has only one replica and no copy (`DataStoreEngines.capability`), the console
 * applies it according to the chosen edition.
 */

export const FAMILY_OF: Record<DataStoreEngineId, DataStoreFamily> = {
  neo4j: 'graph',
  milvus: 'vector',
  qdrant: 'vector',
  opensearch: 'search',
  ecphoria: 'search',
};

export const datastoreStatus = (value: string | undefined): DataStoreStatus =>
  DATASTORE_STATUSES.find((status) => status === value?.toLowerCase()) ?? 'unknown';

export const datastoreFamily = (store: ContractDataStore | undefined): DataStoreFamily | 'unknown' => {
  if (store?.family === 'graph' || store?.family === 'vector' || store?.family === 'search')
    return store.family;
  return isDataStoreEngine(store?.engine) ? FAMILY_OF[store.engine] : 'unknown';
};

/** The edition of a Neo4j store (Community by default, like the server); `undefined` for the others. */
export const editionOf = (store: ContractDataStore | undefined): Neo4jEdition | undefined =>
  store?.engine === 'neo4j' ? (store.options?.edition ?? 'community') : undefined;

export type ReplicationBounds = {
  min: number;
  max: number;
  /** The policy default, brought within the bounds and outside the forbidden values. */
  preferred: number;
  forbidden: number[];
  /** Does the engine (or edition) replicate its data? Otherwise `copies` is 1. */
  copies: boolean;
  maxCopies: number;
  editions: Neo4jEdition[];
};

const positive = (value: number | undefined, fallback: number) =>
  typeof value === 'number' && Number.isInteger(value) && value >= 1 ? value : fallback;

/** What the chosen Neo4j edition allows (backend `DataStoreEngines.capability(engine, edition)`). */
function editionCapability(engine: string | undefined, edition: Neo4jEdition | undefined) {
  if (engine !== 'neo4j' || edition !== 'community') return undefined;
  return { max: 1, copies: false, maxCopies: 1, forbidden: [] as number[] };
}

/** The EFFECTIVE replication bounds of an engine for this tenant (policy ∩ capability). */
export function replicationBounds(
  engine: ContractDataStoreEngine | undefined,
  edition?: Neo4jEdition,
): ReplicationBounds {
  const capability = engine?.capability ?? {};
  const narrowed = editionCapability(engine?.engine, edition);
  const capMax = narrowed?.max ?? positive(capability.max_replicas, 1);
  const min = positive(engine?.min_replicas, 1);
  const max = Math.max(min, Math.min(positive(engine?.max_replicas, min), capMax));
  const forbidden = (narrowed?.forbidden ?? capability.forbidden_replicas ?? []).filter(
    (value) => value >= min && value <= max,
  );
  const allowed = range(min, max).filter((value) => !forbidden.includes(value));
  const wanted = positive(engine?.default_replicas, min);
  const preferred = allowed.includes(wanted) ? wanted : (allowed[0] ?? min);
  const copies = narrowed ? narrowed.copies : capability.copies === true;
  const maxCopies = copies
    ? Math.max(1, Math.min(positive(engine?.max_copies, 1), positive(capability.max_copies, 1)))
    : 1;
  const editions = (engine?.editions ?? []).filter(
    (value): value is Neo4jEdition => value === 'community' || value === 'enterprise',
  );
  return { min, max, preferred, forbidden, copies, maxCopies, editions };
}

export const range = (from: number, to: number): number[] =>
  to < from ? [] : Array.from({ length: to - from + 1 }, (_, index) => from + index);

/** The replica counts offered: from `min` to `max`, without the forbidden values. */
export const allowedReplicas = (bounds: ReplicationBounds): number[] =>
  range(bounds.min, bounds.max).filter((value) => !bounds.forbidden.includes(value));

/** The copy counts offered for a number of replicas: from 1 to `min(maxCopies, replicas)`. */
export const allowedCopies = (bounds: ReplicationBounds, replicas: number): number[] =>
  range(1, bounds.copies ? Math.min(bounds.maxCopies, replicas) : 1);

export type ReplicationIssue = { field: 'replicas' | 'copies'; key: ReplicationIssueKey; value: number };
export type ReplicationIssueKey =
  'replicasRange' | 'replicasForbidden' | 'copiesRange' | 'copiesAboveReplicas';

/** The same refusals as the server (`validateRequest`), before the round trip. */
export function replicationIssues(
  bounds: ReplicationBounds,
  replicas: number,
  copies: number,
): ReplicationIssue[] {
  const issues: ReplicationIssue[] = [];
  if (!Number.isInteger(replicas) || replicas < bounds.min || replicas > bounds.max)
    issues.push({ field: 'replicas', key: 'replicasRange', value: replicas });
  else if (bounds.forbidden.includes(replicas))
    issues.push({ field: 'replicas', key: 'replicasForbidden', value: replicas });
  if (!Number.isInteger(copies) || copies < 1 || copies > bounds.maxCopies)
    issues.push({ field: 'copies', key: 'copiesRange', value: copies });
  else if (copies > replicas) issues.push({ field: 'copies', key: 'copiesAboveReplicas', value: copies });
  return issues;
}

/** An engine that can be chosen now: enabled by the policy AND served by the installation. */
export const isSelectable = (engine: ContractDataStoreEngine | undefined): boolean =>
  engine?.available === true && engine.enabled !== false;

/** The reason an engine is unavailable, sorted: disabled by the platform, or not yet served. */
export function unavailability(
  engine: ContractDataStoreEngine | undefined,
): 'disabled' | 'notImplemented' | 'imageNotPinned' | 'other' | undefined {
  if (!engine || isSelectable(engine)) return undefined;
  if (engine.enabled === false || engine.unavailable_reason === 'disabled by the platform') return 'disabled';
  if (engine.unavailable_reason === 'engine not implemented yet') return 'notImplemented';
  // Engine image missing, malformed or outside the allowed registries (`graal.datastore.<engine>.image …`):
  // creation answers 501 until the operator has pinned the image (Ecphoria's default state).
  if (/^graal\.datastore\.[a-z0-9-]+\.image\b/u.test(engine.unavailable_reason ?? ''))
    return 'imageNotPinned';
  return 'other';
}

/**
 * The weight of a store: each replica counts one instance type in `runs.cpu.max` / `runs.memory.max`
 * (ADR 0120 §3, quotas), and its volume. `undefined` when the instance type is unknown to the catalog.
 */
export type Footprint = {
  replicas: number;
  perReplica: { cpus?: number; memory?: number };
  total: { cpus?: number; memory?: number; storage?: number };
};

export function footprint(
  instanceType: InstanceTypeSize | undefined,
  replicas: number,
  storageSize: string | undefined,
): Footprint {
  const memory = parseDataSize(instanceType?.memory);
  const storage = parseDataSize(storageSize);
  const cpus = instanceType?.cpus;
  return {
    replicas,
    perReplica: {
      ...(typeof cpus === 'number' ? { cpus } : {}),
      ...(memory !== undefined ? { memory } : {}),
    },
    total: {
      ...(typeof cpus === 'number' ? { cpus: cpus * replicas } : {}),
      ...(memory !== undefined ? { memory: memory * replicas } : {}),
      ...(storage !== undefined ? { storage: storage * replicas } : {}),
    },
  };
}

/** "2 vCPU · 8 GB" of a weight; empty when nothing is known. */
export function formatResources(
  resources: { cpus?: number; memory?: number; storage?: number },
  locale: string,
): string {
  return [
    resources.cpus !== undefined ? formatCpus(resources.cpus, locale) : undefined,
    resources.memory !== undefined ? formatBytes(resources.memory, locale) : undefined,
  ]
    .filter(Boolean)
    .join(' · ');
}

/** Start only makes sense when stopped (or failed, unknown); stop, only when running, degraded or starting. */
export const canStart = (status: string | undefined) =>
  ['stopped', 'failed', 'unknown', ''].includes(status ?? '');
export const canStop = (status: string | undefined) => status !== 'stopped';

/** Form field → parameter the server names (`DATASTORE_INVALID`, `MISSING_PARAMETER`…). */
const FIELD_OF_PARAMETER: Record<string, string> = {
  'replication.replicas': 'replicas',
  'replication.copies': 'copies',
  'options.edition': 'edition',
  'options.embedding.provider': 'ecEmbeddingProvider',
  'options.embedding.model': 'ecEmbeddingModel',
  'options.embedding.dimension': 'ecEmbeddingDimension',
  'options.embedding.url': 'ecEmbeddingUrl',
  'options.embedding': 'ecEmbeddingProvider',
  'options.lexical_profile': 'ecLexicalProfile',
  'options.client_keys': 'ecClientKeys',
  'options.external_clients': 'ecExternalClients',
  infrastructure_id: 'infrastructure',
  storage_size: 'storageSize',
  storage_class: 'storageClass',
  name: 'name',
  project_id: 'project',
};

const bodyText = (error: ApiError) => {
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
    message?: unknown;
    reason?: unknown;
  };
  return [body.reason, body.message].filter((value): value is string => typeof value === 'string').join(' ');
};

/**
 * The field named by a server refusal (`DATASTORE_INVALID` "replication.replicas must be…"), or
 * `undefined`. `instanceField`: the visible "instance type" field (it depends on the infrastructure).
 */
export function serverField(error: ApiError, instanceField: string): string | undefined {
  const text = bodyText(error);
  const parameter =
    /\b(replication\.replicas|replication\.copies|options\.edition|options\.embedding(?:\.(?:provider|model|dimension|url))?|options\.lexical_profile|options\.client_keys|options\.external_clients|infrastructure_id|instance_type|storage_size|storage_class|project_id|name)\b/u.exec(
      text,
    )?.[1];
  if (!parameter) return undefined;
  return parameter === 'instance_type' ? instanceField : FIELD_OF_PARAMETER[parameter];
}

export const serverDetail = bodyText;

/** The PEM of a certificate: its first and last useful lines, for a preview without unrolling everything. */
export const certificateLines = (pem: string | undefined): number =>
  (pem ?? '').split('\n').filter((line) => line.trim() !== '').length;
