// SPDX-License-Identifier: Apache-2.0
/**
 * MSW state of lot **L07**: a project's data connections (test, inspection), lineage
 * (datasets, graph, OpenLineage events of a run), quality reports, catalog search and
 * per-step preview of a low-code job. Shapes of the backend contract (`merged.yaml`, tags `connection`,
 * `lineage`, `table`), validated by `handlers.contract.test.ts` (cases of `handlers.contract.l07.ts`).
 *
 * No timer: a preview becomes `running` at the first re-read, `complete` at the next —
 * replayable identically in a test as in a smoke test.
 *
 * No secret value: a connection NAMES its secret (`secret_id`), that of `access-db.ts`, which
 * carries the labels `graal.systems/project` and `lowcode-host` required by `DataConnectionManager#bound`.
 */
import { NOW, JOBS } from '@/features/design-lab/fixtures';
import { applyPatch, MOCK_PROJECT_ID } from './db';
import { k2Seeded } from './kerberos-k2-mode';

const at = (days: number, minutes = 0) =>
  new Date(NOW.getTime() - days * 86_400_000 - minutes * 60_000).toISOString();

// --- connections -------------------------------------------------------------

export type MockConnection = {
  id: string;
  name: string;
  description?: string;
  type: string;
  project_id: string;
  host?: string;
  port?: number;
  database?: string;
  schema?: string;
  username?: string;
  secret_id?: string;
  bucket_id?: string;
  base_url?: string;
  path?: string;
  host_key?: string;
  ssl_mode?: string;
  auth_type?: string;
  auth_header?: string;
  token_url?: string;
  client_id?: string;
  scope?: string;
  token_subject?: string;
  rpc_port?: number;
  /** ADR 0105/0114: the old Kerberos mode (deprecated) and the pointed-to identity (K2). */
  kerberos_principal?: string;
  kerberos_kdcs?: string[];
  kerberos_service_principal?: string;
  kerberos_managed?: boolean;
  kerberos_identity_id?: string;
  /** ADR 0108: the pointed-to managed resource, and the platform connection. */
  data_warehouse_id?: string;
  stream_id?: string;
  /** ADR 0120: the MANAGED store (neo4j, qdrant, milvus, opensearch) the connection points to. */
  data_store_id?: string;
  managed?: boolean;
  owner: string;
  created: string;
  updated: string;
};

/** The fingerprint that the mock's SFTP server "presents" (OpenSSH, SHA256). */
export const SFTP_HOST_KEY = 'SHA256:q3Vb8m0Z5xR1yTqk2pLw7nE4sA9cD6fH0jK3uV5iO2g';

