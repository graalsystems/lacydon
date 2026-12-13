// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import type { ContractDataStore, ContractDataStoreEngine } from './datastore-api';
import { toDataStorePayload, toScalePayload, type CreateCatalogs } from './datastore-forms';
import {
  allowedCopies,
  allowedReplicas,
  canStart,
  canStop,
  footprint,
  replicationBounds,
  FAMILY_OF,
  replicationIssues,
  serverField,
  unavailability,
} from './datastore-model';
import { ApiError } from '@graal/api';

const qdrant: ContractDataStoreEngine = {
  engine: 'qdrant',
  enabled: true,
  min_replicas: 1,
  max_replicas: 5,
  default_replicas: 1,
  max_copies: 3,
  editions: [],
  available: true,
  capability: { max_replicas: 7, forbidden_replicas: [], copies: true, max_copies: 7, scale_down: false },
};
const opensearch: ContractDataStoreEngine = {
  ...qdrant,
  engine: 'opensearch',
  default_replicas: 2,
  capability: { max_replicas: 9, forbidden_replicas: [2], copies: true, max_copies: 9 },
};
const neo4j: ContractDataStoreEngine = {
  ...qdrant,
  engine: 'neo4j',
  max_replicas: 5,
  editions: ['community', 'enterprise'],
  capability: {
    max_replicas: 7,
    forbidden_replicas: [2],
    copies: true,
    max_copies: 3,
    editions: ['community', 'enterprise'],
  },
};

describe('bornes de la réplication (politique ∩ capacité, ADR 0120 §3)', () => {
  it('Qdrant : 1..5 pairs, copies ≤ 3 et ≤ réplicas', () => {
    const bounds = replicationBounds(qdrant);
    expect(allowedReplicas(bounds)).toEqual([1, 2, 3, 4, 5]);
    expect(allowedCopies(bounds, 2)).toEqual([1, 2]);
    expect(allowedCopies(bounds, 5)).toEqual([1, 2, 3]);
  });

  it('OpenSearch : 2 nœuds interdits, et un défaut interdit retombe sur une valeur permise', () => {
    const bounds = replicationBounds(opensearch);
    expect(allowedReplicas(bounds)).toEqual([1, 3, 4, 5]);
    expect(bounds.preferred).toBe(1);
    expect(replicationIssues(bounds, 2, 1)).toEqual([
      { field: 'replicas', key: 'replicasForbidden', value: 2 },
    ]);
  });

  it('Neo4j Community : une réplique, aucune copie ; Enterprise : la capacité du moteur', () => {
    expect(allowedReplicas(replicationBounds(neo4j, 'community'))).toEqual([1]);
    expect(replicationBounds(neo4j, 'community').copies).toBe(false);
    expect(allowedReplicas(replicationBounds(neo4j, 'enterprise'))).toEqual([1, 3, 4, 5]);
  });

  it('refuse comme le serveur : hors bornes, copies au-dessus des réplicas', () => {
    const bounds = replicationBounds(qdrant);
    expect(replicationIssues(bounds, 9, 1)[0]?.key).toBe('replicasRange');
    expect(replicationIssues(bounds, 1, 2)[0]?.key).toBe('copiesAboveReplicas');
    expect(replicationIssues(bounds, 5, 4)[0]?.key).toBe('copiesRange');
    expect(replicationIssues(bounds, 3, 2)).toEqual([]);
  });
});

describe('disponibilité et coût', () => {
  it('nomme le motif d’un moteur indisponible', () => {
    expect(unavailability(qdrant)).toBeUndefined();
    expect(
      unavailability({ ...qdrant, available: false, unavailable_reason: 'engine not implemented yet' }),
    ).toBe('notImplemented');
    expect(unavailability({ ...qdrant, enabled: false, available: false })).toBe('disabled');
  });

  it('chaque réplique compte un type d’instance (vCPU, mémoire) et son volume', () => {
    const cost = footprint({ cpus: 4, memory: '17179869184B' }, 3, '20Gi');
    expect(cost.total).toEqual({ cpus: 12, memory: 3 * 16 * 1024 ** 3, storage: 3 * 20 * 1024 ** 3 });
  });

  it('démarrer un magasin arrêté, arrêter un magasin en service', () => {
    expect(canStart('stopped')).toBe(true);
    expect(canStart('running')).toBe(false);
    expect(canStop('degraded')).toBe(true);
    expect(canStop('stopped')).toBe(false);
  });
});

