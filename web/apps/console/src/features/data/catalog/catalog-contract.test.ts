// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { validate } from '@/test/openapi';
import type {
  CatalogSynchronization,
  ContractCatalogField,
  ContractCatalogTable,
  TablePreview,
  TableMaintenance,
  TableMaintenanceMeasure,
  TableMaintenanceRequest,
  TableSearchFacets,
  TableSearchResult,
  TableSnapshot,
  TableStatistics,
  TableUsage,
} from './catalog-api';
import type { GlossaryTerm, GlossaryTermAsset } from './glossary-api';

/**
 * The catalog types are hand-written (the orval client is not imported, see
 * `catalog-api.ts`): this test holds them to the contract. Each instance is `Required<…>` — TypeScript
 * requires ALL the properties of the console type —, then it is validated against the schema of `merged.yaml`,
 * which rejects a property it does not declare. A field invented on the console side breaks here.
 */
const ref = (name: string) => ({ $ref: `#/components/schemas/${name}` });
const AT = '2026-10-19T10:00:00Z';

const table: Required<ContractCatalogTable> = {
  id: 't1',
  technical_name: 'conso',
  name: 'conso',
  description: 'd',
  created: AT,
  updated: AT,
  metadata: {},
  uri: 's3://b/conso',
  type: 'iceberg',
  format: 'iceberg',
  public_uri: 'https://x',
  qualified_name: 'iceberg.t_x.conso',
  engine: { catalog: 'iceberg', namespace: 't_x', name: 'conso' },
  status: 'active',
  dropped_at: AT,
  properties: { 'format-version': '2' },
  owner: { type: 'user', id: 'u1' },
  stewards: [{ type: 'group', id: 'g1' }],
  tags: ['a'],
  glossary_terms: [{ id: 'g', name: 'G' }],
  certification: { status: 'certified', note: 'n', by: 'u1', at: AT },
};
const field: Required<ContractCatalogField> = {
  id: 'f1',
  technical_name: 'tmoy',
  name: 'tmoy',
  description: 'd',
  created: AT,
  updated: AT,
  metadata: {},
  type: 'double',
  nullable: true,
  classification: 'pii',
  tags: ['a'],
  glossary_terms: [{ id: 'g', name: 'G' }],
  status: 'dropped',
  dropped_at: AT,
  trino_type: 'double',
  position: 0,
};
const sync: Required<CatalogSynchronization> = {
  layer: 'iceberg',
  status: 'completed',
  trigger: 'manual',
  started: AT,
  finished: AT,
  tables_seen: 1,
  tables_created: 1,
  tables_updated: 0,
  tables_unchanged: 0,
  tables_dropped: 0,
  fields_dropped: 0,
  truncated: false,
  error: 'e',
};
const snapshot: Required<TableSnapshot> = {
  snapshot_id: '1',
  parent_id: '0',
  committed_at: AT,
  operation: 'append',
  current: true,
  schema_id: 0,
  summary: {
    added_records: 1,
    deleted_records: 0,
    total_records: 1,
    added_files: 1,
    deleted_files: 0,
    total_files: 1,
    added_size_bytes: 1,
    removed_size_bytes: 0,
    total_size_bytes: 1,
  },
};
const statistics: Required<TableStatistics> = {
  snapshot_id: '1',
  record_count: 1,
  file_count: 1,
  delete_file_count: 0,
  total_size_bytes: 1,
  partition_spec: [{ name: 'p', source_column: 'c', transform: 'identity' }],
  sort_order: [{ source_column: 'c', transform: 'identity', direction: 'asc', null_order: 'nulls-last' }],
  columns: [
    {
      name: 'c',
      field_id: 1,
      value_count: 1,
      null_count: 0,
      nan_count: 0,
      distinct_count: 1,
      min: '0',
      max: '1',
      size_bytes: 1,
    },
  ],
  files_scanned: 1,
  complete: true,
  computed_at: AT,
};
const measure: Required<TableMaintenanceMeasure> = {
  data_files: 200,
  average_file_size_bytes: 512,
  total_size_bytes: 102400,
  snapshots: 200,
};
const maintenance: Required<TableMaintenance> = {
  id: 'm1',
  operations: ['optimize'],
  retention_days: 7,
  merge_below_mb: 128,
  state: 'succeeded',
  requested_by: 'camille',
  requested_at: AT,
  started_at: AT,
  finished_at: AT,
  duration_ms: 1,
  waiting_for_engine: false,
  before: measure,
  after: measure,
  error: 'e',
};
const maintenanceRequest: Required<TableMaintenanceRequest> = {
  operations: ['optimize', 'expire_snapshots', 'remove_orphan_files'],
  retention_days: 7,
  merge_below_mb: 128,
};
const preview: Required<TablePreview> = {
  qualified_name: 'iceberg.t_x.conso',
  limit: 100,
  columns: [{ name: 'c', type: 'varchar' }],
  rows: [['a']],
  truncated: false,
};
const usage: Required<TableUsage> = { queries_7d: 1, users_7d: 1, last_queried: AT };
const facets: Required<TableSearchFacets> = {
  total: 1,
  facets: {
    layer: [{ value: 'iceberg', count: 1 }],
    format: [],
    tag: [],
    owner: [],
    certification: [],
    quality: [],
    classification: [],
  },
};
const result: Required<TableSearchResult> = {
  layer_id: 'l',
  layer: 'iceberg',
  database: 't_x',
  table: 'conso',
  description: 'd',
  matched_fields: ['tmoy'],
  quality_status: 'passed',
  table_id: 't1',
  database_id: 'd1',
  qualified_name: 'iceberg.t_x.conso',
  format: 'iceberg',
  status: 'active',
  owner: { type: 'group', id: 'g1' },
  certification: 'none',
  tags: ['a'],
  classifications: ['pii'],
};
const term: Required<GlossaryTerm> = {
  id: 'g',
  name: 'G',
  description: 'd',
  synonyms: ['s'],
  owner: { type: 'user', id: 'u1' },
  created: AT,
  updated: AT,
};
const asset: Required<GlossaryTermAsset> = {
  kind: 'field',
  layer_id: 'l',
  layer: 'iceberg',
  database: 't_x',
  table: 'conso',
  field: 'tmoy',
  qualified_name: 'iceberg.t_x.conso',
};

describe('catalog types ↔ contract schemas', () => {
  it.each([
    ['Table1', table],
    ['Field', field],
    ['CatalogSynchronization', sync],
    ['TableSnapshot', snapshot],
    ['TableStatistics', statistics],
    ['TableMaintenance', maintenance],
    ['TableMaintenanceRequest', maintenanceRequest],
    ['TableMaintenanceMeasure', measure],
    ['TablePreview', preview],
    ['TableUsage', usage],
    ['TableSearchFacets', facets],
    ['TableSearchResult', result],
    ['GlossaryTerm', term],
    ['GlossaryTermAsset', asset],
  ] as const)('%s: no property outside the contract', (schema, sample) => {
    expect(validate(sample, ref(schema)).join('\n')).toBe('');
  });
});