function seedConnections(): MockConnection[] {
  return [
    {
      id: 'cnx_pg_conso',
      name: 'pg-conso',
      description: 'Distributor’s hourly consumption database (read-only).',
      type: 'postgresql',
      project_id: MOCK_PROJECT_ID,
      host: 'pg-conso.energie-demo.internal',
      port: 5432,
      database: 'conso',
      schema: 'public',
      username: 'reader',
      secret_id: 'pg-conso-reader',
      ssl_mode: 'require',
      owner: 'Camille Martin',
      created: at(20),
      updated: at(4),
    },
    {
      id: 'cnx_sftp_meteo',
      name: 'sftp-meteo',
      description: 'SFTP drop of Météo-France’s seasonal normals.',
      type: 'sftp',
      project_id: MOCK_PROJECT_ID,
      host: 'sftp.meteo.example.fr',
      port: 22,
      username: 'graal',
      secret_id: 'sftp-meteo',
      path: '/depot',
      owner: 'Awa Diop',
      created: at(12),
      updated: at(12),
    },
    {
      id: 'cnx_s3_energie',
      name: 's3-energie',
      description: 'The demo bucket, prefix raw/.',
      type: 's3',
      project_id: MOCK_PROJECT_ID,
      bucket_id: 'bkt_energie_demo',
      path: 'raw/',
      owner: 'Camille Martin',
      created: at(9),
      updated: at(9),
    },
    {
      id: 'cnx_api_odre',
      name: 'api-odre',
      description: 'Public ODRÉ API (Opendatasoft), regional éCO2mix.',
      type: 'http',
      project_id: MOCK_PROJECT_ID,
      base_url: 'https://odre.opendatasoft.com',
      path: '/api/explore/v2.1/catalog/datasets/eco2mix-regional-cons-def/records?limit=20',
      auth_type: 'none',
      owner: 'Léo Nguyen',
      created: at(6),
      updated: at(6),
    },
    // ADR 0108: the connection graal created for the MANAGED PostgreSQL database `dwh_pg_managed` (`data-db.ts`).
    {
      id: 'cnx_pg_referentiel',
      name: 'referentiel-pg',
      description: 'data warehouse referentiel-pg',
      type: 'postgresql',
      project_id: MOCK_PROJECT_ID,
      host: 'dw-5f1c0a9e2b7d.graal-warehouses.svc',
      port: 5432,
      database: 'referentiel',
      username: 'graal_ro',
      secret_id: 'cnx-referentiel-graal',
      ssl_mode: 'require',
      data_warehouse_id: 'dwh_pg_managed',
      managed: true,
      owner: 'Camille Martin',
      created: at(6),
      updated: at(6),
    },
    {
      id: 'cnx_hdfs_lac',
      name: 'hdfs-lac',
      description: 'Legacy Hadoop lake (WebHDFS), read during the migration.',
      type: 'hdfs',
      project_id: MOCK_PROJECT_ID,
      host: 'namenode.lac.internal',
      port: 9870,
      rpc_port: 8020,
      username: 'graal',
      path: '/data',
      owner: 'Camille Martin',
      created: at(30),
      updated: at(30),
    },
    // ADR 0114, K2 (`graal.mock.kerberos-k2 = demo`): an HDFS connection that POINTS to a Kerberos identity, and a
    // Hive metastore in the OLD mode (principal, KDC and keytab on the connection), to be converted.
    ...(k2Seeded()
      ? [
          {
            id: 'cnx_hdfs_ad',
            name: 'hdfs-ad',
            description: 'Management HDFS, kerberized by the Active Directory directory.',
            type: 'hdfs',
            project_id: MOCK_PROJECT_ID,
            host: 'namenode.ad.energie.fr',
            port: 9870,
            kerberos_identity_id: 'kid_svc_graal',
            kerberos_service_principal: 'nn/_HOST@AD.ENERGIE.FR',
            path: '/data',
            owner: 'Camille Martin',
            created: at(8),
            updated: at(8),
          },
          {
            id: 'cnx_hive_ad',
            name: 'hive-ad',
            description: 'Management Hive metastore (old Kerberos mode).',
            type: 'hive-metastore',
            project_id: MOCK_PROJECT_ID,
            host: 'hms.ad.energie.fr',
            port: 9083,
            kerberos_principal: 'svc-hive@AD.ENERGIE.FR',
            kerberos_kdcs: ['dc1.ad.energie.fr'],
            secret_id: 'krb-hive-keytab',
            owner: 'Camille Martin',
            created: at(20),
            updated: at(20),
          },
        ]
      : []),
    // ADR 0120: the connections graal created for the MANAGED stores of project `prj_meteo`
    // (`datastore-handlers.ts`). Their type is the engine name, which the contract's `DataConnection.type`
    // enumeration does not know yet: no contract case lists the connections of `prj_meteo`.
    ...DATASTORE_CONNECTIONS.map((connection): MockConnection => ({
      ...connection,
      project_id: 'prj_meteo',
      managed: true,
      owner: 'Awa Diop',
      created: at(4),
      updated: at(4),
    })),
    // Project `prj_reseau`: the connections SHARED by the extractions of the `c360-refresh` workflow
    // (`MOCK_C360_WORKFLOW_ID`, `db.ts`), the shape of the graph judged "chaotic" in production on 2026-11-07.
    ...C360_CONNECTIONS.map((connection): MockConnection => ({
      ...connection,
      project_id: 'prj_reseau',
      owner: 'Camille Martin',
      created: at(8),
      updated: at(8),
    })),
  ];
}

