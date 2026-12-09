// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import type { GraalNode } from './graph-flow';
import { NODE_TYPES, type NodeParams, type NodeTypeId } from './node-types';

/**
 * Le pipeline de référence des boîtes du lot L07 : il passe par CHAQUE connecteur et par les
 * contrôles qualité (les sept contrôles du moteur). `toDag` le rend en
 * `fixtures/connecteurs.dag.json`, figée par `connectors.test.ts`, rejouée contre le VRAI moteur
 * par `scripts/lowcode-dag-check.py` (pydantic, `SchemaVisitor`, PySpark et Pandas, `ast.parse`).
 *
 * Partagé par les tests : ce n'est pas un module de l'application (rien ne l'importe hors des tests).
 * Les secrets sont des références `${secret:<id>}` d'exemple ; les empreintes SSH, des valeurs de
 * la bonne forme sans clé derrière. Identifiants de secret COURTS (6 caractères au plus) : la règle
 * gitleaks `graal-config-secret-assignment` lit `secret:<id>}` d'un `.json` comme une valeur en clair
 * dès 8 caractères, et refuse le commit de `fixtures/connecteurs.dag.json`. Le vrai correctif est une
 * exception `^[a-z0-9][a-z0-9-]{0,63}\}$` dans `.gitleaks.toml` (hors de `web/`, à l'orchestrateur).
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
  // SQL : Oracle (nom de service, TLS vérifié) → contrôles → PostgreSQL en ajout, port par défaut.
  [
    'clients',
    'readSql',
    {
      dbms: 'oracle',
      host: 'oracle.exemple.internal',
      port: '1521',
      database: 'FREEPDB1',
      schema: 'VENTES',
      table: 'CLIENTS',
      user: 'lecteur',
      password: '${secret:ora-v}',
      sslMode: 'verify',
      structure: 'id:int32, nom:str, region:str, montant:double, maj:str',
    },
  ],
  [
    'qualite',
    'expect',
    {
      checks: [
        'not_null(id)',
        'unique(id)',
        'between(montant, min=0, max=1000000)',
        "regex(region, '^[A-Z]{2}$', severity=warning)",
        'row_count(min=1)',
        'freshness(maj, 86400, severity=warning)',
        "in_set(region, 'BR', 'NO', 'OC')",
      ].join('\n'),
    },
  ],
  [
    'entrepot',
    'writeTable',
    {
      dbms: 'postgresql',
      host: 'pg.exemple.internal',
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
  // SFTP (mot de passe) → HDFS en Parquet.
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
  // SFTP (clé privée, port 2222), fichier SAS → SFTP en tableau JSON.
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
  // HDFS (JSON Lines, sans utilisateur) → SFTP en CSV.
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
  // API REST : pagination par décalage, jeton Bearer → JSON Lines sur S3.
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
  ['mesures', 'writeJson', { path: 's3://energie-demo/curated/mesures', lines: 'true' }],
  // SAS sur S3 → Parquet ; JSON local → tableau JSON local.
  [
    'sas_s3',
    'readSas',
    {
      path: 's3://energie-demo/brut/enquete.sas7bdat',
      encoding: 'cp1252',
      structure: 'id:int64, poids:double',
    },
  ],
  ['sas_parquet', 'writeParquet', { path: 's3://energie-demo/curated/enquete', mode: 'overwrite' }],
  [
    'evenements',
    'readJson',
    { path: '/data/evenements.jsonl', lines: 'true', structure: 'id:int64, type:str' },
  ],
  ['evenements_out', 'writeJson', { path: '/data/sortie/evenements', lines: 'false' }],
  // CDC PostgreSQL → contrôles (colonne `_op` ajoutée par le moteur) → Iceberg en fusion.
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
  ['controle_cdc', 'expect', { checks: "not_null(id)\nin_set(_op, 'c', 'u', 'd')" }],
  ['miroir', 'writeIceberg', { table: 'clients', namespace: '', mode: 'merge', keys: 'id' }],
  // Iceberg → Iceberg (remplacement), espace de noms explicite en lecture.
  [
    'lecture_iceberg',
    'readIceberg',
    { table: 'clients', namespace: 't_energie_demo', structure: 'id:int64, nom:str' },
  ],
  ['copie', 'writeIceberg', { table: 'clients_copie', namespace: '', mode: 'overwrite', keys: '' }],
];

const LINKS: [string, string][] = [
  ['clients', 'qualite'],
  ['qualite', 'entrepot'],
  ['depot', 'lac'],
  ['enquete', 'export_sftp'],
  ['archives', 'archives_sftp'],
  ['api', 'mesures'],
  ['sas_s3', 'sas_parquet'],
  ['evenements', 'evenements_out'],
  ['cdc_clients', 'controle_cdc'],
  ['controle_cdc', 'miroir'],
  ['lecture_iceberg', 'copie'],
];

export const CONNECTORS_PIPELINE: { nodes: GraalNode[]; edges: Edge[] } = {
  nodes: NODES.map(([id, type, params], index) => node(id, type, params, index)),
  edges: LINKS.map(([source, target]) => ({ id: `${source}-${target}`, source, target })),
};
