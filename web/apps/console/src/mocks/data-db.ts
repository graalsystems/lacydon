// SPDX-License-Identifier: Apache-2.0
/**
 * État MSW de l'aire **Données** : buckets et leurs objets, catalogue (couches > bases > tables >
 * champs), entrepôts SQL. Même principe que `db.ts` : formes du contrat du backend
 * (`backend/protocol/src/main/resources/merged.yaml`), validées par `handlers.contract.test.ts`.
 *
 * Les noms reprennent la graine de la démo (`dev/seed/graal_seed/etapes.py`, étapes 7 et 8) :
 * bucket `energie-demo`, couche `raw`, base `energie_demo`, tables `eco2mix` (14 champs) et
 * `temperature` (7). `curated/conso_temperature` est ce qu'écrit le job de l'acte 3-4.
 *
 * Fichier séparé de `db.ts` (déjà 1 300 lignes) ; `resetDataDb` se rejoue à côté de `resetDb`.
 */
import { NOW } from '@/features/design-lab/fixtures';
import { applyPatch, EMPTY_TENANTS, MOCK_PROJECT_ID, page, type ContractPage } from './db';
import { previewContent, previewFile } from './file-preview-fixtures';

// --- formes du contrat ------------------------------------------------------

/** `Uri` du contrat (discriminant `type`) : `S3Uri`, `ManagedS3Uri` ou `AzureUri` (2026-10-27) ici. */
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
 * `FileOrDirectory` + `BlobMetadata`. `size` est un NOMBRE : c'est ce qu'émet le backend
 * (`BlobMetadata.java` : `private Long size`), alors que le contrat déclare une chaîne — écart
 * déclaré dans `handlers.contract.test.ts`.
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
/** `CatalogPrincipal`, `GlossaryTermRef`, `TableCertification` du contrat (gouvernance, 2026-10-19). */
export type MockPrincipal = { type: 'user' | 'group'; id: string };
export type MockTermRef = { id: string; name: string };
export type MockCertification = {
  status: 'certified' | 'deprecated' | 'none';
  note?: string;
  by?: string;
  at?: string;
};
/** Ce que la couche de gouvernance ajoute à `Table1` (contrat 929e8437). */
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
/** Ce qu'elle ajoute à `Field`. */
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
     * Lot L07 : ce que le lignage y range (`LineageManager#syncOutputs`) — `lineage_namespace`,
     * `last_run_id`, `last_job_id`, `quality_status`. Des CHAÎNES, là où le contrat déclare des objets
     * (`Table1.metadata`, écart déclaré dans `handlers.contract.l07.ts`).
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
  /** `trino` (schéma géré) ou le moteur d'une base externe (`postgresql`, `mysql`…, `ExternalOptions`). */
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
    /** Base GÉRÉE (ADR 0100) : volume et classe de stockage. */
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
  /** ADR 0108 : la connexion de la plateforme d'un entrepôt GÉRÉ rattaché à un projet. */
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

/** Résultat de `POST /datawarehouses/{id}/queries` (`DataWarehouseQueryResult` au contrat, ADR 0020 §5). */
/** Les tables de la base PostgreSQL gérée `analytics` (schémas raw, staging, marts). */
const MANAGED_TABLES = ['raw.evenements', 'staging.evenements_propres', 'marts.activite_par_jour'];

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
    description: 'Données ODRÉ de la démo : raw/ pré-agrégé, curated/ rempli par le pipeline.',
    scope: 'tenant',
    locked: false,
    // `access_key` / `secret_key` ne sont PAS rendus : côté backend ce sont des références au
    // magasin de secrets (`BucketManager#createBucket`), et la console ne les affiche jamais.
    uri: {
      type: 's3',
      path: 's3://energie-demo',
      endpoint: 'http://seaweedfs-s3.graal.svc:8333',
      region: 'us-east-1',
    },
    created: at(40),
    updated: at(3),
    labels: { domaine: 'energie', source: 'odre' },
  },
  {
    id: 'bkt_modeles',
    name: 'modeles',
    description: 'Modèles entraînés et artefacts des expériences.',
    scope: 'tenant',
    locked: false,
    uri: {
      type: 'managed',
      path: 's3://energie-demo-modeles',
      endpoint: 'http://rgw.ceph.svc:7480',
      region: 'fr-par-1',
      infrastructure_id: 'inf_graal_run',
    },
    created: at(30),
    updated: at(12),
    labels: { domaine: 'ml' },
  },
];