/**
 * Managed connections of the stores `ds_qdrant_docs`, `ds_neo4j_reseau` and `ds_ecphoria_corpus` (ADR 0120,
 * `datastore-handlers.ts`).
 */
export const DATASTORE_CONNECTIONS: Omit<MockConnection, 'project_id' | 'owner' | 'created' | 'updated'>[] = [
  {
    id: '0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061',
    name: 'embeddings-docs',
    description: 'data store embeddings-docs',
    type: 'qdrant',
    host: 'ds-6c1e0b5f7a2d.graal-warehouses.svc',
    port: 6333,
    // Security review of 2026-11-14: the connection of a managed store carries NO secret (accounts held by
    // graal-api, handed to the runs through their identity), like the backend (`ManagedConnections`).
    data_store_id: 'ds_qdrant_docs',
  },
  {
    id: '7f3a2b10-4c5d-4e6f-8a9b-0c1d2e3f4a5b',
    name: 'graph-reseau',
    description: 'data store graph-reseau',
    type: 'neo4j',
    host: 'ds-0a7d3e9b1c5f.graal-warehouses.svc',
    port: 7473,
    data_store_id: 'ds_neo4j_reseau',
  },
  {
    id: '5b8c1d2e-3f4a-4b6c-9d0e-1f2a3b4c5d6e',
    name: 'corpus-memory',
    description: 'data store corpus-memory',
    type: 'ecphoria',
    host: 'ds-3d9a41c7e0b2.graal-warehouses.svc',
    port: 8432,
    data_store_id: 'ds_ecphoria_corpus',
  },
];

/**
 * The connections of the `c360-refresh` workflow, named as in production (`c360-<host with dashes>`):
 * seven sources (five APIs, two of them with OAuth, and the IRIS database), the database dlt writes and the one
 * dbt re-reads.
 */
const C360_CONNECTIONS: Omit<MockConnection, 'project_id' | 'owner' | 'created' | 'updated'>[] = [
  {
    id: 'cnx_c360_boond',
    name: 'c360-ui-boondmanager-com',
    type: 'http',
    base_url: 'https://ui.boondmanager.example.fr',
    auth_type: 'header',
    auth_header: 'X-Jwt-Client-Boondmanager',
  },
  {
    id: 'cnx_c360_pennylane',
    name: 'c360-app-pennylane-com-france',
    type: 'http',
    base_url: 'https://app.pennylane.example.fr',
    auth_type: 'bearer',
  },
  {
    id: 'cnx_c360_ga',
    name: 'c360-analyticsdata-googleapis-com',
    type: 'http',
    base_url: 'https://analyticsdata.googleapis.example.fr',
    auth_type: 'oauth2-jwt-bearer',
    token_url: 'https://oauth2.googleapis.example.fr/token',
    client_id: 'c360-extract@client360.iam.example.fr',
    scope: 'https://www.googleapis.com/auth/analytics.readonly',
  },
  {
    id: 'cnx_c360_entra',
    name: 'c360-login-microsoftonline-com',
    type: 'http',
    base_url: 'https://graph.microsoft.example.fr',
    auth_type: 'oauth2-client-credentials',
    token_url: 'https://login.microsoftonline.example.fr/client360/oauth2/v2.0/token',
    client_id: 'c360-extract',
    scope: 'https://graph.microsoft.com/.default',
  },
  {
    id: 'cnx_c360_webflow',
    name: 'c360-api-webflow-com',
    type: 'http',
    base_url: 'https://api.webflow.example.fr',
    auth_type: 'bearer',
  },
  {
    id: 'cnx_c360_linkedin',
    name: 'c360-api-linkedin-com',
    type: 'http',
    base_url: 'https://api.linkedin.example.fr',
    auth_type: 'bearer',
  },
  {
    id: 'cnx_c360_iris',
    name: 'c360-iris',
    type: 'postgresql',
    host: 'iris-pg.iris.svc.cluster.local',
    port: 5432,
    database: 'iris',
    username: 'acl_reader',
    ssl_mode: 'require',
  },
  {
    id: 'cnx_c360_base_dlt',
    name: 'c360-base-dlt',
    type: 'postgresql',
    host: 'pg-c360.reseau.internal',
    port: 5432,
    database: 'analytics',
    username: 'dlt',
    ssl_mode: 'require',
  },
  {
    id: 'cnx_c360_base',
    name: 'c360-base',
    type: 'postgresql',
    host: 'pg-c360.reseau.internal',
    port: 5432,
    database: 'analytics',
    username: 'dbt',
    ssl_mode: 'require',
  },
];

