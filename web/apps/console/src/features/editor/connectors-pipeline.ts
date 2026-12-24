// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import type { GraalNode } from './graph-flow';
import { NODE_TYPES, type NodeParams, type NodeTypeId } from './node-types';

/**
 * The reference pipeline of the lot L07 boxes: it goes through EVERY connector and through the
 * quality checks (the engine's seven checks). `toDag` renders it into
 * `fixtures/connectors.dag.json`, frozen by `connectors.test.ts`, replayed against the REAL engine
 * by `scripts/lowcode-dag-check.py` (pydantic, `SchemaVisitor`, PySpark and Pandas, `ast.parse`).
 *
 * Shared by the tests: it is not an application module (nothing imports it outside the tests).
 * The secrets are example `${secret:<id>}` references; the SSH fingerprints, values of the
 * right shape with no key behind them. SHORT secret ids (at most 6 characters): the
 * gitleaks rule `graal-config-secret-assignment` reads `secret:<id>}` of a `.json` as a plaintext value
 * from 8 characters up, and rejects the commit of `fixtures/connectors.dag.json`. The real fix is an
 * exception `^[a-z0-9][a-z0-9-]{0,63}\}$` in `.gitleaks.toml` (outside `web/`, for the orchestrator).
 */
const node = (id: string, nodeType: NodeTypeId, params: NodeParams, index: number): GraalNode => ({
  id,
  type: 'graal',
  position: { x: 80 + (index % 3) * 300, y: 80 + Math.floor(index / 3) * 150 },
  data: {
    label: id,
    nodeType,
    kind: NODE_TYPES[nodeType].kind,
    params: { ...NODE_TYPES[nodeType].defaults, ...params },
  },
});

export const SFTP_FINGERPRINT = 'SHA256:hjwlXfjRgowPjljvW5onw3VwxXtxtafgb5WymBznFd4';

