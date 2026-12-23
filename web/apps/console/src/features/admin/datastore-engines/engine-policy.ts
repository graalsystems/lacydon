// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import type {
  ContractDataStoreEngine,
  DataStoreEngineId,
  DataStoreEnginePolicyInput,
} from '@/features/data/datastores/datastore-api';

/**
 * Policy of a managed store engine (ADR 0120, decision D4) — pure logic, tested by
 * `engine-policy.test.ts`. Same rules as the backend's `DataStorePolicies.validatePolicy`, which remains the judge
 * (400 `DATASTORE_INVALID` naming the field):
 *   - 1 ≤ min ≤ default ≤ max ≤ what the engine supports (`capability.max_replicas`);
 *   - the default is not a forbidden value (OpenSearch: 2, no quorum);
 *   - 1 ≤ max copies ≤ min(max, `capability.max_copies`);
 *   - Neo4j: `enterprise` is only allowed on the row of ONE tenant, with a license reference (BYOL,
 *     administrator attestation, not a technical check); never on the default policy.
 */

export type PolicyScope = 'default' | 'tenant';

/** Tabs of the detail of an engine: the active tab lives in the URL (`?tab=`). */
export const DATASTORE_ENGINE_TABS = ['summary', 'tenant', 'default'] as const;
export type DataStoreEngineTab = (typeof DATASTORE_ENGINE_TABS)[number];
export const isDataStoreEngineTab = (value: unknown): value is DataStoreEngineTab =>
  typeof value === 'string' && (DATASTORE_ENGINE_TABS as readonly string[]).includes(value);

export const policyValues = (
  engine: ContractDataStoreEngine | undefined,
  scope: PolicyScope,
): FormValues => ({
  enabled: engine?.enabled !== false,
  minReplicas: engine?.min_replicas ?? 1,
  defaultReplicas: engine?.default_replicas ?? 1,
  maxReplicas: engine?.max_replicas ?? 1,
  maxCopies: engine?.max_copies ?? 1,
  community: (engine?.editions ?? ['community']).includes('community'),
  enterprise: scope === 'tenant' && (engine?.editions ?? []).includes('enterprise'),
  licenceReference: scope === 'tenant' ? (engine?.licence_reference ?? '') : '',
});

const integer = (value: unknown) => (typeof value === 'number' ? value : Number(value ?? NaN));
const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

export function policyFields(
  t: TFunction,
  engine: DataStoreEngineId,
  scope: PolicyScope,
  capability: ContractDataStoreEngine['capability'],
): FieldSpec[] {
  const capMax = capability?.max_replicas ?? 1;
  const capCopies = capability?.max_copies ?? 1;
  const fields: FieldSpec[] = [
    {
      name: 'enabled',
      kind: 'switch',
      label: t('datastores.policy.fields.enabled'),
      description: t('datastores.policy.fields.enabledHelp'),
      wide: true,
    },
    {
      name: 'minReplicas',
      kind: 'number',
      label: t('datastores.policy.fields.minReplicas'),
      min: 1,
      max: capMax,
      required: true,
    },
    {
      name: 'defaultReplicas',
      kind: 'number',
      label: t('datastores.policy.fields.defaultReplicas'),
      min: 1,
      max: capMax,
      required: true,
    },
    {
      name: 'maxReplicas',
      kind: 'number',
      label: t('datastores.policy.fields.maxReplicas'),
      description: t('datastores.policy.fields.maxReplicasHelp', {
        max: capMax,
        forbidden: (capability?.forbidden_replicas ?? []).join(', ') || '—',
      }),
      min: 1,
      max: capMax,
      required: true,
    },
    {
      name: 'maxCopies',
      kind: 'number',
      label: t('datastores.policy.fields.maxCopies'),
      description: t('datastores.policy.fields.maxCopiesHelp', { max: capCopies }),
      min: 1,
      max: capCopies,
      required: true,
    },
  ];
  if (engine !== 'neo4j') return fields;
  fields.push({
    name: 'community',
    kind: 'switch',
    label: t('datastores.policy.fields.community'),
  });
  if (scope === 'tenant') {
    fields.push(
      {
        name: 'enterprise',
        kind: 'switch',
        label: t('datastores.policy.fields.enterprise'),
        description: t('datastores.policy.fields.enterpriseHelp'),
      },
      {
        name: 'licenceReference',
        kind: 'text',
        label: t('datastores.policy.fields.licenceReference'),
        description: t('datastores.policy.fields.licenceReferenceHelp'),
        placeholder: 'NEO4J-ENT-2026-0042',
        wide: true,
      },
    );
  }
  return fields;
}