// --- inspection -------------------------------------------------------------

type Inspection = {
  object?: string;
  format?: string;
  objects: { name: string; kind: 'table' | 'view' | 'file' | 'directory'; size?: number }[];
  columns: { name: string; type: string; nullable: boolean }[];
  rows: unknown[][];
  truncated: boolean;
  elapsed_ms: number;
};

const REGIONS: [string, string][] = [
  ['11', 'Île-de-France'],
  ['53', 'Bretagne'],
  ['84', 'Auvergne-Rhône-Alpes'],
  ['93', 'Provence-Alpes-Côte d’Azur'],
];

const CONSUMPTION_COLUMNS = [
  { name: 'code_insee_region', type: 'varchar', nullable: false },
  { name: 'horodatage', type: 'timestamptz', nullable: false },
  { name: 'consommation_mw', type: 'numeric', nullable: true },
  { name: 'nature', type: 'varchar', nullable: false },
];

/** The demonstration table has 120 rows: enough to paginate the preview (additive offset of the contract). */
export const CONSUMPTION_ROW_COUNT = 120;

function consumptionRows(limit: number, offset = 0): unknown[][] {
  const count = Math.max(0, Math.min(limit, CONSUMPTION_ROW_COUNT - offset));
  return Array.from({ length: count }, (_, position) => {
    const index = offset + position;
    const [code] = REGIONS[index % REGIONS.length]!;
    const hour = String(index % 24).padStart(2, '0');
    const day = String(9 + Math.floor(index / 24)).padStart(2, '0');
    return [code, `2026-10-${day}T${hour}:00:00Z`, 5_120 + index * 137.5, 'Consolidated'];
  });
}

const NORMALS_COLUMNS = [
  { name: 'station', type: 'string', nullable: false },
  { name: 'mois', type: 'int64', nullable: false },
  { name: 'tmoy_normale', type: 'double', nullable: true },
];

function normalsRows(limit: number): unknown[][] {
  return Array.from({ length: Math.min(limit, 12) }, (_, index) => [
    ['PARIS-MONTSOURIS', 'RENNES-ST JACQUES', 'LYON-BRON', 'MARIGNANE'][index % 4],
    (index % 12) + 1,
    Math.round((4.9 + index * 1.6) * 10) / 10,
  ]);
}

/**
 * `POST …/inspect`. Without an object (or a folder ending in `/`): the list; with an object: its
 * columns and first rows. Returns `undefined` for an unknown object (→ 400 in the handler).
 */
