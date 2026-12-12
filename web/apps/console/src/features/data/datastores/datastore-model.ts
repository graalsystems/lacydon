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
 * Magasins GÉRÉS (ADR 0120) — logique pure, testée par `datastore-model.test.ts`.
 *
 * Les bornes de la réplication viennent de DEUX sources que `GET /datastore-engines` rend ensemble :
 *   - la POLITIQUE effective du locataire (posée par l'administrateur de la plateforme, décision D4) :
 *     `min_replicas`, `max_replicas`, `default_replicas`, `max_copies`, `editions`, `enabled` ;
 *   - la CAPACITÉ du moteur (`capability`) : réplicas au plus, valeurs interdites (OpenSearch et Neo4j
 *     Enterprise : 2, pas de quorum), copies ou non, copies au plus.
 * La console borne le choix par les deux (`DataStorePolicies.validateRequest` du backend reste le juge, 400
 * `DATASTORE_INVALID` qui nomme le champ). Neo4j : la capacité rendue est celle de TOUTES les éditions
 * (Enterprise) ; Community n'a qu'une réplique et aucune copie (`DataStoreEngines.capability`), la console
 * l'applique selon l'édition choisie.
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

/** L'édition d'un magasin Neo4j (Community par défaut, comme le serveur) ; `undefined` pour les autres. */
export const editionOf = (store: ContractDataStore | undefined): Neo4jEdition | undefined =>
  store?.engine === 'neo4j' ? (store.options?.edition ?? 'community') : undefined;

export type ReplicationBounds = {
  min: number;
  max: number;
  /** Le défaut de la politique, ramené dans les bornes et hors des valeurs interdites. */
  preferred: number;
  forbidden: number[];
  /** Le moteur (ou l'édition) réplique-t-il ses données ? Sinon `copies` vaut 1. */
  copies: boolean;
  maxCopies: number;
  editions: Neo4jEdition[];
};

const positive = (value: number | undefined, fallback: number) =>
  typeof value === 'number' && Number.isInteger(value) && value >= 1 ? value : fallback;

/** Ce que permet l'édition Neo4j choisie (`DataStoreEngines.capability(engine, edition)` du backend). */
function editionCapability(engine: string | undefined, edition: Neo4jEdition | undefined) {
  if (engine !== 'neo4j' || edition !== 'community') return undefined;
  return { max: 1, copies: false, maxCopies: 1, forbidden: [] as number[] };
}

/** Les bornes EFFECTIVES de la réplication d'un moteur pour ce locataire (politique ∩ capacité). */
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

/** Les nombres de réplicas proposés : de `min` à `max`, sans les valeurs interdites. */
export const allowedReplicas = (bounds: ReplicationBounds): number[] =>
  range(bounds.min, bounds.max).filter((value) => !bounds.forbidden.includes(value));

/** Les nombres de copies proposés pour un nombre de réplicas : de 1 à `min(maxCopies, replicas)`. */
export const allowedCopies = (bounds: ReplicationBounds, replicas: number): number[] =>
  range(1, bounds.copies ? Math.min(bounds.maxCopies, replicas) : 1);

export type ReplicationIssue = { field: 'replicas' | 'copies'; key: ReplicationIssueKey; value: number };
export type ReplicationIssueKey =
  'replicasRange' | 'replicasForbidden' | 'copiesRange' | 'copiesAboveReplicas';

/** Les mêmes refus que le serveur (`validateRequest`), avant l'aller-retour. */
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

/** Un moteur qu'on peut choisir maintenant : activé par la politique ET servi par l'installation. */
export const isSelectable = (engine: ContractDataStoreEngine | undefined): boolean =>
  engine?.available === true && engine.enabled !== false;

/** Le motif d'indisponibilité d'un moteur, rangé : désactivé par la plateforme, ou pas encore servi. */
export function unavailability(
  engine: ContractDataStoreEngine | undefined,
): 'disabled' | 'notImplemented' | 'imageNotPinned' | 'other' | undefined {
  if (!engine || isSelectable(engine)) return undefined;
  if (engine.enabled === false || engine.unavailable_reason === 'disabled by the platform') return 'disabled';
  if (engine.unavailable_reason === 'engine not implemented yet') return 'notImplemented';
  // Image du moteur absente, mal formée ou hors des registres admis (`graal.datastore.<engine>.image …`) :
  // la création répond 501 tant que l'opérateur n'a pas épinglé l'image (état par défaut d'Ecphoria).
  if (/^graal\.datastore\.[a-z0-9-]+\.image\b/u.test(engine.unavailable_reason ?? ''))
    return 'imageNotPinned';
  return 'other';
}

/**
 * Le poids d'un magasin : chaque réplique compte un type d'instance dans `runs.cpu.max` / `runs.memory.max`
 * (ADR 0120 §3, quotas), et son volume. `undefined` quand le type d'instance n'est pas connu du catalogue.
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

/** « 2 vCPU · 8 Go » d'un poids ; vide quand rien n'est connu. */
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

/** Démarrer n'a de sens qu'arrêté (ou en échec, inconnu) ; arrêter, qu'en service, dégradé ou en démarrage. */
export const canStart = (status: string | undefined) =>
  ['stopped', 'failed', 'unknown', ''].includes(status ?? '');
export const canStop = (status: string | undefined) => status !== 'stopped';

/** Champ du formulaire → paramètre que nomme le serveur (`DATASTORE_INVALID`, `MISSING_PARAMETER`…). */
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
 * Le champ que nomme un refus du serveur (`DATASTORE_INVALID` « replication.replicas must be… »), ou
 * `undefined`. `instanceField` : le champ « type d'instance » visible (il dépend de l'infrastructure).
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

/** Le PEM d'un certificat : sa première et sa dernière ligne utiles, pour un aperçu sans tout dérouler. */
export const certificateLines = (pem: string | undefined): number =>
  (pem ?? '').split('\n').filter((line) => line.trim() !== '').length;