describe('charges utiles', () => {
  const catalogs: CreateCatalogs = {
    engines: [qdrant],
    managed: {
      selectable: [
        {
          id: 'inf_entrepots_prives',
          name: 'entrepots-prives',
          namespace: 'graal-entrepots',
          instanceTypes: [{ value: 'Standard_General_D4_v1', label: 'D4' }],
        },
      ],
      refused: [],
    },
    projects: [{ value: 'prj_meteo', label: 'meteo' }],
    instanceTypes: [],
  };

  it('création : la forme du contrat, sans champ du serveur', () => {
    expect(
      toDataStorePayload(
        {
          engine: 'qdrant',
          name: ' vecteurs ',
          project: 'prj_meteo',
          infrastructure: 'inf_entrepots_prives',
          instanceType_0: 'Standard_General_D4_v1',
          storageSize: '',
          storageClass: 'csi-rbd-sc',
          replicas: '3',
          copies: '2',
        },
        catalogs,
      ),
    ).toEqual({
      name: 'vecteurs',
      project_id: 'prj_meteo',
      infrastructure_id: 'inf_entrepots_prives',
      engine: 'qdrant',
      instance_type: 'Standard_General_D4_v1',
      storage_size: '10Gi',
      storage_class: 'csi-rbd-sc',
      replication: { replicas: 3, copies: 2 },
      options: { engine: 'qdrant' },
    });
  });

  it('mise à l’échelle : un JSON Patch qui ne touche que la réplication', () => {
    const store: ContractDataStore = {
      id: 'ds_1',
      name: 'x',
      engine: 'qdrant',
      replication: { replicas: 3, copies: 2 },
      status: 'running',
    };
    expect(toJsonPatch(store, toScalePayload(store, { replicas: '4', copies: '2' }))).toEqual([
      { op: 'replace', path: '/replication/replicas', value: 4 },
    ]);
  });
});

describe('Ecphoria (ADR 0126) : un moteur de la famille recherche', () => {
  const ecphoria: ContractDataStoreEngine = {
    ...qdrant,
    engine: 'ecphoria',
    max_copies: 1,
    capability: { max_replicas: 5, forbidden_replicas: [2], copies: false, max_copies: 1, scale_down: false },
  };

  it('famille recherche ; 2 nœuds refusés (pas de quorum), aucune copie à choisir', () => {
    expect(FAMILY_OF.ecphoria).toBe('search');
    const bounds = replicationBounds(ecphoria);
    expect(allowedReplicas(bounds)).toEqual([1, 3, 4, 5]);
    expect(allowedCopies(bounds, 3)).toEqual([1]);
  });

  it('image non épinglée par l’opérateur : motif dédié (création 501), distinct d’un moteur non servi', () => {
    const unpinned = {
      ...ecphoria,
      available: false,
      unavailable_reason: 'graal.datastore.ecphoria.image is empty',
    };
    expect(unavailability(unpinned)).toBe('imageNotPinned');
    expect(
      unavailability({
        ...unpinned,
        unavailable_reason: 'graal.datastore.ecphoria.image is not under harbor.exemple/graal',
      }),
    ).toBe('imageNotPinned');
    expect(unavailability({ ...unpinned, unavailable_reason: 'engine not implemented yet' })).toBe(
      'notImplemented',
    );
    expect(unavailability(ecphoria)).toBeUndefined();
  });

  it('un refus du serveur nomme le champ des options', () => {
    const refusal = (reason: string) =>
      new ApiError(400, { code: 'DATASTORE_INVALID', message: reason, reason });
    expect(
      serverField(
        refusal('options.client_keys[1].sha256 must be exactly 64 lowercase hexadecimal characters'),
        'x',
      ),
    ).toBe('ecClientKeys');
    expect(
      serverField(refusal('options.external_clients[0].pod_labels is required: an empty selector'), 'x'),
    ).toBe('ecExternalClients');
    expect(serverField(refusal('options.embedding.dimension must be between 1 and 8192'), 'x')).toBe(
      'ecEmbeddingDimension',
    );
  });
});