export function inspect(
  connection: MockConnection,
  object: string | undefined,
  limit: number,
  offset = 0,
): Inspection | undefined {
  const base = { objects: [], columns: [], rows: [], truncated: false, elapsed_ms: 38 } satisfies Inspection;
  switch (connection.type) {
    case 'postgresql':
    case 'mysql':
    case 'mariadb':
    case 'sqlserver':
    case 'oracle': {
      if (!object)
        return {
          ...base,
          objects: [
            { name: 'public.consommation_hourly', kind: 'table' },
            { name: 'public.regions', kind: 'table' },
            { name: 'public.v_conso_monthly', kind: 'view' },
          ],
        };
      if (object === 'public.consommation_hourly' || object === 'consommation_hourly')
        return {
          ...base,
          object,
          columns: CONSUMPTION_COLUMNS,
          rows: consumptionRows(limit, offset),
          truncated: offset + limit < CONSUMPTION_ROW_COUNT,
        };
      if (object === 'public.regions' || object === 'regions')
        return {
          ...base,
          object,
          columns: [
            { name: 'code_insee_region', type: 'varchar', nullable: false },
            { name: 'libelle', type: 'varchar', nullable: false },
          ],
          rows: REGIONS.slice(0, limit),
        };
      if (object === 'public.v_conso_monthly')
        return {
          ...base,
          object,
          columns: [
            { name: 'code_insee_region', type: 'varchar', nullable: false },
            { name: 'mois', type: 'date', nullable: false },
            { name: 'consommation_mw', type: 'numeric', nullable: true },
          ],
          rows: REGIONS.slice(0, limit).map(([code], index) => [code, '2026-09-01', 4_800 + index * 410]),
        };
      return undefined;
    }
    case 'sftp':
    case 'hdfs':
    case 's3': {
      const tree: Record<string, Inspection['objects']> = {
        '': [
          { name: 'normales/', kind: 'directory' },
          { name: 'LISEZMOI.txt', kind: 'file', size: 1_204 },
        ],
        'normales/': [
          { name: 'normales_1991_2020.csv', kind: 'file', size: 18_342 },
          { name: 'stations.json', kind: 'file', size: 2_210 },
        ],
      };
      const folder = object ?? '';
      if (folder === '' || folder.endsWith('/')) {
        const entries = tree[folder];
        return entries ? { ...base, ...(object ? { object } : {}), objects: entries } : undefined;
      }
      if (folder === 'normales/normales_1991_2020.csv')
        return { ...base, object, format: 'csv', columns: NORMALS_COLUMNS, rows: normalsRows(limit) };
      if (folder === 'normales/stations.json')
        return {
          ...base,
          object,
          format: 'json',
          columns: [
            { name: 'id', type: 'string', nullable: false },
            { name: 'nom', type: 'string', nullable: false },
          ],
          rows: [
            ['75114001', 'PARIS-MONTSOURIS'],
            ['35281001', 'RENNES-ST JACQUES'],
          ].slice(0, limit),
        };
      if (folder === 'LISEZMOI.txt') return { ...base, object, format: 'text', columns: [], rows: [] };
      return undefined;
    }
    case 'http':
      // The default preview path (`path`) or the requested one: a flattened JSON.
      return {
        ...base,
        object: object ?? connection.path ?? '/',
        format: 'json',
        columns: [
          { name: 'code_insee_region', type: 'string', nullable: true },
          { name: 'date', type: 'string', nullable: true },
          { name: 'consommation', type: 'int64', nullable: true },
        ],
        rows: REGIONS.slice(0, limit).map(([code], index) => [code, '2026-10-09', 5_100 + index * 220]),
        elapsed_ms: 212,
      };
    default:
      return undefined;
  }
}

/** `POST …/test`. A failure is a result. SFTP without a pinned fingerprint: the observed fingerprint. */
export function testResult(connection: MockConnection) {
  switch (connection.type) {
    case 'sftp':
      return connection.host_key
        ? connection.host_key === SFTP_HOST_KEY
          ? { ok: true, latency_ms: 84, message: 'authenticated', server: 'SSH-2.0-OpenSSH_9.6' }
          : { ok: false, latency_ms: 61, message: 'host key mismatch', host_key: SFTP_HOST_KEY }
        : { ok: false, latency_ms: 57, message: 'host key not pinned', host_key: SFTP_HOST_KEY };
    case 's3':
      return { ok: true, latency_ms: 12, message: 'bucket reachable', server: 's3' };
    case 'http':
      return { ok: true, latency_ms: 214, message: 'HTTP 200', server: 'nginx' };
    case 'hdfs':
      return { ok: false, latency_ms: 3_001, message: 'connection timed out' };
    default:
      return { ok: true, latency_ms: 23, message: 'connected', server: 'PostgreSQL 17.6' };
  }
}

// --- lineage ----------------------------------------------------------------

const S3 = 's3://energie-demo';
const PG = 'postgresql://pg-conso.energie-demo.internal:5432';