const NODES: [string, NodeTypeId, NodeParams][] = [
  // SQL: Oracle (service name, verified TLS) → checks → PostgreSQL in append, default port.
  [
    'clients',
    'readSql',
    {
      dbms: 'oracle',
      host: 'oracle.example.internal',
      port: '1521',
      database: 'FREEPDB1',
      schema: 'VENTES',
      table: 'CLIENTS',
      user: 'reader',
      password: '${secret:ora-v}',
      sslMode: 'verify',
      structure: 'id:int32, nom:str, region:str, amount:double, maj:str',
    },
  ],
  [
    'quality',
    'expect',
    {
      checks: [
        'not_null(id)',
        'unique(id)',
        'between(amount, min=0, max=1000000)',
        "regex(region, '^[A-Z]{2}$', severity=warning)",
        'row_count(min=1)',
        'freshness(maj, 86400, severity=warning)',
        "in_set(region, 'BR', 'NO', 'OC')",
      ].join('\n'),
    },
  ],
  [
    'warehouse',
    'writeTable',
    {
      dbms: 'postgresql',
      host: 'pg.example.internal',
      port: '',
      database: 'dwh',
      schema: '',
      table: 'clients',
      user: 'ecrivain',
      password: '${secret:pg-dwh}',
      sslMode: 'require',
      mode: 'append',
    },
  ],
  // SFTP (password) → HDFS as Parquet.
  [
    'depot',
    'readSftp',
    {
      host: 'sftp.meteo.example.fr',
      port: '22',
      user: 'graal',
      password: '${secret:sftp-m}',
      hostKey: SFTP_FINGERPRINT,
      path: '/depot/normales.csv',
      format: 'csv',
      structure: 'station:str, mois:int32, tmoy:double',
    },
  ],
  [
    'lac',
    'writeHdfs',
    {
      namenode: 'namenode.lac.internal',
      httpPort: '9870',
      rpcPort: '8020',
      user: 'graal',
      path: '/data/normales',
      format: 'parquet',
    },
  ],
  // SFTP (private key, port 2222), SAS file → SFTP as a JSON array.
  [
    'enquete',
    'readSftp',
    {
      host: '10.20.0.5',
      port: '2222',
      user: 'collecte',
      password: '',
      privateKey: '${secret:sftp-k}',
      hostKey: SFTP_FINGERPRINT,
      path: '/depot/enquete',
      format: 'sas7bdat',
      encoding: 'latin-1',
      structure: 'id:int64, poids:double',
    },
  ],
  [
    'export_sftp',
    'writeSftp',
    {
      host: 'sftp.meteo.example.fr',
      port: '22',
      user: 'graal',
      password: '${secret:sftp-m}',
      hostKey: SFTP_FINGERPRINT,
      path: '/export/enquete',
      format: 'json',
      lines: 'false',
    },
  ],
  // HDFS (JSON Lines, without user) → SFTP as CSV.
  [
    'archives',
    'readHdfs',
    {
      namenode: 'namenode.lac.internal',
      httpPort: '9870',
      rpcPort: '8020',
      user: '',
      path: '/data/archives/2025.jsonl',
      format: 'json',
      lines: 'true',
      structure: 'id:int64, type:str',
    },
  ],
  [
    'archives_sftp',
    'writeSftp',
    {
      host: 'sftp.meteo.example.fr',
      port: '',
      user: 'graal',
      password: '${secret:sftp-m}',
      hostKey: SFTP_FINGERPRINT,
      path: '/export/archives.csv',
      format: 'csv',
    },
  ],
  // REST API: offset pagination, Bearer token → JSON Lines on S3.
  [
    'api',
    'readHttp',
    {
      baseUrl: 'https://odre.opendatasoft.com',
      path: '/api/explore/v2.1/catalog/datasets/eco2mix-regional-cons-def/records',
      query: 'lang=fr&order_by=date',
      recordsPath: 'results',
      maxPages: '50',
      pagination: 'offset',
      pageParam: 'offset',
      sizeParam: 'limit',
      pageSize: '100',
      auth: 'bearer',
      token: '${secret:odre-j}',
      structure: 'code_insee_region:str, date:str, consommation:double',
    },
  ],
  ['measurements', 'writeJson', { path: 's3://energie-demo/curated/measurements', lines: 'true' }],
  // SAS on S3 → Parquet; local JSON → local JSON array.
  [
    'sas_s3',
    'readSas',
    {
      path: 's3://energie-demo/raw/survey.sas7bdat',
      encoding: 'cp1252',
      structure: 'id:int64, poids:double',
    },
  ],
  ['sas_parquet', 'writeParquet', { path: 's3://energie-demo/curated/enquete', mode: 'overwrite' }],
  ['events', 'readJson', { path: '/data/events.jsonl', lines: 'true', structure: 'id:int64, type:str' }],
  ['events_out', 'writeJson', { path: '/data/output/events', lines: 'false' }],
  // PostgreSQL CDC → checks (`_op` column added by the engine) → Iceberg in merge mode.
  [
    'cdc_clients',
    'readCdc',
    {
      host: 'pg-conso.energie-demo.internal',
      port: '5432',
      database: 'conso',
      user: 'replicateur',
      password: '${secret:pg-rep}',
      table: 'public.clients',
      slot: 'graal_slot',
      publication: 'graal_pub',
      create: 'true',
      structure: 'id:int64, nom:str',
    },
  ],
  ['cdc_check', 'expect', { checks: "not_null(id)\nin_set(_op, 'c', 'u', 'd')" }],
  ['mirror', 'writeIceberg', { table: 'clients', namespace: '', mode: 'merge', keys: 'id' }],
  // Iceberg → Iceberg (replace), explicit namespace on read.
  [
    'read_iceberg',
    'readIceberg',
    { table: 'clients', namespace: 't_energie_demo', structure: 'id:int64, nom:str' },
  ],
  ['copy', 'writeIceberg', { table: 'clients_copy', namespace: '', mode: 'overwrite', keys: '' }],
];

const LINKS: [string, string][] = [
  ['clients', 'quality'],
  ['quality', 'warehouse'],
  ['depot', 'lac'],
  ['enquete', 'export_sftp'],
  ['archives', 'archives_sftp'],
  ['api', 'measurements'],
  ['sas_s3', 'sas_parquet'],
  ['events', 'events_out'],
  ['cdc_clients', 'cdc_check'],
  ['cdc_check', 'mirror'],
  ['read_iceberg', 'copy'],
];

export const CONNECTORS_PIPELINE: { nodes: GraalNode[]; edges: Edge[] } = {
  nodes: NODES.map(([id, type, params], index) => node(id, type, params, index)),
  edges: LINKS.map(([source, target]) => ({ id: `${source}-${target}`, source, target })),
};