function seedObjects(): Record<string, StoredObject[]> {
  const energie: StoredObject[] = [
    { key: 'LISEZMOI.md', size: 2_184, contentType: 'text/markdown', lastModified: at(40) },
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
    // Ce qu'écrit le job de l'acte 3-4 : Spark découpe en parts — assez pour paginer l'explorateur.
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
    }, // Ce qu'a publié le run #3 du job sas (`output`, db.ts) : rapports ODS et listing.
    ...(
      [
        ['rapport.html', 48_211, 'text/html'],
        ['synthese.xlsx', 9_734, 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'],
        ['regions.csv', 1_206, 'text/csv'],
        ['listing.txt', 3_512, 'text/plain'],
      ] as const
    ).map(([name, size, contentType]) => ({
      key: `rapports/rapport-energie-sas/run_sas1_3/${name}`,
      size,
      contentType,
      lastModified: at(1),
    })),
  ];
  // Un exemple de chaque format pour l'aperçu (2026-10-30) ; taille = celle du contenu servi
  // (`file-preview-fixtures.ts`), sauf l'archive PDF : annoncée à 48 Mo, l'aperçu la refuse SANS la lire.
  const sample = (name: string, contentType: string, size?: number): StoredObject => ({
    key: `rapports/apercus/${name}`,
    size: size ?? previewContent(name).length,
    contentType,
    lastModified: at(2),
  });
  energie.push(
    sample('prepare_conso.py', 'text/x-python'),
    sample('agregats.sql', 'application/sql'),
    sample('pipeline.yaml', 'application/yaml'),
    sample('export-rte.xml', 'application/xml'),
    sample('regions-stats.json', 'application/json'),
    sample('regions.csv', 'text/csv'),
    sample('rapport-janvier.pdf', 'application/pdf'),
    sample('archive-2019-2025.pdf', 'application/pdf', 48_318_200),
    sample('echantillon.snappy.parquet', PARQUET),
    sample('echantillon.zstd.parquet', PARQUET),
    // ~40 Mio annoncés, au-delà de ce qu'un backend sans `Range` laissait lire : l'aperçu le lit par plages.
    sample('mesures-2019-2025.zstd.parquet', PARQUET, previewFile('mesures-2019-2025.zstd.parquet').size),
    sample('courbe.png', 'image/png'),
    sample('rapport.html', 'text/html'),
    sample('synthese.xlsx', 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'),
  );
  const modeles: StoredObject[] = [
    { key: 'conso-rf/1/MLmodel', size: 412, contentType: 'text/yaml', lastModified: at(12) },
    {
      key: 'conso-rf/1/model.pkl',
      size: 1_874_220,
      contentType: 'application/octet-stream',
      lastModified: at(12),
    },
    { key: 'conso-rf/1/requirements.txt', size: 96, contentType: 'text/plain', lastModified: at(12) },
  ];
  return { bkt_energie_demo: energie, bkt_modeles: modeles };
}

const ECO2MIX_FIELDS: [string, string, boolean, string][] = [
  ['code_insee_region', 'string', false, 'Code INSEE de la région (clé de jointure)'],
  ['libelle_region', 'string', false, 'Libellé de la région'],
  ['date', 'date32[day]', false, 'Jour en heure locale (clé de jointure)'],
  ['nature', 'string', false, 'Données définitives ou consolidées (RTE)'],
  ['consommation', 'double', true, 'Consommation moyenne du jour, MW'],
  ['thermique', 'double', true, 'Production thermique moyenne du jour, MW'],
  ['nucleaire', 'double', true, 'Production nucléaire moyenne du jour, MW'],
  ['eolien', 'double', true, 'Production éolienne moyenne du jour, MW (ND → nul)'],
  ['solaire', 'double', true, 'Production solaire moyenne du jour, MW'],
  ['hydraulique', 'double', true, 'Production hydraulique moyenne du jour, MW'],
  ['pompage', 'double', true, 'Pompage moyen du jour, MW (négatif)'],
  ['bioenergies', 'double', true, 'Production bioénergies moyenne du jour, MW'],
  ['ech_physiques', 'double', true, 'Échanges physiques moyens du jour, MW'],
  ['nb_mesures', 'int64', false, 'Nombre de pas de 30 min agrégés (48 pour un jour complet)'],
];
const TEMPERATURE_FIELDS: [string, string, boolean, string][] = [
  ['id', 'string', true, 'Identifiant Weathernews'],
  ['date', 'date32[day]', false, 'Jour (clé de jointure)'],
  ['code_insee_region', 'string', false, 'Code INSEE de la région (clé de jointure)'],
  ['region', 'string', false, 'Libellé de la région'],
  ['tmin', 'double', true, 'Température minimale du jour, °C'],
  ['tmax', 'double', true, 'Température maximale du jour, °C'],
  ['tmoy', 'double', true, 'Température moyenne du jour, °C'],
];
const CURATED_FIELDS: [string, string, boolean, string][] = [
  ['code_insee_region', 'string', false, 'Code INSEE de la région'],
  ['region', 'string', false, 'Libellé de la région'],
  ['annee', 'int32', false, 'Année'],
  ['mois', 'int32', false, 'Mois'],
  ['consommation_mw', 'double', true, 'Consommation moyenne du mois, MW'],
  ['tmoy', 'double', true, 'Température moyenne du mois, °C'],
];

// --- gouvernance du catalogue (2026-10-19, contrat 929e8437) -----------------

/** Namespace Iceberg du locataire `energie-demo` : `TenantSchemas` → `t_` + id, `-` → `_`. */
export const ICEBERG_NAMESPACE = 't_energie_demo';
/** Identifiants des termes du glossaire de la graine (`catalogue-db.ts`). */
export const GLOSSARY_IDS = {
  consommation: 'gls_consommation',
  region: 'gls_region',
  pointLivraison: 'gls_point_livraison',
} as const;

const engineOf = (name: string) => ({ catalog: 'iceberg', namespace: ICEBERG_NAMESPACE, name });
const qualified = (name: string) => `iceberg.${ICEBERG_NAMESPACE}.${name}`;
const icebergUri = (name: string) => `s3://graal-lake/${ICEBERG_NAMESPACE}/${name}`;
const ICEBERG_PROPERTIES = { 'format-version': '2', 'write.format.default': 'parquet' };

/** Les tables du catalogue `iceberg` : ce que la synchronisation a recopié du catalogue du moteur. */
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
        'Consommation et température moyennes par région et par mois — table de référence du reporting énergie.',
      updated: at(0, 45),
      status: 'active',
      owner: { type: 'user', id: 'usr_camille' },
      stewards: [{ type: 'group', id: 'grp_data_team' }],
      tags: ['energie', 'mensuel', 'reporting'],
      glossary_terms: [
        { id: GLOSSARY_IDS.consommation, name: 'Consommation' },
        { id: GLOSSARY_IDS.region, name: 'Région' },
      ],
      certification: {
        status: 'certified',
        note: 'Validée pour le reporting mensuel',
        by: 'camille.martin',
        at: at(2),
      },
      properties: { ...ICEBERG_PROPERTIES, 'write.parquet.compression-codec': 'zstd' },
      metadata: { quality_status: 'passed' },
    },
    {
      ...base('temperature_quotidienne', 12),
      id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000102',
      description: 'Température quotidienne régionale (min, max, moyenne), source ODRÉ.',
      updated: at(1),
      status: 'active',
      owner: { type: 'group', id: 'grp_data_team' },
      tags: ['meteo', 'open-data'],
      glossary_terms: [{ id: GLOSSARY_IDS.region, name: 'Région' }],
    },
    {
      ...base('releves_compteurs', 30),
      id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000103',
      description: 'Relevés d’index des compteurs communicants, par point de livraison.',
      updated: at(6),
      status: 'active',
      owner: { type: 'user', id: 'usr_claire' },
      tags: ['rgpd'],
      certification: {
        status: 'deprecated',
        note: 'Remplacée par conso_temperature',
        by: 'camille.martin',
        at: at(6),
      },
    },
    {
      ...base('conso_2024_tmp', 40),
      id: 'd5b0c3e2-8a4f-4b7e-9c21-000000000104',
      description: 'Table de travail de 2024, supprimée du moteur.',
      updated: at(5),
      status: 'dropped',
      dropped_at: at(5),
      tags: ['tmp'],
    },
  ];
}