/** The seed's low-code job (`data-quality-pipeline`) and its last run. */
export const LINEAGE_JOB = JOBS.find((job) => job.type === 'lowcode')!;
export const LINEAGE_RUN_ID = `run_${LINEAGE_JOB.id.slice(4)}_${LINEAGE_JOB.lastRunNumber}`;

type Dataset = {
  namespace: string;
  name: string;
  fields: { name: string; type: string }[];
  last_run_id: string;
  last_job_id: string;
  last_project_id: string;
  quality_status: 'passed' | 'warning' | 'failed' | 'unknown';
  last_seen: string;
};

const DATASETS: Dataset[] = [
  {
    namespace: S3,
    name: 'curated/conso_temperature',
    fields: [
      { name: 'code_insee_region', type: 'string' },
      { name: 'annee', type: 'int32' },
      { name: 'mois', type: 'int32' },
      { name: 'consommation_mw', type: 'double' },
      { name: 'tmoy', type: 'double' },
    ],
    last_run_id: LINEAGE_RUN_ID,
    last_job_id: LINEAGE_JOB.id,
    last_project_id: MOCK_PROJECT_ID,
    quality_status: 'warning',
    last_seen: at(0, 90),
  },
  {
    namespace: S3,
    name: 'raw/eco2mix',
    fields: [
      { name: 'code_insee_region', type: 'string' },
      { name: 'date', type: 'date' },
      { name: 'consommation', type: 'double' },
    ],
    last_run_id: LINEAGE_RUN_ID,
    last_job_id: LINEAGE_JOB.id,
    last_project_id: MOCK_PROJECT_ID,
    quality_status: 'unknown',
    last_seen: at(0, 92),
  },
  {
    namespace: S3,
    name: 'raw/temperature',
    fields: [
      { name: 'code_insee_region', type: 'string' },
      { name: 'date', type: 'date' },
      { name: 'tmoy', type: 'double' },
    ],
    last_run_id: LINEAGE_RUN_ID,
    last_job_id: LINEAGE_JOB.id,
    last_project_id: MOCK_PROJECT_ID,
    quality_status: 'unknown',
    last_seen: at(0, 92),
  },
  {
    namespace: PG,
    name: 'conso.public.regions',
    fields: [
      { name: 'code_insee_region', type: 'varchar' },
      { name: 'libelle', type: 'varchar' },
    ],
    last_run_id: LINEAGE_RUN_ID,
    last_job_id: LINEAGE_JOB.id,
    last_project_id: MOCK_PROJECT_ID,
    quality_status: 'passed',
    last_seen: at(0, 92),
  },
];

const datasetId = (dataset: { namespace: string; name: string }) =>
  `dataset:${dataset.namespace}|${dataset.name}`;
const JOB_NODE = `job:${LINEAGE_JOB.id}`;
const INPUTS = DATASETS.slice(1);
const OUTPUT = DATASETS[0]!;

