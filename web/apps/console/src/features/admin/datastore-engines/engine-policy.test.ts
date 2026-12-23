// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import i18n from '@/i18n';
import { policyIssues, policyValues, toPolicyInput } from './engine-policy';

const OPENSEARCH = { max_replicas: 9, forbidden_replicas: [2], copies: true, max_copies: 9 };
const NEO4J = { max_replicas: 7, forbidden_replicas: [2], copies: true, max_copies: 3 };

describe('engine policy (ADR 0120, D4): same refusals as DataStorePolicies.validatePolicy', () => {
  const values = { enabled: true, minReplicas: 1, defaultReplicas: 3, maxReplicas: 5, maxCopies: 3 };

  it('accepts a policy within the engine capacity', () => {
    expect(policyIssues('opensearch', 'default', OPENSEARCH, values)).toEqual([]);
  });

  it('refuses beyond capacity, a forbidden default, copies above the max', () => {
    expect(policyIssues('opensearch', 'default', OPENSEARCH, { ...values, maxReplicas: 12 })[0]?.key).toBe(
      'capacity',
    );
    expect(policyIssues('opensearch', 'default', OPENSEARCH, { ...values, defaultReplicas: 2 })[0]?.key).toBe(
      'forbidden',
    );
    expect(policyIssues('opensearch', 'default', OPENSEARCH, { ...values, maxCopies: 6 })[0]?.key).toBe(
      'copies',
    );
  });

  it('Neo4j Enterprise: on a tenant’s line only, and with a license reference', () => {
    const tenant = { ...values, community: true, enterprise: true, licenceReference: '' };
    expect(policyIssues('neo4j', 'tenant', NEO4J, tenant).map((issue) => issue.key)).toEqual([
      'licenceRequired',
    ]);
    const attested = { ...tenant, licenceReference: 'NEO4J-ENT-2026-0042' };
    expect(toPolicyInput('neo4j', 'tenant', attested)).toEqual({
      enabled: true,
      min_replicas: 1,
      default_replicas: 3,
      max_replicas: 5,
      max_copies: 3,
      editions: ['community', 'enterprise'],
      licence_reference: 'NEO4J-ENT-2026-0042',
    });
    // The default policy never writes Enterprise or a license.
    expect(toPolicyInput('neo4j', 'default', attested)).toEqual({
      enabled: true,
      min_replicas: 1,
      default_replicas: 3,
      max_replicas: 5,
      max_copies: 3,
      editions: ['community'],
    });
  });

  it('starts from the effective policy', () => {
    expect(
      policyValues(
        {
          engine: 'qdrant',
          enabled: false,
          min_replicas: 1,
          default_replicas: 1,
          max_replicas: 5,
          max_copies: 3,
        },
        'tenant',
      ),
    ).toMatchObject({ enabled: false, maxReplicas: 5, maxCopies: 3 });
  });
});

describe('capacity of an engine in the policy list', () => {
  it('Milvus standalone (1 replica) does not read “1 répliques” (observed on the real API, 2026-11-14)', () => {
    expect(i18n.t('datastores.policy.capabilityShort', { lng: 'fr', max: 1, copies: 1 })).toBe(
      'jusqu’à 1 réplique(s), 1 copie(s)',
    );
    expect(i18n.t('datastores.policy.capabilityShort', { lng: 'en', max: 1, copies: 1 })).toBe(
      'up to 1 replica(s), 1 cop(ies)',
    );
  });
});
