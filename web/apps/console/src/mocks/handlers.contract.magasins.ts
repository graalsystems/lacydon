// SPDX-License-Identifier: Apache-2.0
import { denyPlatformAdmin, pinEcphoriaImage, seedTenantPolicy } from './datastore-handlers';

/**
 * Cas du test de contrat des magasins GÉRÉS non SQL (ADR 0120, 2026-11-14) : `/datastores` (liste, création,
 * détail, PATCH de mise à l'échelle, suppression avec ou sans volumes, start/stop, journal, contenu) et la
 * politique des moteurs (`/datastore-engines`, défaut et surcharge par locataire, attestation Neo4j Enterprise).
 * Chaque réponse ET chaque corps de requête sont validés contre `merged.yaml` par `handlers.contract.test.ts`.
 */
export type DatastoreCase = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  tenant?: string;
  accept?: string;
  setup?: () => void;
  status: number;
};

const TENANT = 'graal-admin';
const QDRANT = 'ds_qdrant_docs';
const NEO4J = 'ds_neo4j_reseau';
const ECPHORIA = 'ds_ecphoria_corpus';
const JSON_MEDIA = 'application/json';
const PATCH_MEDIA = 'application/json-patch+json';

const qdrant = (
  replication: Record<string, number> = { replicas: 3, copies: 2 },
  extra: Record<string, unknown> = {},
) => ({
  name: 'vecteurs-faq',
  project_id: 'prj_meteo',
  infrastructure_id: 'inf_entrepots_prives',
  engine: 'qdrant',
  instance_type: 'Standard_General_D4_v1',
  storage_size: '10Gi',
  storage_class: 'csi-rbd-sc',
  replication,
  options: { engine: 'qdrant' },
  ...extra,
});

/** Une empreinte factice (64 hexadécimaux) : jamais un secret. */
const FINGERPRINT = 'cd'.repeat(32);
const ecphoria = (options: Record<string, unknown> = {}) =>
  qdrant(
    { replicas: 3, copies: 1 },
    { name: 'memoire-faq', engine: 'ecphoria', options: { engine: 'ecphoria', ...options } },
  );

const policy = (extra: Record<string, unknown> = {}) => ({
  enabled: true,
  min_replicas: 1,
  max_replicas: 5,
  default_replicas: 3,
  max_copies: 3,
  ...extra,
});