export const lineageDb = {
  datasets: (search: string | null, limit: number): Dataset[] => {
    const needle = (search ?? '').toLowerCase();
    return DATASETS.filter(
      (dataset) =>
        !needle ||
        dataset.namespace.toLowerCase().includes(needle) ||
        dataset.name.toLowerCase().includes(needle) ||
        dataset.fields.some((field) => field.name.toLowerCase().includes(needle)),
    ).slice(0, limit);
  },
  graph: (namespace: string, name: string) => {
    const start = DATASETS.find((dataset) => dataset.namespace === namespace && dataset.name === name);
    if (!start) return undefined;
    const node = (dataset: Dataset) => ({
      id: datasetId(dataset),
      kind: 'dataset' as const,
      namespace: dataset.namespace,
      name: dataset.name,
      project_id: dataset.last_project_id,
      quality_status: dataset.quality_status,
    });
    // The whole seed dataset is linked by the same job: a single graph, whatever the starting point.
    return {
      nodes: [
        node(start),
        ...DATASETS.filter((dataset) => dataset !== start).map(node),
        { id: JOB_NODE, kind: 'job' as const, name: LINEAGE_JOB.name, project_id: MOCK_PROJECT_ID },
      ],
      edges: [
        ...INPUTS.map((dataset) => ({ from: datasetId(dataset), to: JOB_NODE })),
        { from: JOB_NODE, to: datasetId(OUTPUT) },
      ],
      columns: [
        {
          from_dataset: datasetId(DATASETS[1]!),
          from_field: 'code_insee_region',
          to_dataset: datasetId(OUTPUT),
          to_field: 'code_insee_region',
          transformation: 'IDENTITY',
        },
        {
          from_dataset: datasetId(DATASETS[1]!),
          from_field: 'consommation',
          to_dataset: datasetId(OUTPUT),
          to_field: 'consommation_mw',
          transformation: 'AGGREGATION avg',
        },
        {
          from_dataset: datasetId(DATASETS[1]!),
          from_field: 'date',
          to_dataset: datasetId(OUTPUT),
          to_field: 'annee',
          transformation: 'TRANSFORMATION year',
        },
        {
          from_dataset: datasetId(DATASETS[2]!),
          from_field: 'tmoy',
          to_dataset: datasetId(OUTPUT),
          to_field: 'tmoy',
          transformation: 'AGGREGATION avg',
        },
      ],
    };
  },
  /** OpenLineage RunEvents as the run printed them (START then COMPLETE). */
  runEvents: (runId: string) =>
    runId === LINEAGE_RUN_ID
      ? ['START', 'COMPLETE'].map((eventType, index) => ({
          eventType,
          eventTime: at(0, 95 - index * 3),
          producer: 'https://graal.systems/lowcode',
          schemaURL: 'https://openlineage.io/spec/2-0-2/OpenLineage.json#/definitions/RunEvent',
          run: { runId: '0192f4a1-7c3e-7b2d-9e1f-5a6b7c8d9e0f' },
          job: { namespace: 'graal', name: LINEAGE_JOB.name },
          inputs: INPUTS.map((dataset) => ({
            namespace: dataset.namespace,
            name: dataset.name,
            facets: { schema: { fields: dataset.fields } },
          })),
          outputs:
            eventType === 'COMPLETE'
              ? [
                  {
                    namespace: OUTPUT.namespace,
                    name: OUTPUT.name,
                    facets: { schema: { fields: OUTPUT.fields } },
                  },
                ]
              : [],
        }))
      : [],
  /** `RunQuality` of the low-code job run; the other runs have no report (404). */
  quality: (runId: string) =>
    runId === LINEAGE_RUN_ID
      ? {
          run_id: LINEAGE_RUN_ID,
          job_id: LINEAGE_JOB.id,
          project_id: MOCK_PROJECT_ID,
          status: 'warning',
          created: at(0, 92),
          report: {
            status: 'warning',
            checks: [
              {
                task_id: 'controles',
                check: 'not_null',
                column: 'code_insee_region',
                severity: 'error',
                status: 'passed',
                observed: 0,
                expected: 0,
                message: 'No null value.',
              },
              {
                task_id: 'controles',
                check: 'between',
                column: 'tmoy',
                severity: 'warning',
                status: 'failed',
                observed: 3,
                expected: '-30 ≤ tmoy ≤ 45',
                message: '3 rows outside the expected range.',
              },
              {
                task_id: 'controles',
                check: 'unique',
                columns: ['code_insee_region', 'annee', 'mois'],
                severity: 'error',
                status: 'passed',
                observed: 0,
                expected: 0,
                message: 'Unique key.',
              },
              {
                task_id: 'controles',
                check: 'row_count',
                severity: 'warning',
                status: 'passed',
                observed: 48,
                expected: '≥ 12',
                message: '48 rows written.',
              },
            ],
          },
        }
      : undefined,
};

// --- per-step preview -------------------------------------------------------

type MockPreview = {
  id: string;
  job_id: string;
  project_id: string;
  task_id: string;
  run_id: string;
  status: 'pending' | 'running' | 'complete' | 'failed';
  limit: number;
  reads: number;
  error?: string;
  owner: string;
  created: string;
  updated: string;
};

