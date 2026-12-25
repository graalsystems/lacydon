// SPDX-License-Identifier: Apache-2.0
/**
 * MSW state of the **Data** area: buckets and their objects, catalog (layers > databases > tables >
 * fields), SQL warehouses. Same principle as `db.ts`: shapes of the backend contract
 * (`backend/protocol/src/main/resources/merged.yaml`), validated by `handlers.contract.test.ts`.
 *
 * The names follow the demo seed (`dev/seed/graal_seed/steps.py`, steps 7 and 8):
 * bucket `energie-demo`, layer `raw`, database `energie_demo`, tables `eco2mix` (14 fields) and
 * `temperature` (7). `curated/conso_temperature` is what the act 3-4 job writes.
 *
 * File separate from `db.ts` (already 1,300 lines); `resetDataDb` is replayed alongside `resetDb`.
 */
import { NOW } from '@/features/design-lab/fixtures';
import { applyPatch, EMPTY_TENANTS, MOCK_PROJECT_ID, page, type ContractPage } from './db';
import { previewContent, previewFile } from './file-preview-fixtures';

// --- contract shapes ------------------------------------------------------

/** Contract `Uri` (discriminator `type`): `S3Uri`, `ManagedS3Uri` or `AzureUri` (2026-10-27) here. */
export type MockBucketUri = {
  type: 's3' | 'managed' | 'azure';
  path: string;
  endpoint?: string;
  region?: string;
  infrastructure_id?: string;
};
export type MockBucket = {
  id: string;
  name: string;
  description?: string;
  scope?: string;
  locked?: boolean;
  uri: MockBucketUri;
  created: string;
  updated: string;
  labels?: Record<string, string>;
};
/**
 * `FileOrDirectory` + `BlobMetadata`. `size` is a NUMBER: that is what the backend emits
 * (`BlobMetadata.java`: `private Long size`), whereas the contract declares a string — deviation
 * declared in `handlers.contract.test.ts`.
 */
export type MockFile = {
  directory: boolean;
  path: string;
  name: string;
  metadata?: { key: string; size: number; last_modified: string; content_type: string };
};

type CatalogBase = {
  id: string;
  technical_name: string;
  name: string;
  description?: string;
  created: string;
  updated: string;
};
export type MockLayer = CatalogBase;
/** `CatalogPrincipal`, `GlossaryTermRef`, `TableCertification` of the contract (governance, 2026-10-19). */
export type MockPrincipal = { type: 'user' | 'group'; id: string };
export type MockTermRef = { id: string; name: string };
export type MockCertification = {
  status: 'certified' | 'deprecated' | 'none';
  note?: string;
  by?: string;
  at?: string;
};
/** What the governance layer adds to `Table1` (contract 929e8437). */
type TableGovernance = {
  qualified_name?: string;
  engine?: { catalog: string; namespace: string; name: string };
  status?: 'active' | 'dropped';
  dropped_at?: string;
  properties?: Record<string, string>;
  owner?: MockPrincipal;
  stewards?: MockPrincipal[];
  tags?: string[];
  glossary_terms?: MockTermRef[];
  certification?: MockCertification;
};
/** What it adds to `Field`. */
type FieldGovernance = {
  classification?: 'public' | 'internal' | 'confidential' | 'sensitive' | 'pii';
  tags?: string[];
  glossary_terms?: MockTermRef[];
  status?: 'active' | 'dropped';
  dropped_at?: string;
  trino_type?: string;
  position?: number;
};
export type MockDatabase = CatalogBase & { layer: string };
export type MockTable = CatalogBase &
  TableGovernance & {
    layer: string;
    database: string;
    uri?: string;
    type?: string;
    format?: string;
    /**
     * Lot L07: what lineage stores there (`LineageManager#syncOutputs`) — `lineage_namespace`,
     * `last_run_id`, `last_job_id`, `quality_status`. STRINGS, where the contract declares objects
     * (`Table1.metadata`, deviation declared in `handlers.contract.l07.ts`).
     */
    metadata?: Record<string, string>;
  };
export type MockField = CatalogBase &
  FieldGovernance & {
    layer: string;
    database: string;
    table: string;
    type: string;
    nullable: boolean;
  };

export type MockDataWarehouse = {
  id: string;
  name: string;
  type: string;
  description?: string;
  version?: string;
  /** `trino` (managed schema) or the engine of an external database (`postgresql`, `mysql`…, `ExternalOptions`). */
  options: {
    type: string;
    instance_type?: string;
    number_workers?: number;
    env?: Record<string, string>;
    conf?: Record<string, unknown>;
    host?: string;
    port?: number;
    database?: string;
    schema?: string;
    ssl_mode?: string;
    /** `SnowflakeOptions` (ADR 0094). */
    account?: string;
    warehouse?: string;
    role?: string;
    authentication?: string;
    /** MANAGED database (ADR 0100): volume and storage class. */
    storage_size?: string;
    storage_class?: string;
  };
  username?: string;
  owner?: string;
  identity_id?: string;
  infrastructure_id?: string;
  status: string;
  created: string;
  updated: string;
  labels?: Record<string, string>;
  /** ADR 0108: the platform connection of a MANAGED warehouse attached to a project. */
  connection_id?: string;
};
export type MockChange = {
  id: string;
  author: string;
  filename: string;
  executed: string;
  type: string;
  order: number;
  hash: string;
  description?: string;
  tag?: string;
};
export type MockLogEntry = { at: string; message: string; source: string; level: string };

/** Result of `POST /datawarehouses/{id}/queries` (`DataWarehouseQueryResult` in the contract, ADR 0020 §5). */
/** The tables of the managed PostgreSQL database `analytics` (raw, staging, marts schemas). */
const MANAGED_TABLES = ['raw.events', 'staging.clean_events', 'marts.activity_by_day'];

export type MockQueryResult = {
  columns: { name: string; type: string }[];
  rows: unknown[][];
  truncated: boolean;
  page: number;
  size: number;
  elapsed_ms: number;
};

// --- graine -----------------------------------------------------------------

const at = (days: number, minutes = 0) =>
  new Date(NOW.getTime() - days * 86_400_000 - minutes * 60_000).toISOString();

type StoredObject = { key: string; size: number; contentType: string; lastModified: string };

const PARQUET = 'application/vnd.apache.parquet';
const YEARS = [2019, 2020, 2021, 2022, 2023, 2024, 2025, 2026];