export type PolicyIssueKey =
  | 'min'
  | 'capacity'
  | 'belowMin'
  | 'defaultRange'
  | 'forbidden'
  | 'copies'
  | 'noEdition'
  | 'licenceRequired'
  | 'tooLong';
export type PolicyIssue = {
  field: string;
  key: PolicyIssueKey;
  values?: { min?: number; max?: number; value?: number };
};

export function policyIssues(
  engine: DataStoreEngineId,
  scope: PolicyScope,
  capability: ContractDataStoreEngine['capability'],
  values: FormValues,
): PolicyIssue[] {
  const issues: PolicyIssue[] = [];
  const capMax = capability?.max_replicas ?? 1;
  const forbidden = capability?.forbidden_replicas ?? [];
  const min = integer(values['minReplicas']);
  const max = integer(values['maxReplicas']);
  const preferred = integer(values['defaultReplicas']);
  const copies = integer(values['maxCopies']);
  if (!Number.isInteger(min) || min < 1) issues.push({ field: 'minReplicas', key: 'min' });
  if (!Number.isInteger(max) || max > capMax)
    issues.push({ field: 'maxReplicas', key: 'capacity', values: { max: capMax } });
  else if (Number.isInteger(min) && max < min) issues.push({ field: 'maxReplicas', key: 'belowMin' });
  if (!Number.isInteger(preferred) || preferred < min || preferred > max)
    issues.push({ field: 'defaultReplicas', key: 'defaultRange', values: { min, max } });
  else if (forbidden.includes(preferred))
    issues.push({ field: 'defaultReplicas', key: 'forbidden', values: { value: preferred } });
  const ceiling = Math.min(Number.isInteger(max) ? max : capMax, capability?.max_copies ?? 1);
  if (!Number.isInteger(copies) || copies < 1 || copies > ceiling)
    issues.push({ field: 'maxCopies', key: 'copies', values: { max: ceiling } });
  if (engine === 'neo4j') {
    const community = values['community'] === true;
    const enterprise = scope === 'tenant' && values['enterprise'] === true;
    if (!community && !enterprise) issues.push({ field: 'community', key: 'noEdition' });
    const licence = text(values['licenceReference']);
    if (enterprise && licence === '') issues.push({ field: 'licenceReference', key: 'licenceRequired' });
    if (licence.length > 255) issues.push({ field: 'licenceReference', key: 'tooLong' });
  }
  return issues;
}

export const policySchema = (
  t: TFunction,
  engine: DataStoreEngineId,
  scope: PolicyScope,
  capability: ContractDataStoreEngine['capability'],
) =>
  z.custom<FormValues>().superRefine((values, context) => {
    for (const issue of policyIssues(engine, scope, capability, values))
      context.addIssue({
        code: 'custom',
        path: [issue.field],
        message: t(`datastores.policy.errors.${issue.key}`, { min: 0, max: 0, value: 0, ...issue.values }),
      });
  });

/** Body of the `PUT`: the whole policy (a `PUT` replaces the row), the attestation on the tenant's row. */
export function toPolicyInput(
  engine: DataStoreEngineId,
  scope: PolicyScope,
  values: FormValues,
): DataStoreEnginePolicyInput {
  const editions =
    engine === 'neo4j'
      ? [
          ...(values['community'] === true ? ['community'] : []),
          ...(scope === 'tenant' && values['enterprise'] === true ? ['enterprise'] : []),
        ]
      : undefined;
  const licence = text(values['licenceReference']);
  return {
    enabled: values['enabled'] === true,
    min_replicas: integer(values['minReplicas']),
    default_replicas: integer(values['defaultReplicas']),
    max_replicas: integer(values['maxReplicas']),
    max_copies: integer(values['maxCopies']),
    ...(editions ? { editions } : {}),
    ...(scope === 'tenant' && engine === 'neo4j' && licence ? { licence_reference: licence } : {}),
  };
}
