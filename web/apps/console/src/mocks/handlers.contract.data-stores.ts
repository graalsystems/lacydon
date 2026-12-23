// SPDX-License-Identifier: Apache-2.0
import { denyPlatformAdmin, pinEcphoriaImage, seedTenantPolicy } from './datastore-handlers';

/**
 * Contract test cases of MANAGED non-SQL stores (ADR 0120, 2026-11-14): `/datastores` (list, creation,
 * detail, scaling PATCH, deletion with or without volumes, start/stop, log, contents) and the
 * engine policy (`/datastore-engines`, default and per-tenant override, Neo4j Enterprise attestation).
 * Each response AND each request body is validated against `merged.yaml` by `handlers.contract.test.ts`.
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
  name: 'faq-vectors',
  project_id: 'prj_meteo',
  infrastructure_id: 'inf_private_warehouses',
  engine: 'qdrant',
  instance_type: 'Standard_General_D4_v1',
  storage_size: '10Gi',
  storage_class: 'csi-rbd-sc',
  replication,
  options: { engine: 'qdrant' },
  ...extra,
});

/** A dummy fingerprint (64 hex digits): never a secret. */
const FINGERPRINT = 'cd'.repeat(32);
const ecphoria = (options: Record<string, unknown> = {}) =>
  qdrant(
    { replicas: 3, copies: 1 },
    { name: 'faq-memory', engine: 'ecphoria', options: { engine: 'ecphoria', ...options } },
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
    { name: 'M stores', method: 'GET', path: '/datastores', query: 'page=0&size=20', status: 200 },
    { name: 'M store', method: 'GET', path: `/datastores/${QDRANT}`, status: 200 },
    { name: 'M unknown data store → 404', method: 'GET', path: '/datastores/ds_unknown', status: 404 },
    {
      name: 'M create a Qdrant with 3 peers, 2 copies',
      method: 'POST',
      path: '/datastores',
      body: qdrant(),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 201,
    },
    {
      name: 'M Qdrant with 9 peers (policy 1..5) → 400 DATASTORE_INVALID',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 9, copies: 1 }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'M OpenSearch with 2 nodes (no quorum) → 400',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 2, copies: 1 }, { engine: 'opensearch', options: { engine: 'opensearch' } }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'M more copies than replicas → 400',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 1, copies: 2 }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'M Milvus (engine not served yet) → 501',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 1, copies: 1 }, { engine: 'milvus', options: { engine: 'milvus' } }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 501,
    },
    {
      name: 'M Neo4j Enterprise without an attested license → 501',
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
      name: 'M data store on a shared infrastructure → 400 INFRASTRUCTURE_WORKLOAD_UNSUPPORTED',
      method: 'POST',
      path: '/datastores',
      body: qdrant({ replicas: 1, copies: 1 }, { infrastructure_id: 'inf_graal_run' }),
      contentType: JSON_MEDIA,
      status: 400,
    },
    {
      name: 'M scale a Qdrant up to 4 peers',
      method: 'PATCH',
      path: `/datastores/${QDRANT}`,
      body: [{ op: 'replace', path: '/replication/replicas', value: 4 }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 200,
    },
    {
      name: 'M scale down a Qdrant → 501 datastore.scale-down',
      method: 'PATCH',
      path: `/datastores/${QDRANT}`,
      body: [{ op: 'replace', path: '/replication/replicas', value: 1 }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 501,
    },
    {
      name: 'M change the instance type → 400',
      method: 'PATCH',
      path: `/datastores/${QDRANT}`,
      body: [{ op: 'replace', path: '/instance_type', value: 'Standard_Memory_E8_v1' }],
      contentType: PATCH_MEDIA,
      status: 400,
    },
    {
      name: 'M edit an unknown data store → 404',
      method: 'PATCH',
      path: '/datastores/ds_unknown',
      body: [{ op: 'replace', path: '/name', value: 'x' }],
      contentType: PATCH_MEDIA,
      status: 404,
    },
    {
      name: 'M create an Ecphoria (pinned image) with a key by digest and an external client',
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
      name: 'M create an Ecphoria, unpinned image → 501 datastore.ecphoria',
      method: 'POST',
      path: '/datastores',
      body: ecphoria(),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      status: 501,
    },
    {
      name: 'M Ecphoria: digest that is not a SHA-256 → 400 DATASTORE_INVALID',
      method: 'POST',
      path: '/datastores',
      body: ecphoria({ client_keys: [{ name: 'assistant', role: 'reader', sha256: 'clear-text-secret' }] }),
      contentType: JSON_MEDIA,
      tenant: TENANT,
      setup: pinEcphoriaImage,
      status: 400,
    },
    {
      name: 'M Ecphoria: add a key and a client by PATCH',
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
      name: 'M Ecphoria: an identical PATCH changes nothing',
      method: 'PATCH',
      path: `/datastores/${ECPHORIA}`,
      body: [{ op: 'replace', path: '/options/lexical_profile', value: 'multilingual' }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 200,
    },
    {
      name: 'M Ecphoria: change the vector provider → 400 DATASTORE_OPTIONS_IMMUTABLE',
      method: 'PATCH',
      path: `/datastores/${ECPHORIA}`,
      body: [{ op: 'replace', path: '/options/embedding/provider', value: 'none' }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    {
      name: 'M Ecphoria: change the lexical profile → 400 DATASTORE_OPTIONS_IMMUTABLE',
      method: 'PATCH',
      path: `/datastores/${ECPHORIA}`,
      body: [{ op: 'replace', path: '/options/lexical_profile', value: 'default' }],
      contentType: PATCH_MEDIA,
      tenant: TENANT,
      status: 400,
    },
    { name: 'M start a data store', method: 'POST', path: `/datastores/${NEO4J}/start`, status: 202 },
    { name: 'M stop a data store', method: 'POST', path: `/datastores/${QDRANT}/stop`, status: 202 },
    {
      name: 'M stop an unknown data store → 404',
      method: 'POST',
      path: '/datastores/ds_unknown/stop',
      status: 404,
    },
    { name: 'M log of a data store', method: 'GET', path: `/datastores/${QDRANT}/logs`, status: 200 },
    { name: 'M contents of a data store', method: 'GET', path: `/datastores/${QDRANT}/inspect`, status: 200 },
    {
      name: 'M contents of a stopped data store → 400',
      method: 'GET',
      path: `/datastores/${NEO4J}/inspect`,
      status: 400,
    },
    {
      name: 'M delete a data store, keeping its volumes',
      method: 'DELETE',
      path: `/datastores/${NEO4J}`,
      status: 202,
    },
    {
      name: 'M delete a data store and its volumes',
      method: 'DELETE',
      path: `/datastores/${QDRANT}`,
      query: 'purge=true',
      status: 202,
    },
    {
      name: 'M delete an unknown data store → 404',
      method: 'DELETE',
      path: '/datastores/ds_unknown',
      status: 404,
    },

    // ── Engine policy ────────────────────────────────────────────────────────
    {
      name: 'M engines (effective policy)',
      method: 'GET',
      path: '/datastore-engines',
      tenant: TENANT,
      status: 200,
    },
    {
      name: 'M default policy of Qdrant',
      method: 'PUT',
      path: '/datastore-engines/qdrant',
      body: policy(),
      contentType: JSON_MEDIA,
      status: 200,
    },
    {
      name: 'M default beyond capacity → 400',
      method: 'PUT',
      path: '/datastore-engines/qdrant',
      body: policy({ max_replicas: 12 }),
      contentType: JSON_MEDIA,
      status: 400,
    },
    {
      name: 'M default by a non platform administrator → 403',
      method: 'PUT',
      path: '/datastore-engines/qdrant',
      body: policy(),
      contentType: JSON_MEDIA,
      setup: denyPlatformAdmin,
      status: 403,
    },
    {
      name: 'M attested Neo4j Enterprise override for a tenant',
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
      name: 'M Enterprise without a license → 400',
      method: 'PUT',
      path: `/tenants/${TENANT}/datastore-engines/neo4j`,
      body: policy({ editions: ['enterprise'] }),
      contentType: JSON_MEDIA,
      status: 400,
    },
    {
      name: 'M override of an unknown tenant → 404',
      method: 'PUT',
      path: '/tenants/unknown/datastore-engines/qdrant',
      body: policy(),
      contentType: JSON_MEDIA,
      status: 404,
    },
    {
      name: 'M remove a tenant’s override',
      method: 'DELETE',
      path: `/tenants/${TENANT}/datastore-engines/qdrant`,
      setup: () => seedTenantPolicy(TENANT, 'qdrant'),
      status: 204,
    },
    {
      name: 'M remove a missing override → 404',
      method: 'DELETE',
      path: `/tenants/${TENANT}/datastore-engines/qdrant`,
      status: 404,
    },
  ];
}

/** Deviations OF THE CONTRACT (the mock follows the backend), same rule as `CONTRACT_DEFECTS`. Empty. */
export const DATASTORE_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {};