const SEED_BUCKETS: MockBucket[] = [
  {
    id: 'bkt_energie_demo',
    name: 'energie-demo',
    description: 'ODRÉ data of the demo: raw/ pre-aggregated, curated/ filled by the pipeline.',
    scope: 'tenant',
    locked: false,
    // `access_key` / `secret_key` are NOT returned: on the backend side they are references to the
    // secret store (`BucketManager#createBucket`), and the console never shows them.
    uri: {
      type: 's3',
      path: 's3://energie-demo',
      endpoint: 'http://seaweedfs-s3.graal.svc:8333',
      region: 'us-east-1',
    },
    created: at(40),
    updated: at(3),
    labels: { domain: 'energie', source: 'odre' },
  },
  {
    id: 'bkt_models',
    name: 'models',
    description: 'Trained models and experiment artifacts.',
    scope: 'tenant',
    locked: false,
    uri: {
      type: 'managed',
      path: 's3://energie-demo-models',
      endpoint: 'http://rgw.ceph.svc:7480',
      region: 'fr-par-1',
      infrastructure_id: 'inf_graal_run',
    },
    created: at(30),
    updated: at(12),
    labels: { domain: 'ml' },
  },
];

function seedObjects(): Record<string, StoredObject[]> {
  const energy: StoredObject[] = [
    { key: 'README.md', size: 2_184, contentType: 'text/markdown', lastModified: at(40) },
    ...YEARS.map((year, index) => ({
      key: `raw/eco2mix/year=${year}/part-0.zstd.parquet`,
      size: 61_000 + index * 311,
      contentType: PARQUET,
      lastModified: at(3, 12),
    })),
    ...YEARS.map((year, index) => ({
      key: `raw/temperature/year=${year}/part-0.zstd.parquet`,
      size: 23_400 + index * 97,
      contentType: PARQUET,
      lastModified: at(3, 11),
    })),
    {
      key: 'raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv',
      size: 40_265_318,
      contentType: 'text/csv',
      lastModified: at(3, 10),
    },
    // What the act 3-4 job writes: Spark splits into parts — enough to paginate the explorer.
    ...Array.from({ length: 24 }, (_, index) => ({
      key: `curated/conso_temperature/year=2024/part-${String(index).padStart(5, '0')}-8f2c.snappy.parquet`,
      size: 14_000 + index * 53,
      contentType: PARQUET,
      lastModified: at(0, 90),
    })),
    {
      key: 'curated/conso_temperature/_SUCCESS',
      size: 0,
      contentType: 'application/octet-stream',
      lastModified: at(0, 90),
    }, // What run #3 of the sas job published (`output`, db.ts): ODS reports and listing.
    ...(
      [
        ['report.html', 48_211, 'text/html'],
        ['summary.xlsx', 9_734, 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'],
        ['regions.csv', 1_206, 'text/csv'],
        ['listing.txt', 3_512, 'text/plain'],
      ] as const
    ).map(([name, size, contentType]) => ({
      key: `reports/energy-report-sas/run_sas1_3/${name}`,
      size,
      contentType,
      lastModified: at(1),
    })),
  ];
  // One example of each format for the preview (2026-10-30); size = that of the served content
  // (`file-preview-fixtures.ts`), except the PDF archive: announced at 48 MB, the preview refuses it WITHOUT
  // reading it.
  const sample = (name: string, contentType: string, size?: number): StoredObject => ({
    key: `reports/previews/${name}`,
    size: size ?? previewContent(name).length,
    contentType,
    lastModified: at(2),
  });
  energy.push(
    sample('prepare_conso.py', 'text/x-python'),
    sample('agregats.sql', 'application/sql'),
    sample('pipeline.yaml', 'application/yaml'),
    sample('export-rte.xml', 'application/xml'),
    sample('regions-stats.json', 'application/json'),
    sample('regions.csv', 'text/csv'),
    sample('report-january.pdf', 'application/pdf'),
    sample('archive-2019-2025.pdf', 'application/pdf', 48_318_200),
    sample('sample.snappy.parquet', PARQUET),
    sample('sample.zstd.parquet', PARQUET),
    // ~40 MiB announced, beyond what a backend without `Range` let read: the preview reads it by ranges.
    sample(
      'measurements-2019-2025.zstd.parquet',
      PARQUET,
      previewFile('measurements-2019-2025.zstd.parquet').size,
    ),
    sample('curve.png', 'image/png'),
    sample('report.html', 'text/html'),
    sample('summary.xlsx', 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'),
  );
  const models: StoredObject[] = [
    { key: 'conso-rf/1/MLmodel', size: 412, contentType: 'text/yaml', lastModified: at(12) },
    {
      key: 'conso-rf/1/model.pkl',
      size: 1_874_220,
      contentType: 'application/octet-stream',
      lastModified: at(12),
    },
    { key: 'conso-rf/1/requirements.txt', size: 96, contentType: 'text/plain', lastModified: at(12) },
  ];
  return { bkt_energie_demo: energy, bkt_models: models };
}

const ECO2MIX_FIELDS: [string, string, boolean, string][] = [
  ['code_insee_region', 'string', false, 'INSEE region code (join key)'],
  ['libelle_region', 'string', false, 'Region name'],
  ['date', 'date32[day]', false, 'Day in local time (join key)'],
  ['nature', 'string', false, 'Final or consolidated data (RTE)'],
  ['consommation', 'double', true, 'Average daily consumption, MW'],
  ['thermique', 'double', true, 'Average daily thermal production, MW'],
  ['nucleaire', 'double', true, 'Average nuclear production of the day, MW'],
  ['eolien', 'double', true, 'Average wind production of the day, MW (ND → null)'],
  ['solaire', 'double', true, 'Average daily solar production, MW'],
  ['hydraulique', 'double', true, 'Average daily hydro production, MW'],
  ['pompage', 'double', true, 'Average pumping of the day, MW (negative)'],
  ['bioenergies', 'double', true, 'Average bioenergy production of the day, MW'],
  ['ech_physiques', 'double', true, 'Average physical exchanges of the day, MW'],
  ['nb_mesures', 'int64', false, 'Number of 30-min steps aggregated (48 for a full day)'],
];
const TEMPERATURE_FIELDS: [string, string, boolean, string][] = [
  ['id', 'string', true, 'Identifier Weathernews'],
  ['date', 'date32[day]', false, 'Day (join key)'],
  ['code_insee_region', 'string', false, 'INSEE region code (join key)'],
  ['region', 'string', false, 'Region name'],
  ['tmin', 'double', true, 'Minimum temperature of the day, °C'],
  ['tmax', 'double', true, 'Maximum temperature of the day, °C'],
  ['tmoy', 'double', true, 'Average temperature of the day, °C'],
];
const CURATED_FIELDS: [string, string, boolean, string][] = [
  ['code_insee_region', 'string', false, 'INSEE region code'],
  ['region', 'string', false, 'Region name'],
  ['annee', 'int32', false, 'Year'],
  ['mois', 'int32', false, 'Mois'],
  ['consommation_mw', 'double', true, 'Average monthly consumption, MW'],
  ['tmoy', 'double', true, 'Average temperature of the month, °C'],
];

// --- catalog governance (2026-10-19, contract 929e8437) ----------------------

/** Iceberg namespace of the `energie-demo` tenant: `TenantSchemas` → `t_` + id, `-` → `_`. */
export const ICEBERG_NAMESPACE = 't_energie_demo';
/** Ids of the glossary terms of the seed (`catalog-db.ts`). */
export const GLOSSARY_IDS = {
  consumption: 'gls_consommation',
  region: 'gls_region',
  deliveryPoint: 'gls_point_delivery',
} as const;

const engineOf = (name: string) => ({ catalog: 'iceberg', namespace: ICEBERG_NAMESPACE, name });
const qualified = (name: string) => `iceberg.${ICEBERG_NAMESPACE}.${name}`;
const icebergUri = (name: string) => `s3://graal-lake/${ICEBERG_NAMESPACE}/${name}`;
const ICEBERG_PROPERTIES = { 'format-version': '2', 'write.format.default': 'parquet' };

/** The tables of the `iceberg` catalog: what the synchronization copied from the engine catalog. */
function icebergTables(): MockTable[] {
  const base = (name: string, days: number) => ({
    technical_name: name,
    name,
    uri: icebergUri(name),
    type: 'iceberg',
    format: 'iceberg',
    created: at(days),
    layer: 'iceberg',
    database: ICEBERG_NAMESPACE,
    qualified_name: qualified(name),
    engine: engineOf(name),
    properties: { ...ICEBERG_PROPERTIES },
  });
  return [
    {
      ...base('conso_temperature', 12),
      id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000101',
      description:
        'Average consumption and temperature per region and month — reference table for energy reporting.',
      updated: at(0, 45),
      status: 'active',
      owner: { type: 'user', id: 'usr_camille' },
      stewards: [{ type: 'group', id: 'grp_data_team' }],
      tags: ['energie', 'monthly', 'reporting'],
      glossary_terms: [
        { id: GLOSSARY_IDS.consumption, name: 'Consommation' },
        { id: GLOSSARY_IDS.region, name: 'Région' },
      ],
      certification: {
        status: 'certified',
        note: 'Approved for monthly reporting',
        by: 'camille.martin',
        at: at(2),
      },
      properties: { ...ICEBERG_PROPERTIES, 'write.parquet.compression-codec': 'zstd' },
      metadata: { quality_status: 'passed' },
    },
    {
      ...base('temperature_quotidienne', 12),
      id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000102',
      description: 'Daily regional temperature (min, max, average), source ODRÉ.',
      updated: at(1),
      status: 'active',
      owner: { type: 'group', id: 'grp_data_team' },
      tags: ['meteo', 'open-data'],
      glossary_terms: [{ id: GLOSSARY_IDS.region, name: 'Région' }],
    },
    {
      ...base('meter_readings', 30),
      id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000103',
      description: 'Index readings from smart meters, per delivery point.',
      updated: at(6),
      status: 'active',
      owner: { type: 'user', id: 'usr_claire' },
      tags: ['rgpd'],
      certification: {
        status: 'deprecated',
        note: 'Replaced by conso_temperature',
        by: 'camille.martin',
        at: at(6),
      },
    },
    {
      ...base('conso_2024_tmp', 40),
      id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000104',
      description: 'Working table from 2024, dropped from the engine.',
      updated: at(5),
      status: 'dropped',
      dropped_at: at(5),
      tags: ['tmp'],
    },
  ];
}

/** Columns: normalized Iceberg type (`type`), Trino type (`trino_type`), position in the schema. */
const ICEBERG_COLUMNS: Record<
  string,
  [string, string, string, boolean, string, FieldGovernance['classification']?, string[]?, MockTermRef[]?][]
> = {
  conso_temperature: [
    [
      'code_insee_region',
      'string',
      'varchar',
      false,
      'INSEE region code',
      'public',
      ['key'],
      [{ id: GLOSSARY_IDS.region, name: 'Région' }],
    ],
    ['region', 'string', 'varchar', false, 'Region name', 'public'],
    ['annee', 'int', 'integer', false, 'Year', 'public'],
    ['mois', 'int', 'integer', false, 'Mois', 'public'],
    [
      'consommation_mw',
      'double',
      'double',
      true,
      'Average monthly consumption, MW',
      'internal',
      ['measure'],
      [{ id: GLOSSARY_IDS.consumption, name: 'Consommation' }],
    ],
    ['tmoy', 'double', 'double', true, 'Average temperature of the month, °C', 'public', ['measure']],
  ],
  temperature_quotidienne: [
    ['code_insee_region', 'string', 'varchar', false, 'INSEE region code', 'public'],
    ['date', 'date', 'date', false, 'Jour', 'public'],
    ['tmin', 'double', 'double', true, 'Minimum temperature, °C'],
    ['tmax', 'double', 'double', true, 'Maximum temperature, °C'],
    ['tmoy', 'double', 'double', true, 'Average temperature, °C'],
  ],
  meter_readings: [
    [
      'point_delivery',
      'string',
      'varchar',
      false,
      'Delivery point identifier (PDL)',
      'pii',
      ['rgpd'],
      [{ id: GLOSSARY_IDS.deliveryPoint, name: 'Point de livraison' }],
    ],
    ['date_releve', 'timestamptz', 'timestamp(6) with time zone', false, 'Reading timestamp', 'internal'],
    ['index_kwh', 'long', 'bigint', false, 'Meter index, kWh', 'confidential'],
  ],
  conso_2024_tmp: [['code_insee_region', 'string', 'varchar', false, 'INSEE region code']],
};

function icebergFields(): MockField[] {
  return Object.entries(ICEBERG_COLUMNS).flatMap(([table, columns]) =>
    columns.map(([name, type, trino, nullable, description, classification, tags, terms], position) => ({
      id: `f-ice-${table}-${String(position).padStart(2, '0')}`,
      technical_name: name,
      name,
      description,
      type,
      trino_type: trino,
      nullable,
      position,
      status: table === 'conso_2024_tmp' ? ('dropped' as const) : ('active' as const),
      ...(table === 'conso_2024_tmp' ? { dropped_at: at(5) } : {}),
      ...(classification ? { classification } : {}),
      ...(tags ? { tags } : {}),
      ...(terms ? { glossary_terms: terms } : {}),
      created: at(12),
      updated: at(12),
      layer: 'iceberg',
      database: ICEBERG_NAMESPACE,
      table,
    })),
  );
}

function seedCatalog() {
  const layers: MockLayer[] = [
    {
      id: '0b6f3a52-6f0e-4c1c-9a57-2f1d7c0e5a11',
      technical_name: 'raw',
      name: 'Raw',
      description: 'Raw data uploaded by producers',
      created: at(40),
      updated: at(40),
    },
    {
      id: '5d0c8e3b-9a44-4f5b-8d21-7c6b1e2f9a30',
      technical_name: 'curated',
      name: 'Curated',
      description: 'Data prepared by the pipelines, ready for analysis',
      created: at(40),
      updated: at(0, 90),
    },
    {
      // Governance (2026-10-19): the mirror of the tenant's Iceberg namespace, synchronized.
      id: '3c8d1f70-2a6b-4e9c-b1d4-6f0a7e2c9b80',
      technical_name: 'iceberg',
      name: 'Iceberg',
      description: 'The tenant’s Iceberg tables, as read by Trino, Spark and PyIceberg',
      created: at(20),
      updated: at(0, 45),
    },
    {
      id: '7a3e9c21-4b5d-4f6a-8e10-1c2d3e4f5a60',
      technical_name: 'lineage',
      name: 'Lignage',
      description: 'Datasets written by runs, fed by OpenLineage lineage (lot L07)',
      created: at(0, 90),
      updated: at(0, 90),
    },
  ];
  const databases: MockDatabase[] = ['raw', 'curated'].map((layer, index) => ({
    id: `9e1d4b7a-3c2f-4e8a-b6d1-00000000000${index}`,
    technical_name: 'energie_demo',
    name: 'energie-demo',
    description: 'ODRÉ datasets of the utility (demo)',
    created: at(40),
    updated: at(index === 0 ? 3 : 0, 90),
    layer,
  }));
  databases.push({
    id: '9e1d4b7a-3c2f-4e8a-b6d1-000000000008',
    technical_name: ICEBERG_NAMESPACE,
    name: ICEBERG_NAMESPACE,
    description: 'Iceberg namespace of tenant energie-demo (Trino schema)',
    created: at(20),
    updated: at(0, 45),
    layer: 'iceberg',
  });
  databases.push({
    id: '9e1d4b7a-3c2f-4e8a-b6d1-000000000009',
    technical_name: 's3://energie-demo',
    name: 's3://energie-demo',
    description: 'Namespace OpenLineage du bucket energie-demo',
    created: at(0, 90),
    updated: at(0, 90),
    layer: 'lineage',
  });
  const tables: MockTable[] = [
    {
      id: 'c4a9e2f1-7b3d-4a6e-9f10-000000000001',
      technical_name: 'eco2mix',
      name: 'eco2mix',
      description:
        'Regional éCO2mix, daily average — source ODRÉ (Licence Ouverte v2.0), 4 regions; MEASURED coverage 2019-01-01 → 2026-06-30',
      uri: 's3://energie-demo/raw/eco2mix/',
      type: 'file',
      format: 'parquet',
      created: at(3),
      updated: at(3),
      layer: 'raw',
      database: 'energie_demo',
      owner: { type: 'user', id: 'usr_yanis' },
      tags: ['odre', 'open-data'],
      glossary_terms: [{ id: GLOSSARY_IDS.consumption, name: 'Consommation' }],
    },
    {
      id: 'c4a9e2f1-7b3d-4a6e-9f10-000000000002',
      technical_name: 'temperature',
      name: 'temperature',
      description:
        'Daily regional temperature — source ODRÉ (Licence Ouverte v2.0), 4 regions; MEASURED coverage 2019-01-01 → 2026-08-30',
      uri: 's3://energie-demo/raw/temperature/',
      type: 'file',
      format: 'parquet',
      created: at(3),
      updated: at(3),
      layer: 'raw',
      database: 'energie_demo',
    },
    {
      id: 'c4a9e2f1-7b3d-4a6e-9f10-000000000003',
      technical_name: 'conso_temperature',
      name: 'conso_temperature',
      description: 'Consumption and temperature per region and month — written by job conso-temp (act 3-4).',
      uri: 's3://energie-demo/curated/conso_temperature/',
      type: 'file',
      format: 'parquet',
      created: at(0, 90),
      updated: at(0, 90),
      layer: 'curated',
      database: 'energie_demo',
    },
    ...icebergTables(),
    // Lot L07: what lineage feeds into the catalog — layer `lineage`, database = OpenLineage namespace,
    // table = dataset name (`LineageManager#catalogName` only truncates), quality status of the run.
    {
      id: 'c4a9e2f1-7b3d-4a6e-9f10-000000000004',
      technical_name: 'curated/conso_temperature',
      name: 'curated/conso_temperature',
      description: 'Written by job data-quality-pipeline',
      uri: 's3://energie-demo/curated/conso_temperature',
      created: at(0, 90),
      updated: at(0, 90),
      layer: 'lineage',
      database: 's3://energie-demo',
      metadata: {
        lineage_namespace: 's3://energie-demo',
        last_run_id: 'run_2e44_842',
        last_job_id: 'job_2e44',
        quality_status: 'warning',
      },
    },
  ];
  const fieldsOf = (
    layer: string,
    table: string,
    specs: [string, string, boolean, string][],
    days: number,
  ): MockField[] =>
    specs.map(([technical, type, nullable, description], index) => ({
      id: `f-${table}-${String(index).padStart(2, '0')}`,
      technical_name: technical,
      name: technical,
      description,
      type,
      nullable,
      created: at(days),
      updated: at(days),
      layer,
      database: 'energie_demo',
      table,
    }));
  const fields: MockField[] = [
    ...icebergFields(),
    ...fieldsOf('raw', 'eco2mix', ECO2MIX_FIELDS, 3),
    ...fieldsOf('raw', 'temperature', TEMPERATURE_FIELDS, 3),
    ...fieldsOf('curated', 'conso_temperature', CURATED_FIELDS, 0),
    ...fieldsOf('lineage', 'curated/conso_temperature', CURATED_FIELDS, 0).map((field) => ({
      ...field,
      id: `${field.id}-lineage`,
      database: 's3://energie-demo',
    })),
  ];
  return { layers, databases, tables, fields };
}

const SEED_WAREHOUSES: MockDataWarehouse[] = [
  {
    id: 'dwh_trino_conso',
    name: 'trino-conso',
    type: 'managed',
    description: 'Tenant’s Trino warehouse: Iceberg JDBC catalog, tables on S3 (ADR 0020).',
    version: '483',
    options: {
      type: 'trino',
      instance_type: 'Standard_General_D4_v1',
      number_workers: 1,
      env: { TZ: 'Europe/Paris' },
      conf: { 'query.max-execution-time': '5m' },
    },
    owner: 'Camille Martin',
    identity_id: 'idn_previsions_runner',
    infrastructure_id: 'inf_graal_run',
    status: 'running',
    created: at(20),
    updated: at(2),
    labels: { domain: 'energie' },
  },
  {
    id: 'dwh_trino_bac_a_sable',
    name: 'trino-bac-a-sable',
    type: 'managed',
    description: 'Query experiments, stopped outside business hours.',
    version: '483',
    options: { type: 'trino', instance_type: 'Standard_Development_D2_v1', number_workers: 0 },
    owner: 'Yanis Benali',
    infrastructure_id: 'inf_graal_run',
    status: 'stopped',
    created: at(9),
    updated: at(1),
  },
  // ADR 0100: a MANAGED PostgreSQL database, deployed in the namespace of the tenant's private infrastructure.
  {
    id: 'dwh_pg_managed',
    name: 'referentiel-pg',
    type: 'managed',
    description: 'PostgreSQL database managed by graal for the site reference data.',
    version: '17.6',
    options: {
      type: 'postgresql',
      host: 'dw-5f1c0a9e2b7d.graal-warehouses.svc',
      port: 5432,
      database: 'referentiel',
      instance_type: 'Standard_Development_D2_v1',
      storage_size: '20Gi',
      storage_class: 'csi-rbd-sc',
    },
    username: 'graal_reader',
    owner: 'Camille Martin',
    infrastructure_id: 'inf_private_warehouses',
    status: 'running',
    created: at(6),
    updated: at(1),
    // ADR 0108: attached to the demo project, it has its platform connection (`l07-db.ts`).
    labels: { 'graal.systems/project': MOCK_PROJECT_ID },
    connection_id: 'cnx_pg_referentiel',
  },
];

const SEED_CHANGES: MockChange[] = [
  {
    id: 'chg_001',
    author: 'Camille Martin',
    filename: '001-schema-energie.sql',
    executed: at(20),
    type: 'EXECUTED',
    order: 1,
    hash: '8:3f1c2a9d4e',
    description: 'Creation of the energie_demo schema',
    tag: 'v1',
  },
  {
    id: 'chg_002',
    author: 'Camille Martin',
    filename: '002-vue-conso-monthly.sql',
    executed: at(2),
    type: 'EXECUTED',
    order: 2,
    hash: '8:7a2b91c0ff',
    description: 'conso_monthly view on curated.conso_temperature',
  },
];

const WAREHOUSE_LOGS: MockLogEntry[] = [
  ['INFO', 'Trino server version 483 starting'],
  ['INFO', 'Catalog iceberg (connector iceberg, catalog.type=jdbc) registered'],
  ['INFO', 'Catalog hive (connector hive, read-only) registered'],
  ['INFO', 'Discovered 1 worker node'],
  ['INFO', '======== SERVER STARTED ========'],
].map(([level, message], index) => ({
  at: at(2, 60 - index),
  message: `${level} ${message}`,
  source: 'coordinator',
  level: level ?? 'INFO',
}));

// --- state ------------------------------------------------------------------

type State = {
  buckets: MockBucket[];
  objects: Record<string, StoredObject[]>;
  layers: MockLayer[];
  databases: MockDatabase[];
  tables: MockTable[];
  fields: MockField[];
  warehouses: MockDataWarehouse[];
  /** Managed database starting up: instant of the request (ms). It becomes "running" 2 s later, on read. */
  starting: Record<string, number>;
};

/** Simulated start delay of a managed database (pod ready). No timer: re-read at each read. */
export const MANAGED_START_MS = 2_000;
const MANAGED_PORTS: Record<string, number> = { postgresql: 5432, mysql: 3306, mariadb: 3306 };
const MANAGED_VERSIONS: Record<string, string> = { postgresql: '17.6', mysql: '8.4.6', mariadb: '11.8.3' };
export const isMockManagedDatabase = (warehouse: MockDataWarehouse | undefined) =>
  warehouse?.type === 'managed' && warehouse.options.type in MANAGED_PORTS;

/** `DataWarehouseEngines.isDedicatedSqlEngine`: managed, on an infrastructure, host set by the server. */
export const isMockDedicatedEngine = (warehouse: MockDataWarehouse | undefined) =>
  warehouse?.type === 'managed' &&
  Boolean(warehouse.infrastructure_id) &&
  ['trino', 'starburst'].includes(warehouse.options.type) &&
  Boolean(warehouse.options.host);

function freshState(): State {
  return {
    buckets: SEED_BUCKETS.map((bucket) => ({ ...bucket, uri: { ...bucket.uri } })),
    objects: seedObjects(),
    ...seedCatalog(),
    warehouses: SEED_WAREHOUSES.map((warehouse) => ({ ...warehouse, options: { ...warehouse.options } })),
    starting: {},
  };
}

let state = freshState();

export function resetDataDb(): void {
  state = freshState();
}

const empty = (tenant?: string | null) => Boolean(tenant && EMPTY_TENANTS.includes(tenant));
const byName = (idOrName: string) => (entry: { id: string; technical_name: string }) =>
  entry.technical_name === idOrName || entry.id === idOrName;
/** The backend resolves each segment by `technical_name = :name OR id = :id` (`R2Dbc*RepositoryAdapterImpl`). */
const strip = <T extends Record<string, unknown>>(entry: T, ...keys: string[]) =>
  Object.fromEntries(Object.entries(entry).filter(([key]) => !keys.includes(key)));

let sequence = 0;
const newId = () => `00000000-0000-4000-8000-${String(++sequence).padStart(12, '0')}`;

/** Normalizes an S3 prefix: `''` for the root, otherwise ending with `/`, never starting with `/`. */
export function prefixOf(path: string | null | undefined): string {
  const trimmed = (path ?? '').replace(/^\/+/u, '');
  if (!trimmed) return '';
  return trimmed.endsWith('/') ? trimmed : `${trimmed}/`;
}

export const dataDb = {
  // --- buckets ---------------------------------------------------------------
  buckets: (tenant?: string | null): MockBucket[] => (empty(tenant) ? [] : state.buckets),
  bucket: (bucketId: string) => state.buckets.find((bucket) => bucket.id === bucketId),
  /**
   * The backend's `getChildren`: `listObjectsV2(prefix, delimiter '/')`, the OBJECTS first then the
   * common prefixes (`S3BucketStorageAdapter`, `Flux.merge(contents, commonPrefixes)`). A
   * directory has as `name` its last segment WITH the trailing slash, and no metadata.
   */
  children: (bucketId: string, path: string): MockFile[] => {
    const prefix = prefixOf(path);
    const files: MockFile[] = [];
    const directories = new Set<string>();
    for (const object of state.objects[bucketId] ?? []) {
      if (!object.key.startsWith(prefix)) continue;
      const rest = object.key.slice(prefix.length);
      const slash = rest.indexOf('/');
      if (slash >= 0) {
        directories.add(`${prefix}${rest.slice(0, slash + 1)}`);
        continue;
      }
      files.push({
        directory: false,
        name: rest,
        path: object.key,
        metadata: {
          key: object.key,
          size: object.size,
          last_modified: object.lastModified,
          content_type: object.contentType,
        },
      });
    }
    return [
      ...files,
      ...[...directories].map((directory) => ({
        directory: true,
        name: directory.slice(prefix.length),
        path: directory,
      })),
    ];
  },
  /**
   * `createBucket` (2026-10-23): a declared `S3Uri`. The keys are NOT kept: the backend stores
   * them in the vault and keeps only the secret ids, which the console never reads.
   */
  createBucket: (input: {
    name: string;
    description?: string;
    labels?: Record<string, string>;
    uri: MockBucketUri;
  }): MockBucket => {
    const now = new Date().toISOString();
    const bucket: MockBucket = {
      id: newId(),
      name: input.name,
      scope: 'user',
      locked: false,
      uri: {
        type: input.uri.type,
        path: input.uri.path,
        ...(input.uri.endpoint ? { endpoint: input.uri.endpoint } : {}),
        ...(input.uri.region ? { region: input.uri.region } : {}),
      },
      created: now,
      updated: now,
      ...(input.description ? { description: input.description } : {}),
      ...(input.labels ? { labels: input.labels } : {}),
    };
    state.buckets.push(bucket);
    state.objects[bucket.id] = [];
    return bucket;
  },
  /**
   * `updateBucket`: JSON Patch on a copy. URI type and `uri.path` immutable (400
   * `BUCKET_IMMUTABLE`, `BucketManager#checkImmutableUri`).
   */
  patchBucket: (bucketId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const index = state.buckets.findIndex((bucket) => bucket.id === bucketId);
    const current = state.buckets[index];
    if (!current) return undefined;
    const next = structuredClone(current) as unknown as Record<string, unknown>;
    for (const operation of operations) applyPatch(next, operation);
    const patched = next as unknown as MockBucket;
    if (
      patched.id !== current.id ||
      patched.uri?.type !== current.uri.type ||
      patched.uri?.path !== current.uri.path
    )
      return 'immutable' as const;
    if (!patched.name) return 'name' as const;
    const saved = { ...patched, updated: new Date().toISOString() };
    state.buckets[index] = saved;
    return saved;
  },
  deleteBucket: (bucketId: string): boolean => {
    const before = state.buckets.length;
    state.buckets = state.buckets.filter((bucket) => bucket.id !== bucketId);
    delete state.objects[bucketId];
    return state.buckets.length < before;
  },
  object: (bucketId: string, path: string) =>
    (state.objects[bucketId] ?? []).find((object) => object.key === path.replace(/^\/+/u, '')),
  /** `uploadFile`: each part becomes the object `<prefix>/<file name>`. */
  upload: (bucketId: string, path: string, files: { name: string; size: number; type: string }[]) => {
    const prefix = prefixOf(path);
    const objects = (state.objects[bucketId] ??= []);
    for (const file of files) {
      const key = `${prefix}${file.name}`;
      const stored: StoredObject = {
        key,
        size: file.size,
        contentType: file.type || 'application/octet-stream',
        lastModified: new Date().toISOString(),
      };
      const index = objects.findIndex((object) => object.key === key);
      if (index >= 0) objects[index] = stored;
      else objects.push(stored);
    }
  },
  deleteObjects: (bucketId: string, paths: string[]) => {
    const keys = new Set(paths.map((path) => path.replace(/^\/+/u, '')));
    state.objects[bucketId] = (state.objects[bucketId] ?? []).filter((object) => !keys.has(object.key));
  },

  // --- catalogue ------------------------------------------------------------
  layers: (tenant?: string | null): MockLayer[] => (empty(tenant) ? [] : state.layers),
  layer: (idOrName: string) => state.layers.find(byName(idOrName)),
  databases: (layer: MockLayer) =>
    state.databases.filter((database) => database.layer === layer.technical_name).map(publicDatabase),
  database: (layer: MockLayer, idOrName: string) =>
    state.databases.find((database) => database.layer === layer.technical_name && byName(idOrName)(database)),
  tables: (database: MockDatabase) =>
    state.tables
      .filter((table) => table.layer === database.layer && table.database === database.technical_name)
      .map(publicTable),
  table: (database: MockDatabase, idOrName: string) =>
    state.tables.find(
      (table) =>
        table.layer === database.layer &&
        table.database === database.technical_name &&
        byName(idOrName)(table),
    ),
  fields: (table: MockTable) =>
    state.fields
      .filter(
        (field) =>
          field.layer === table.layer &&
          field.database === table.database &&
          field.table === table.technical_name,
      )
      .map(publicField),
  field: (table: MockTable, idOrName: string) =>
    state.fields.find(
      (field) =>
        field.layer === table.layer &&
        field.database === table.database &&
        field.table === table.technical_name &&
        byName(idOrName)(field),
    ),
  createLayer: (input: Partial<MockLayer>): MockLayer => {
    const now = new Date().toISOString();
    const layer: MockLayer = {
      ...catalogEntry(input),
      id: newId(),
      created: now,
      updated: now,
    };
    state.layers.push(layer);
    return layer;
  },
  createDatabase: (layer: MockLayer, input: Partial<MockDatabase>) => {
    const now = new Date().toISOString();
    const database: MockDatabase = {
      ...catalogEntry(input),
      id: newId(),
      created: now,
      updated: now,
      layer: layer.technical_name,
    };
    state.databases.push(database);
    return publicDatabase(database);
  },
  createTable: (database: MockDatabase, input: Partial<MockTable>) => {
    const now = new Date().toISOString();
    const table: MockTable = {
      ...catalogEntry(input),
      ...(input.uri ? { uri: input.uri } : {}),
      ...(input.type ? { type: input.type } : {}),
      ...(input.format ? { format: input.format } : {}),
      id: newId(),
      created: now,
      updated: now,
      layer: database.layer,
      database: database.technical_name,
    };
    state.tables.push(table);
    return publicTable(table);
  },
  createField: (table: MockTable, input: Partial<MockField>) => {
    const now = new Date().toISOString();
    const field: MockField = {
      ...catalogEntry(input),
      type: input.type ?? 'string',
      nullable: input.nullable ?? true,
      id: newId(),
      created: now,
      updated: now,
      layer: table.layer,
      database: table.database,
      table: table.technical_name,
    };
    state.fields.push(field);
    return publicField(field);
  },
  /** `PATCH` of a catalog entry: the reduced JSON Patch of `db.ts`, then `updated`. */
  patch: <T extends CatalogBase>(entry: T, operations: { op: string; path: string; value?: unknown }[]) => {
    for (const operation of operations) applyPatch(entry as unknown as Record<string, unknown>, operation);
    entry.updated = new Date().toISOString();
    return entry;
  },
  /** Cascade deletion, like `ON DELETE CASCADE` on `s_meta`: a layer takes its databases with it. */
  deleteLayer: (layer: MockLayer) => {
    state.layers = state.layers.filter((entry) => entry.id !== layer.id);
    state.databases = state.databases.filter((entry) => entry.layer !== layer.technical_name);
    state.tables = state.tables.filter((entry) => entry.layer !== layer.technical_name);
    state.fields = state.fields.filter((entry) => entry.layer !== layer.technical_name);
  },
  deleteDatabase: (database: MockDatabase) => {
    const same = (entry: { layer: string; database: string }) =>
      entry.layer === database.layer && entry.database === database.technical_name;
    state.databases = state.databases.filter((entry) => entry.id !== database.id);
    state.tables = state.tables.filter((entry) => !same(entry));
    state.fields = state.fields.filter((entry) => !same(entry));
  },
  deleteTable: (table: MockTable) => {
    state.tables = state.tables.filter((entry) => entry.id !== table.id);
    state.fields = state.fields.filter(
      (entry) =>
        !(
          entry.layer === table.layer &&
          entry.database === table.database &&
          entry.table === table.technical_name
        ),
    );
  },
  deleteField: (field: MockField) => {
    state.fields = state.fields.filter((entry) => entry.id !== field.id);
  },
  publicDatabase,
  publicTable,
  publicField,
  /** All the tables and all the fields, with their attachment keys (governance: search, glossary). */
  allTables: (): MockTable[] => state.tables,
  allFields: (): MockField[] => state.fields,
  // --- warehouses -----------------------------------------------------------
  warehouses: (
    tenant: string | null | undefined,
    pageNumber: number,
    size: number,
  ): ContractPage<MockDataWarehouse> => {
    // A managed database starting up becomes "running" on read, in the list as in the detail.
    for (const warehouse of state.warehouses) dataDb.warehouse(warehouse.id);
    return page(empty(tenant) ? [] : state.warehouses, pageNumber, size);
  },
  warehouse: (warehouseId: string) => {
    const warehouse = state.warehouses.find((item) => item.id === warehouseId);
    const since = state.starting[warehouseId];
    if (
      warehouse &&
      warehouse.status === 'starting' &&
      since !== undefined &&
      Date.now() - since >= MANAGED_START_MS
    ) {
      warehouse.status = 'running';
      delete state.starting[warehouseId];
    }
    return warehouse;
  },
  /**
   * `createDataWarehouse` of a MANAGED database (ADR 0100): what the server sets itself — host
   * `dw-<id>.<namespace>.svc`, engine port, database `graal` by default, volume `10Gi` by default, read-only
   * account, image version. It starts (`starting`), then becomes "running".
   */
  createManagedWarehouse: (
    input: {
      name: string;
      description?: string;
      labels?: Record<string, string>;
      infrastructure_id: string;
      options: MockDataWarehouse['options'];
    },
    namespace: string,
  ): MockDataWarehouse => {
    const now = new Date().toISOString();
    const id = newId();
    const engine = input.options.type;
    const warehouse: MockDataWarehouse = {
      id,
      name: input.name,
      type: 'managed',
      version: MANAGED_VERSIONS[engine] ?? 'unknown',
      options: {
        type: engine,
        host: `dw-${id.slice(-12)}.${namespace}.svc`,
        port: MANAGED_PORTS[engine] ?? 5432,
        database: input.options.database?.trim() || 'graal',
        instance_type: input.options.instance_type ?? '',
        storage_size: input.options.storage_size?.trim() || '10Gi',
        storage_class: input.options.storage_class ?? '',
      },
      username: 'graal_reader',
      owner: 'Camille Martin',
      infrastructure_id: input.infrastructure_id,
      status: 'starting',
      created: now,
      updated: now,
      ...(input.description ? { description: input.description } : {}),
      ...(input.labels ? { labels: input.labels } : {}),
    };
    state.warehouses.push(warehouse);
    state.starting[id] = Date.now();
    return warehouse;
  },
  /**
   * DEDICATED Trino (ADR 0100 lot 2, ADR 0104): coordinator `dw-…` in the namespace of the infrastructure, HTTPS
   * 8443, read-only account set by the server; one worker by default, like the backend's `workersOf`.
   */
  createDedicatedTrino: (
    input: {
      name: string;
      description?: string;
      labels?: Record<string, string>;
      infrastructure_id: string;
      options: MockDataWarehouse['options'];
    },
    namespace: string,
  ): MockDataWarehouse => {
    const now = new Date().toISOString();
    const id = newId();
    const warehouse: MockDataWarehouse = {
      id,
      name: input.name,
      type: 'managed',
      version: 'unknown',
      options: {
        type: 'trino',
        host: `dw-${id.slice(-12)}.${namespace}.svc`,
        port: 8443,
        instance_type: input.options.instance_type ?? '',
        number_workers: input.options.number_workers ?? 1,
      },
      username: 'graal_ro',
      owner: 'Camille Martin',
      infrastructure_id: input.infrastructure_id,
      status: 'starting',
      created: now,
      updated: now,
      ...(input.description ? { description: input.description } : {}),
      ...(input.labels ? { labels: input.labels } : {}),
    };
    state.warehouses.push(warehouse);
    state.starting[id] = Date.now();
    return warehouse;
  },
  /** `POST …/start` and `/stop`: replica 1 (start) or 0 (stop, volume kept). */
  powerWarehouse: (warehouseId: string, start: boolean): 'not-found' | 'not-managed' | 'ok' => {
    const warehouse = dataDb.warehouse(warehouseId);
    if (!warehouse) return 'not-found';
    if (!isMockManagedDatabase(warehouse) && !isMockDedicatedEngine(warehouse)) return 'not-managed';
    if (start) {
      if (warehouse.status !== 'running') {
        warehouse.status = 'starting';
        state.starting[warehouseId] = Date.now();
      }
    } else {
      warehouse.status = 'stopped';
      delete state.starting[warehouseId];
    }
    warehouse.updated = new Date().toISOString();
    return 'ok';
  },
  /** `POST …/rotate`: the engine restarts (`starting`), then runs again. */
  restartWarehouse: (warehouseId: string) => {
    const warehouse = dataDb.warehouse(warehouseId);
    if (!warehouse) return;
    warehouse.status = 'starting';
    warehouse.updated = new Date().toISOString();
    state.starting[warehouseId] = Date.now();
  },
  /**
   * The warehouse's `findTables`: the tables Trino sees in the tenant's Iceberg namespace
   * (those of the `iceberg` catalog still present in the engine), `{name}` only in the contract.
   */
  /**
   * `createDataWarehouse`: a Trino schema (engine version of the platform, in service) or an external
   * database (version `unknown`, like `DataWarehouseManager`). The password is NOT kept: the
   * backend stores it in the vault and keeps only the secret id.
   */
  createWarehouse: (input: {
    name: string;
    type: string;
    description?: string;
    labels?: Record<string, string>;
    username?: string;
    options: MockDataWarehouse['options'];
  }): MockDataWarehouse => {
    const now = new Date().toISOString();
    const warehouse: MockDataWarehouse = {
      id: newId(),
      name: input.name,
      type: input.type,
      version: input.type === 'managed' ? '483' : 'unknown',
      options: { ...input.options },
      owner: 'Camille Martin',
      status: 'running',
      created: now,
      updated: now,
      ...(input.description ? { description: input.description } : {}),
      ...(input.labels ? { labels: input.labels } : {}),
      ...(input.username ? { username: input.username } : {}),
    };
    state.warehouses.push(warehouse);
    return warehouse;
  },
  /** `updateDataWarehouse`: JSON Patch on a copy; `id`, `type` and the engine do not change. */
  patchWarehouse: (warehouseId: string, operations: { op: string; path: string; value?: unknown }[]) => {
    const index = state.warehouses.findIndex((warehouse) => warehouse.id === warehouseId);
    const current = state.warehouses[index];
    if (!current) return undefined;
    const next = structuredClone(current) as unknown as Record<string, unknown>;
    for (const operation of operations) applyPatch(next, operation);
    const patched = next as unknown as MockDataWarehouse;
    if (
      patched.id !== current.id ||
      patched.type !== current.type ||
      patched.options?.type !== current.options.type
    )
      return 'immutable' as const;
    if (!patched.name) return 'name' as const;
    const saved = { ...patched, updated: new Date().toISOString() };
    state.warehouses[index] = saved;
    return saved;
  },
  deleteWarehouse: (warehouseId: string): boolean => {
    const before = state.warehouses.length;
    state.warehouses = state.warehouses.filter((warehouse) => warehouse.id !== warehouseId);
    return state.warehouses.length < before;
  },
  warehouseTables: (warehouseId: string): { name: string }[] =>
    warehouseId === 'dwh_trino_conso'
      ? // Dedicated Trino serving the lake: the server gives the name to write in a query, catalog in front.
        state.tables
          .filter((table) => table.engine && table.status !== 'dropped')
          .map(({ engine }) => ({ name: `${engine!.catalog}.${engine!.namespace}.${engine!.name}` }))
      : warehouseId === 'dwh_pg_managed'
        ? // Managed database without a declared schema: the server qualifies "schema.table" (JdbcDataWarehouseSqlAdapter#findTables).
          MANAGED_TABLES.map((table) => ({ name: table }))
        : [],
  warehouseChanges: (warehouseId: string, pageNumber: number, size: number): ContractPage<MockChange> =>
    page(warehouseId === 'dwh_trino_conso' ? SEED_CHANGES : [], pageNumber, size),
  warehouseLogs: (warehouseId: string): MockLogEntry[] =>
    dataDb.warehouse(warehouseId)?.status === 'running' ? WAREHOUSE_LOGS : [],
  /**
   * SQL query (`queryDataWarehouse`, ADR 0020 §5). Frozen response: the average temperature per
   * region of the demo Iceberg table, paginated like the server (`page`, `limit`, `truncated`).
   */
  query: (sql: string, limit: number, pageNumber = 0): MockQueryResult => {
    if (/^\s*show\s+columns\b/iu.test(sql)) {
      const rows: unknown[][] = [
        ['id', 'bigint', 'not null', ''],
        ['libelle', 'text', '', ''],
        ['value', 'double precision', '', ''],
        ['created_at', 'timestamp', '', ''],
      ];
      return {
        columns: [
          { name: 'Column', type: 'varchar' },
          { name: 'Type', type: 'varchar' },
          { name: 'Extra', type: 'varchar' },
          { name: 'Comment', type: 'varchar' },
        ],
        rows,
        truncated: false,
        page: 0,
        size: rows.length,
        elapsed_ms: 8,
      };
    }
    if (/^\s*select\s+\*\s+from\s+"/iu.test(sql)) {
      // Preview of a table: 130 rows, enough to go through three pages of 50.
      const total = 130;
      const from = Math.max(0, pageNumber) * Math.max(1, limit);
      const rows: unknown[][] = [];
      for (let id = from + 1; id <= Math.min(total, from + Math.max(0, limit)); id += 1)
        rows.push([id, `row ${id}`, Math.round(id * 3.7 * 100) / 100, '2026-11-05T08:00:00']);
      return {
        columns: [
          { name: 'id', type: 'bigint' },
          { name: 'libelle', type: 'text' },
          { name: 'value', type: 'double precision' },
          { name: 'created_at', type: 'timestamp' },
        ],
        rows,
        truncated: total > from + limit,
        page: pageNumber,
        size: limit,
        elapsed_ms: 12,
      };
    }
    const rows: unknown[][] = [
      ['Bretagne', 2557, 12.4],
      ['Grand Est', 2557, 11.1],
      ['Île-de-France', 2557, 12.8],
      ['Occitanie', 2557, 15.2],
    ];
    const from = Math.max(0, pageNumber) * Math.max(1, limit);
    return {
      columns: [
        { name: 'region', type: 'varchar' },
        { name: 'days', type: 'bigint' },
        { name: 'tmoy', type: 'double' },
      ],
      rows: rows.slice(from, from + Math.max(0, limit)),
      truncated: rows.length > from + limit,
      page: pageNumber,
      size: limit,
      elapsed_ms: 20 + (sql.length % 400),
    };
  },
};

function catalogEntry(input: Partial<CatalogBase>): Omit<CatalogBase, 'id' | 'created' | 'updated'> {
  return {
    technical_name: String(input.technical_name ?? ''),
    name: String(input.name ?? input.technical_name ?? ''),
    ...(input.description ? { description: input.description } : {}),
  };
}

/** The attachment keys (`layer`, `database`, `table`) are internal to the mock: never returned. */
function publicDatabase(database: MockDatabase) {
  return strip(database, 'layer');
}
function publicTable(table: MockTable) {
  return strip(table, 'layer', 'database');
}
function publicField(field: MockField) {
  return strip(field, 'layer', 'database', 'table');
}