function previewResult(preview: MockPreview) {
  return {
    task_id: preview.task_id,
    columns: [
      { name: 'code_insee_region', type: 'string' },
      { name: 'annee', type: 'int32' },
      { name: 'consommation_mw', type: 'double' },
      { name: 'tmoy', type: 'double' },
    ],
    rows: REGIONS.slice(0, Math.min(preview.limit, REGIONS.length)).map(([code], index) => [
      code,
      2025,
      5_210.5 + index * 311.25,
      12.4 + index * 0.8,
    ]),
    truncated: false,
  };
}

// --- state ------------------------------------------------------------------

type State = { connections: MockConnection[]; previews: MockPreview[] };
/**
 * An already finished preview, on the aggregate of the low-code job: re-read as is (contract case,
 * screenshots).
 */
export const SEED_PREVIEW_ID = 'prv_agregat';
const seedPreview = (): MockPreview => ({
  id: SEED_PREVIEW_ID,
  job_id: LINEAGE_JOB.id,
  project_id: MOCK_PROJECT_ID,
  task_id: 'agregat',
  run_id: 'run_preview_agregat',
  status: 'complete',
  limit: 100,
  reads: 0,
  owner: 'Camille Martin',
  created: at(0, 30),
  updated: at(0, 29),
});
const fresh = (): State => ({ connections: seedConnections(), previews: [seedPreview()] });
let state = fresh();
let sequence = 0;

export function resetL07Db(): void {
  state = fresh();
  sequence = 0;
}

export const connectionDb = {
  /** All the connections of the tenant, all projects (`GET /connections/egress-flows`). */
  all: () => state.connections,
  list: (projectId: string) => state.connections.filter((connection) => connection.project_id === projectId),
  get: (projectId: string, id: string) =>
    state.connections.find((connection) => connection.project_id === projectId && connection.id === id),
  create: (projectId: string, input: Record<string, unknown>, owner: string): MockConnection => {
    const now = new Date().toISOString();
    const connection = {
      ...(input as Omit<MockConnection, 'id' | 'project_id' | 'owner' | 'created' | 'updated'>),
      id: `cnx_${String(++sequence).padStart(4, '0')}`,
      project_id: projectId,
      owner,
      created: now,
      updated: now,
    } as MockConnection;
    state.connections.push(connection);
    return connection;
  },
  patch: (connection: MockConnection, operations: { op: string; path: string; value?: unknown }[]) => {
    for (const operation of operations)
      applyPatch(connection as unknown as Record<string, unknown>, operation);
    connection.updated = new Date().toISOString();
    return connection;
  },
  remove: (projectId: string, id: string): boolean => {
    const before = state.connections.length;
    state.connections = state.connections.filter(
      (connection) => !(connection.project_id === projectId && connection.id === id),
    );
    return state.connections.length < before;
  },
};

export const previewDb = {
  create: (jobId: string, task: string, limit: number, owner: string): MockPreview => {
    const now = new Date().toISOString();
    const preview: MockPreview = {
      id: `prv_${String(++sequence).padStart(4, '0')}`,
      job_id: jobId,
      project_id: MOCK_PROJECT_ID,
      task_id: task,
      run_id: `run_preview_${String(sequence).padStart(4, '0')}`,
      status: 'pending',
      limit,
      reads: 0,
      owner,
      created: now,
      updated: now,
    };
    state.previews.push(preview);
    return preview;
  },
  /** A re-read advances the preview: `pending` → `running` → `complete`. */
  read: (jobId: string, id: string) => {
    const preview = state.previews.find((item) => item.job_id === jobId && item.id === id);
    if (!preview) return undefined;
    preview.reads += 1;
    if (preview.status === 'pending') preview.status = 'running';
    else if (preview.status === 'running') preview.status = 'complete';
    return preview;
  },
  toContract: (preview: MockPreview) => ({
    id: preview.id,
    job_id: preview.job_id,
    project_id: preview.project_id,
    task_id: preview.task_id,
    run_id: preview.run_id,
    status: preview.status,
    ...(preview.status === 'complete' ? { result: previewResult(preview) } : {}),
    ...(preview.error ? { error: preview.error } : {}),
    owner: preview.owner,
    created: preview.created,
    updated: preview.updated,
  }),
};