/** Colonnes : type Iceberg normalisé (`type`), type Trino (`trino_type`), position dans le schéma. */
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
      'Code INSEE de la région',
      'public',
      ['cle'],
      [{ id: GLOSSARY_IDS.region, name: 'Région' }],
    ],
    ['region', 'string', 'varchar', false, 'Libellé de la région', 'public'],
    ['annee', 'int', 'integer', false, 'Année', 'public'],
    ['mois', 'int', 'integer', false, 'Mois', 'public'],
    [
      'consommation_mw',
      'double',
      'double',
      true,
      'Consommation moyenne du mois, MW',
      'internal',
      ['mesure'],
      [{ id: GLOSSARY_IDS.consommation, name: 'Consommation' }],
    ],
    ['tmoy', 'double', 'double', true, 'Température moyenne du mois, °C', 'public', ['mesure']],
  ],
  temperature_quotidienne: [
    ['code_insee_region', 'string', 'varchar', false, 'Code INSEE de la région', 'public'],
    ['date', 'date', 'date', false, 'Jour', 'public'],
    ['tmin', 'double', 'double', true, 'Température minimale, °C'],
    ['tmax', 'double', 'double', true, 'Température maximale, °C'],
    ['tmoy', 'double', 'double', true, 'Température moyenne, °C'],
  ],
  releves_compteurs: [
    [
      'point_livraison',
      'string',
      'varchar',
      false,
      'Identifiant du point de livraison (PDL)',
      'pii',
      ['rgpd'],
      [{ id: GLOSSARY_IDS.pointLivraison, name: 'Point de livraison' }],
    ],
    ['date_releve', 'timestamptz', 'timestamp(6) with time zone', false, 'Horodatage du relevé', 'internal'],
    ['index_kwh', 'long', 'bigint', false, 'Index du compteur, kWh', 'confidential'],
  ],
  conso_2024_tmp: [['code_insee_region', 'string', 'varchar', false, 'Code INSEE de la région']],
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
      description: 'Données brutes déposées par les producteurs',
      created: at(40),
      updated: at(40),
    },
    {
      id: '5d0c8e3b-9a44-4f5b-8d21-7c6b1e2f9a30',
      technical_name: 'curated',
      name: 'Curated',
      description: 'Données préparées par les pipelines, prêtes à l’analyse',
      created: at(40),
      updated: at(0, 90),
    },
    {
      // Gouvernance (2026-10-19) : le miroir du namespace Iceberg du locataire, synchronisé.
      id: '3c8d1f70-2a6b-4e9c-b1d4-6f0a7e2c9b80',
      technical_name: 'iceberg',
      name: 'Iceberg',
      description: 'Les tables Iceberg du locataire, telles que Trino, Spark et PyIceberg les lisent',
      created: at(20),
      updated: at(0, 45),
    },
    {
      id: '7a3e9c21-4b5d-4f6a-8e10-1c2d3e4f5a60',
      technical_name: 'lineage',
      name: 'Lignage',
      description: 'Jeux écrits par les runs, versés par le lignage OpenLineage (lot L07)',
      created: at(0, 90),
      updated: at(0, 90),
    },
  ];
  const databases: MockDatabase[] = ['raw', 'curated'].map((layer, index) => ({
    id: `9e1d4b7a-3c2f-4e8a-b6d1-00000000000${index}`,
    technical_name: 'energie_demo',
    name: 'energie-demo',
    description: 'Jeux ODRÉ de la régie (démo)',
    created: at(40),
    updated: at(index === 0 ? 3 : 0, 90),
    layer,
  }));
  databases.push({
    id: '9e1d4b7a-3c2f-4e8a-b6d1-000000000008',
    technical_name: ICEBERG_NAMESPACE,
    name: ICEBERG_NAMESPACE,
    description: 'Namespace Iceberg du locataire energie-demo (schéma Trino)',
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
        'éCO2mix régional, moyenne quotidienne — source ODRÉ (Licence Ouverte v2.0), 4 régions ; couverture MESURÉE 2019-01-01 → 2026-06-30',
      uri: 's3://energie-demo/raw/eco2mix/',
      type: 'file',
      format: 'parquet',
      created: at(3),
      updated: at(3),
      layer: 'raw',
      database: 'energie_demo',
      owner: { type: 'user', id: 'usr_yanis' },
      tags: ['odre', 'open-data'],
      glossary_terms: [{ id: GLOSSARY_IDS.consommation, name: 'Consommation' }],
    },
    {
      id: 'c4a9e2f1-7b3d-4a6e-9f10-000000000002',
      technical_name: 'temperature',
      name: 'temperature',
      description:
        'Température quotidienne régionale — source ODRÉ (Licence Ouverte v2.0), 4 régions ; couverture MESURÉE 2019-01-01 → 2026-08-30',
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
      description:
        'Consommation et température par région et par mois — écrite par le job conso-temp (acte 3-4).',
      uri: 's3://energie-demo/curated/conso_temperature/',
      type: 'file',
      format: 'parquet',
      created: at(0, 90),
      updated: at(0, 90),
      layer: 'curated',
      database: 'energie_demo',
    },
    ...icebergTables(),
    // Lot L07 : ce que le lignage verse au catalogue — couche `lineage`, base = namespace OpenLineage,
    // table = nom du jeu (`LineageManager#catalogName` ne fait que tronquer), statut qualité du run.
    {
      id: 'c4a9e2f1-7b3d-4a6e-9f10-000000000004',
      technical_name: 'curated/conso_temperature',
      name: 'curated/conso_temperature',
      description: 'Écrit par le job pipeline-qualite-donnees',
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
      id: `${field.id}-lignage`,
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
    description: 'Entrepôt Trino du tenant : catalogue Iceberg JDBC, tables sur S3 (ADR 0020).',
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
    labels: { domaine: 'energie' },
  },
  {
    id: 'dwh_trino_bac_a_sable',
    name: 'trino-bac-a-sable',
    type: 'managed',
    description: 'Essais de requêtes, arrêté en dehors des heures ouvrées.',
    version: '483',
    options: { type: 'trino', instance_type: 'Standard_Development_D2_v1', number_workers: 0 },
    owner: 'Yanis Benali',
    infrastructure_id: 'inf_graal_run',
    status: 'stopped',
    created: at(9),
    updated: at(1),
  },
  // ADR 0100 : une base PostgreSQL GÉRÉE, déployée dans le namespace de l'infrastructure privée du locataire.
  {
    id: 'dwh_pg_geree',
    name: 'referentiel-pg',
    type: 'managed',
    description: 'Base PostgreSQL gérée par graal pour le référentiel des sites.',
    version: '17.6',
    options: {
      type: 'postgresql',
      host: 'dw-5f1c0a9e2b7d.graal-entrepots.svc',
      port: 5432,
      database: 'referentiel',
      instance_type: 'Standard_Development_D2_v1',
      storage_size: '20Gi',
      storage_class: 'csi-rbd-sc',
    },
    username: 'graal_reader',
    owner: 'Camille Martin',
    infrastructure_id: 'inf_entrepots_prives',
    status: 'running',
    created: at(6),
    updated: at(1),
    // ADR 0108 : rattachée au projet de la démo, elle a sa connexion de la plateforme (`l07-db.ts`).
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
    description: 'Création du schéma energie_demo',
    tag: 'v1',
  },
  {
    id: 'chg_002',
    author: 'Camille Martin',
    filename: '002-vue-conso-mensuelle.sql',
    executed: at(2),
    type: 'EXECUTED',
    order: 2,
    hash: '8:7a2b91c0ff',
    description: 'Vue conso_mensuelle sur curated.conso_temperature',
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

// --- état -------------------------------------------------------------------

type State = {
  buckets: MockBucket[];
  objects: Record<string, StoredObject[]>;
  layers: MockLayer[];
  databases: MockDatabase[];
  tables: MockTable[];
  fields: MockField[];
  warehouses: MockDataWarehouse[];
  /** Base gérée en démarrage : instant de la demande (ms). Elle passe « running » 2 s après, à la lecture. */
  starting: Record<string, number>;
};

/** Délai simulé du démarrage d'une base gérée (pod prêt). Aucune minuterie : relu à chaque lecture. */
export const MANAGED_START_MS = 2_000;
const MANAGED_PORTS: Record<string, number> = { postgresql: 5432, mysql: 3306, mariadb: 3306 };
const MANAGED_VERSIONS: Record<string, string> = { postgresql: '17.6', mysql: '8.4.6', mariadb: '11.8.3' };
export const isMockManagedDatabase = (warehouse: MockDataWarehouse | undefined) =>
  warehouse?.type === 'managed' && warehouse.options.type in MANAGED_PORTS;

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
/** Le backend résout chaque segment par `technical_name = :name OR id = :id` (`R2Dbc*RepositoryAdapterImpl`). */
const strip = <T extends Record<string, unknown>>(entry: T, ...keys: string[]) =>
  Object.fromEntries(Object.entries(entry).filter(([key]) => !keys.includes(key)));

let sequence = 0;
const newId = () => `00000000-0000-4000-8000-${String(++sequence).padStart(12, '0')}`;

/** Normalise un préfixe S3 : `''` pour la racine, sinon terminé par `/`, jamais préfixé par `/`. */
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
   * `getChildren` du backend : `listObjectsV2(prefix, delimiter '/')`, les OBJETS d'abord puis les
   * préfixes communs (`S3BucketStorageAdapter`, `Flux.merge(contents, commonPrefixes)`). Un
   * répertoire a pour `name` son dernier segment AVEC la barre finale, et aucune métadonnée.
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
   * `createBucket` (2026-10-23) : une `S3Uri` déclarée. Les clés NE sont PAS gardées : le backend les
   * range dans le coffre et ne garde que les identifiants des secrets, que la console ne lit jamais.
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
   * `updateBucket` : JSON Patch sur une copie. Type d'URI et `uri.path` immuables (400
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
  /** `uploadFile` : chaque pièce devient l'objet `<préfixe>/<nom de fichier>`. */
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
  /** `PATCH` d'une entrée du catalogue : le JSON Patch réduit de `db.ts`, puis `updated`. */
  patch: <T extends CatalogBase>(entry: T, operations: { op: string; path: string; value?: unknown }[]) => {
    for (const operation of operations) applyPatch(entry as unknown as Record<string, unknown>, operation);
    entry.updated = new Date().toISOString();
    return entry;
  },
  /** Suppression en cascade, comme `ON DELETE CASCADE` sur `s_meta` : une couche emporte ses bases. */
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
  /** Toutes les tables et tous les champs, avec leurs clés de rattachement (gouvernance : recherche, glossaire). */
  allTables: (): MockTable[] => state.tables,
  allFields: (): MockField[] => state.fields,
  // --- entrepôts ------------------------------------------------------------
  warehouses: (
    tenant: string | null | undefined,
    pageNumber: number,
    size: number,
  ): ContractPage<MockDataWarehouse> => {
    // Une base gérée en démarrage passe « running » à la lecture, dans la liste comme au détail.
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
   * `createDataWarehouse` d'une base GÉRÉE (ADR 0100) : ce que le serveur pose lui-même — hôte
   * `dw-<id>.<namespace>.svc`, port du moteur, base `graal` à défaut, volume `10Gi` à défaut, compte en
   * lecture seule, version de l'image. Elle démarre (`starting`), puis passe « running ».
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
   * Trino DÉDIÉ (ADR 0100 lot 2, ADR 0104) : coordinateur `dw-…` dans le namespace de l'infrastructure, HTTPS
   * 8443, compte en lecture seule posé par le serveur ; un worker par défaut, comme `workersOf` du backend.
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
  /** `POST …/start` et `/stop` : réplique 1 (démarrage) ou 0 (arrêt, volume gardé). */
  powerWarehouse: (warehouseId: string, start: boolean): 'not-found' | 'not-managed' | 'ok' => {
    const warehouse = dataDb.warehouse(warehouseId);
    if (!warehouse) return 'not-found';
    if (!isMockManagedDatabase(warehouse)) return 'not-managed';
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
  /**
   * `findTables` de l'entrepôt : les tables que Trino voit dans le namespace Iceberg du locataire
   * (celles du catalogue `iceberg` encore présentes au moteur), `{name}` seulement au contrat.
   */
  /**
   * `createDataWarehouse` : un schéma Trino (version du moteur de la plateforme, en service) ou une base
   * externe (version `unknown`, comme `DataWarehouseManager`). Le mot de passe n'est PAS gardé : le
   * backend le range dans le coffre et n'en garde que l'identifiant de secret.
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
  /** `updateDataWarehouse` : JSON Patch sur une copie ; `id`, `type` et le moteur ne changent pas. */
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
      ? state.tables
          .filter((table) => table.engine && table.status !== 'dropped')
          .map((table) => ({ name: table.engine!.name }))
      : warehouseId === 'dwh_pg_geree'
        ? // Base gérée sans schéma déclaré : le serveur qualifie « schéma.table » (JdbcDataWarehouseSqlAdapter#findTables).
          MANAGED_TABLES.map((table) => ({ name: table }))
        : [],
  warehouseChanges: (warehouseId: string, pageNumber: number, size: number): ContractPage<MockChange> =>
    page(warehouseId === 'dwh_trino_conso' ? SEED_CHANGES : [], pageNumber, size),
  warehouseLogs: (warehouseId: string): MockLogEntry[] =>
    dataDb.warehouse(warehouseId)?.status === 'running' ? WAREHOUSE_LOGS : [],
  /**
   * Requête SQL (`queryDataWarehouse`, ADR 0020 §5). Réponse figée : la température moyenne par
   * région de la table Iceberg de la démo, paginée comme le serveur (`page`, `limit`, `truncated`).
   */
  query: (sql: string, limit: number, pageNumber = 0): MockQueryResult => {
    if (/^\s*show\s+columns\b/iu.test(sql)) {
      const rows: unknown[][] = [
        ['id', 'bigint', 'not null', ''],
        ['libelle', 'text', '', ''],
        ['valeur', 'double precision', '', ''],
        ['cree_le', 'timestamp', '', ''],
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
      // Aperçu d'une table : 130 lignes, de quoi tourner trois pages de 50.
      const total = 130;
      const from = Math.max(0, pageNumber) * Math.max(1, limit);
      const rows: unknown[][] = [];
      for (let id = from + 1; id <= Math.min(total, from + Math.max(0, limit)); id += 1)
        rows.push([id, `ligne ${id}`, Math.round(id * 3.7 * 100) / 100, '2026-11-05T08:00:00']);
      return {
        columns: [
          { name: 'id', type: 'bigint' },
          { name: 'libelle', type: 'text' },
          { name: 'valeur', type: 'double precision' },
          { name: 'cree_le', type: 'timestamp' },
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
        { name: 'jours', type: 'bigint' },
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

/** Les clés de rattachement (`layer`, `database`, `table`) sont internes au mock : jamais rendues. */
function publicDatabase(database: MockDatabase) {
  return strip(database, 'layer');
}
function publicTable(table: MockTable) {
  return strip(table, 'layer', 'database');
}
function publicField(field: MockField) {
  return strip(field, 'layer', 'database', 'table');
}