export function datastoreCases(): DatastoreCase[] {
  return [
    { name: 'M magasins', method: 'GET', path: '/datastores', query: 'page=0&size=20', status: 200 },
    { name: 'M magasin', method: 'GET', path: `/datastores/${QDRANT}`, status: 200 },
    { name: 'M magasin inconnu → 404', method: 'GET', path: '/datastores/ds_inconnu', status: 404 },
    {
      name: 'M créer un Qdrant à 3 pairs, 2 copies',
      method: 'POST',
      path: '/datastores',
      body: qdrant(),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 201,
    },
    {
      name: 'M Qdrant à 9 pairs (politique 1..5) → 400 DATASTORE_INVALID',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 9, copies: 1 }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'M OpenSearch à 2 nœuds (pas de quorum) → 400',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 2, copies: 1 }, { engine: 'opensearch', options: { engine: 'opensearch' } }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'M copies au-dessus des réplicas → 400',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 1, copies: 2 }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'M Milvus (moteur pas encore servi) → 501',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 1, copies: 1 }, { engine: 'milvus', options: { engine: 'milvus' } }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 501,
    },
    {
      name: 'M Neo4j Enterprise sans licence attestée → 501',
      method: 'POST',
      path: '/datastores',
      body: qdrant(
        { replicas: 1, copies: 1 },
        { engine: 'neo4j', options: { engine: 'neo4j', edition: 'enterprise' } },
      ),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 501,
    },
    {
      name: 'M magasin sur une infrastructure partagée → 400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 1, copies: 1 }, { infrastructure_id: 'inf_graal_run' }),
      contentType: JSON_MEDIA,
      status: 400,
    },
    {
      name: 'M monter un Qdrant à 4 pairs',
      method: 'PATCH',
      path: `/datastores/${QDRANT}`,
      body: [{ op: 'replace', path: '/replication/replicas', value: 4 }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 200,
    },
    {
      name: 'M descendre un Qdrant → 501 datastore.scale-down',
      method: 'PATCH',
      path: `/datastores/${QDRANT}`,
      body: [{ op: 'replace', path: '/replication/replicas', value: 1 }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 501,
    },
    {
      name: 'M changer le type d’instance → 400',
      method: 'PATCH',
      path: `/datastores/${QDRANT}`,
      body: [{ op: 'replace', path: '/instance_type', value: 'Standard_Memory_E8_v1' }],
      contentType: PATCH_MEDIA,
      status: 400,
    },
    {
      name: 'M modifier un magasin inconnu → 404',
      method: 'PATCH',
      path: '/datastores/ds_inconnu',
      body: [{ op: 'replace', path: '/name', value: 'x' }],
      contentType: PATCH_MEDIA,
      status: 404,
    },
    {
      name: 'M créer un Ecphoria (image épinglée) avec clé par empreinte et client externe',
      method: 'POST',
      path: '/datastores',
      body: ecphoria({
        embedding: {
          provider: 'ollama',
          model: 'nomic-embed-text',
          dimension: 768,
          url: 'http://ollama.ia.svc:11434',
        },
        lexical_profile: 'multilingual',
        client_keys: [{ name: 'assistant', role: 'reader', sha256: FINGERPRINT }],
        external_clients: [{ namespace: 'assistant', pod_labels: { app: 'assistant-docs' } }],
      }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      setup: pinEcphoriaImage,
      status: 201,
    },
    {
      name: 'M créer un Ecphoria, image non épinglée → 501 datastore.ecphoria',
      method: 'POST',
      path: '/datastores',
      body: ecphoria(),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 501,
    },
    {
      name: 'M Ecphoria : empreinte qui n’est pas un SHA-256 → 400 DATASTORE_INVALID',
      method: 'POST',
      path: '/datastores',
      body: ecphoria({ client_keys: [{ name: 'assistant', role: 'reader', sha256: 'secret-en-clair' }] }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      setup: pinEcphoriaImage,
      status: 400,
    },
    {
      name: 'M Ecphoria : ajouter une clé et un client par PATCH',
      method: 'PATCH',
      path: `/datastores/${ECPHORIA}`,
      body: [
        {
          op: 'replace',
          path: '/options/client_keys',
          value: [
            { name: 'assistant-docs', role: 'reader', sha256: 'ab'.repeat(32) },
            { name: 'ingestion', role: 'writer', sha256: FINGERPRINT },
          ],
        },
        {
          op: 'replace',
          path: '/options/external_clients',
          value: [{ namespace: 'ingestion', pod_labels: { job: 'corpus' } }],
        },
      ],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 200,
    },
    {
      name: 'M Ecphoria : un PATCH identique ne change rien',
      method: 'PATCH',
      path: `/datastores/${ECPHORIA}`,
      body: [{ op: 'replace', path: '/options/lexical_profile', value: 'multilingual' }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 200,
    },
    {
      name: 'M Ecphoria : changer le fournisseur de vecteurs → 400 DATASTORE_OPTIONS_IMMUTABLE',
      method: 'PATCH',
      path: `/datastores/${ECPHORIA}`,
      body: [{ op: 'replace', path: '/options/embedding/provider', value: 'none' }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'M Ecphoria : changer le profil lexical → 400 DATASTORE_OPTIONS_IMMUTABLE',
      method: 'PATCH',
      path: `/datastores/${ECPHORIA}`,
      body: [{ op: 'replace', path: '/options/lexical_profile', value: 'default' }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    { name: 'M démarrer un magasin', method: 'POST', path: `/datastores/${NEO4J}/start`, status: 202 },
    { name: 'M arrêter un magasin', method: 'POST', path: `/datastores/${QDRANT}/stop`, status: 202 },
    {
      name: 'M arrêter un magasin inconnu → 404',
      method: 'POST',
      path: '/datastores/ds_inconnu/stop',
      status: 404,
    },
    { name: 'M journal d’un magasin', method: 'GET', path: `/datastores/${QDRANT}/logs`, status: 200 },
    { name: 'M contenu d’un magasin', method: 'GET', path: `/datastores/${QDRANT}/inspect`, status: 200 },
    {
      name: 'M contenu d’un magasin arrêté → 400',
      method: 'GET',
      path: `/datastores/${NEO4J}/inspect`,
      status: 400,
    },
    {
      name: 'M supprimer un magasin en gardant ses volumes',
      method: 'DELETE',
      path: `/datastores/${NEO4J}`,
      status: 202,
    },
    {
      name: 'M supprimer un magasin et ses volumes',
      method: 'DELETE',
      path: `/datastores/${QDRANT}`,
      query: 'purge=true',
      status: 202,
    },
    {
      name: 'M supprimer un magasin inconnu → 404',
      method: 'DELETE',
      path: '/datastores/ds_inconnu',
      status: 404,
    },

    // ── Politique des moteurs ────────────────────────────────────────────────
    {
      name: 'M moteurs (politique effective)',
      method: 'GET',
      path: '/datastore-engines',
      tenant: TENANT,
      status: 200,
    },
    {
      name: 'M politique par défaut de Qdrant',
      method: 'PUT',
      path: '/datastore-engines/qdrant',
      body: policy(),
      contentType: JSON_MEDIA,
      status: 200,
    },
    {
      name: 'M défaut au-delà de la capacité → 400',
      method: 'PUT',
      path: '/datastore-engines/qdrant',
      body: policy({ max_replicas: 12 }),
      contentType: JSON_MEDIA,
      status: 400,
    },
    {
      name: 'M défaut par un non-administrateur de la plateforme → 403',
      method: 'PUT',
      path: '/datastore-engines/qdrant',
      body: policy(),
      contentType: JSON_MEDIA,
      setup: denyPlatformAdmin,
      status: 403,
    },
    {
      name: 'M surcharge Neo4j Enterprise attestée pour un locataire',
      method: 'PUT',
      path: `/tenants/${TENANT}/datastore-engines/neo4j`,
      body: policy({
        max_replicas: 5,
        default_replicas: 3,
        editions: ['community', 'enterprise'],
        licence_reference: 'NEO4J-ENT-2026-0042',
      }),
      contentType: JSON_MEDIA,
      status: 200,
    },
    {
      name: 'M Enterprise sans licence → 400',
      method: 'PUT',
      path: `/tenants/${TENANT}/datastore-engines/neo4j`,
      body: policy({ editions: ['enterprise'] }),
      contentType: JSON_MEDIA,
      status: 400,
    },
    {
      name: 'M surcharge d’un locataire inconnu → 404',
      method: 'PUT',
      path: '/tenants/inconnu/datastore-engines/qdrant',
      body: policy(),
      contentType: JSON_MEDIA,
      status: 404,
    },
    {
      name: 'M retirer la surcharge d’un locataire',
      method: 'DELETE',
      path: `/tenants/${TENANT}/datastore-engines/qdrant`,
      setup: () => seedTenantPolicy(TENANT, 'qdrant'),
      status: 204,
    },
    {
      name: 'M retirer une surcharge absente → 404',
      method: 'DELETE',
      path: `/tenants/${TENANT}/datastore-engines/qdrant`,
      status: 404,
    },
  ];
}

/** Écarts DU CONTRAT (le mock suit le backend), même règle que `CONTRACT_DEFECTS`. Vide. */
export const DATASTORE_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {};
