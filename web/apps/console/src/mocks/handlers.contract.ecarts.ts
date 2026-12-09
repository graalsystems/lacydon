// SPDX-License-Identifier: Apache-2.0
import { MOCK_PROJECT_ID } from './db';

/**
 * Cas du test de contrat pour les écarts avec la console Angular comblés le 2026-10-23 : réglages et
 * métriques d'un projet, création / modification / suppression d'un bucket et d'un entrepôt. Chaque
 * réponse est validée contre `merged.yaml` par `handlers.contract.test.ts`, comme les autres.
 */
export type EcartsCase = {
  name: string;
  method: 'GET' | 'POST' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  accept?: string;
  parts?: { name: string; filename: string; type: string; content: string }[];
  status: number;
};

const PATCH_TYPE = 'application/json-patch+json;charset=UTF-8';
const WAREHOUSE = 'dwh_trino_conso';
const BUCKET = 'bkt_energie_demo';
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

/**
 * Écarts DU CONTRAT (le mock suit le backend) : même règle que `CONTRACT_DEFECTS` de
 * `handlers.contract.test.ts` — le test exige que l'écart soit toujours là.
 */
export const ECARTS_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'E modifier un projet sans nom (400)': {
    proof:
      'R2dbcProjectRepositoryAdapterImpl#updateProject lie `name` (NOT NULL) : un PATCH qui le retire sort en 400 ' +
      'MISSING_PARAMETER (app.errors.MissingField, corps Error) — merged.yaml déclare le 400 de updateProject sans contenu',
    symptom: 'non déclaré (aucun corps)',
  },
};

export function ecartsCases(): EcartsCase[] {
  return [
    // --- réglages d'un projet -------------------------------------------------------------------
    {
      name: 'E modifier un projet (nom, repère, étiquettes)',
      method: 'PATCH',
      path: `/projects/${MOCK_PROJECT_ID}`,
      body: [
        { op: 'replace', path: '/name', value: 'conso-energie-v2' },
        { op: 'replace', path: '/badge', value: 'success' },
        { op: 'add', path: '/labels/criticite', value: 'haute' },
      ],
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'E modifier un projet sans nom (400)',
      method: 'PATCH',
      path: `/projects/${MOCK_PROJECT_ID}`,
      body: [{ op: 'remove', path: '/name' }],
      contentType: PATCH_TYPE,
      status: 400,
    },
    {
      name: 'E modifier un projet inconnu',
      method: 'PATCH',
      path: '/projects/prj_inconnu',
      body: [{ op: 'replace', path: '/description', value: 'x' }],
      contentType: PATCH_TYPE,
      status: 404,
    },
    { name: 'E supprimer un projet', method: 'DELETE', path: '/projects/prj_bac_a_sable', status: 202 },
    { name: 'E supprimer un projet inconnu', method: 'DELETE', path: '/projects/prj_inconnu', status: 404 },
    // --- métriques d'un projet (ADR 0053) -------------------------------------------------------
    {
      name: 'E métriques CPU d’un projet sur 7 jours',
      method: 'GET',
      path: `/projects/${MOCK_PROJECT_ID}/metrics`,
      query: 'metric=cpu&from=2026-10-16T10:00:00Z&to=2026-10-23T10:00:00Z',
      status: 200,
    },
    // --- entrepôts SQL ----------------------------------------------------------------------------
    {
      name: 'E Trino géré sans infrastructure → 501 datawarehouse.trino-platform (ADR 0104)',
      method: 'POST',
      path: '/datawarehouses',
      body: { name: 'conso-sql', description: 'Requêtes', type: 'managed', options: { type: 'trino' } },
      contentType: vnd('datawarehouse'),
      status: 501,
    },
    {
      name: 'E déclarer une base PostgreSQL externe',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'referentiel',
        type: 'external',
        username: 'lecteur',
        password: 'valeur-factice-pg',
        labels: { domaine: 'reseau' },
        options: {
          type: 'postgresql',
          host: 'pg.interne.example',
          port: 5432,
          database: 'ref',
          ssl_mode: 'require',
        },
      },
      contentType: vnd('datawarehouse'),
      status: 201,
    },
    {
      name: 'E déclarer un compte Snowflake (mot de passe, ADR 0094)',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'ventes-sf',
        type: 'external',
        username: 'GRAAL_READER',
        password: 'valeur-factice-sf',
        options: {
          type: 'snowflake',
          account: 'acme-prod',
          port: 443,
          database: 'ANALYTICS',
          schema: 'PUBLIC',
          warehouse: 'COMPUTE_WH',
          role: 'ANALYST',
          authentication: 'password',
        },
      },
      contentType: vnd('datawarehouse'),
      status: 201,
    },
    {
      name: 'E déclarer un compte Snowflake (paire de clés, ADR 0094)',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'ventes-sf-cle',
        type: 'external',
        username: 'GRAAL_SERVICE',
        password: 'cle-factice-pkcs8',
        options: {
          type: 'snowflake',
          account: 'xy12345.eu-west-1',
          port: 443,
          database: 'ANALYTICS',
          authentication: 'key_pair',
        },
      },
      contentType: vnd('datawarehouse'),
      status: 201,
    },
    {
      name: 'E déclarer une base DB2 sans le pilote d’IBM → 501 datawarehouse.driver.db2',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'compta-db2',
        type: 'external',
        username: 'lecteur',
        password: 'valeur-factice',
        options: {
          type: 'db2',
          host: 'db2.interne.example',
          port: 50000,
          database: 'BLUDB',
          ssl_mode: 'verify',
        },
      },
      contentType: vnd('datawarehouse'),
      status: 501,
    },
    {
      name: 'E modifier un entrepôt',
      method: 'PATCH',
      path: `/datawarehouses/${WAREHOUSE}`,
      body: [
        { op: 'replace', path: '/name', value: 'conso-sql' },
        { op: 'add', path: '/labels/criticite', value: 'haute' },
      ],
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'E modifier un entrepôt inconnu',
      method: 'PATCH',
      path: '/datawarehouses/dwh_inconnu',
      body: [{ op: 'replace', path: '/name', value: 'x' }],
      contentType: PATCH_TYPE,
      status: 404,
    },
    { name: 'E supprimer un entrepôt', method: 'DELETE', path: `/datawarehouses/${WAREHOUSE}`, status: 202 },
    {
      name: 'E supprimer un entrepôt inconnu',
      method: 'DELETE',
      path: '/datawarehouses/dwh_inconnu',
      status: 404,
    },
    // --- buckets ----------------------------------------------------------------------------------
    {
      name: 'E déclarer un bucket S3',
      method: 'POST',
      path: '/buckets',
      body: {
        name: 'mesures-brutes',
        labels: { domaine: 'reseau' },
        uri: {
          type: 's3',
          path: 's3://mesures-brutes',
          endpoint: 'https://s3.fr-par.example.com',
          region: 'fr-par',
          access_key: 'cle-factice',
          secret_key: 'valeur-factice',
        },
      },
      contentType: vnd('bucket'),
      status: 201,
    },
    // Azure Blob (2026-10-27, `AzureBucketStorageAdapter`) : clé du compte, ou principal de service.
    {
      name: 'E déclarer un bucket Azure (clé du compte)',
      method: 'POST',
      path: '/buckets',
      body: {
        name: 'mesures-azure',
        uri: {
          type: 'azure',
          path: 'https://compteexemple.blob.core.windows.net/graal-preuve/mesures',
          account_key: 'cle-factice',
        },
      },
      contentType: vnd('bucket'),
      status: 201,
    },
    {
      name: 'E déclarer un bucket Azure (principal de service)',
      method: 'POST',
      path: '/buckets',
      body: {
        name: 'mesures-azure-sp',
        uri: {
          type: 'azure',
          path: 'abfss://graal-preuve@compteexemple.dfs.core.windows.net',
          tenant_id: '00000000-0000-0000-0000-000000000000',
          client_id: '00000000-0000-0000-0000-000000000001',
          client_secret: 'valeur-factice',
        },
      },
      contentType: vnd('bucket'),
      status: 201,
    },
    {
      name: 'E modifier un bucket (nom, point d’accès)',
      method: 'PATCH',
      path: `/buckets/${BUCKET}`,
      body: [
        { op: 'replace', path: '/name', value: 'energie-demo-v2' },
        { op: 'replace', path: '/uri/endpoint', value: 'https://s3.fr-par.example.com' },
      ],
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'E modifier un bucket inconnu',
      method: 'PATCH',
      path: '/buckets/bkt_inconnu',
      body: [{ op: 'replace', path: '/name', value: 'x' }],
      contentType: PATCH_TYPE,
      status: 404,
    },
    {
      name: 'E créer un dossier (fichier vide « keep », comme le legacy)',
      method: 'POST',
      path: `/buckets/${BUCKET}/data`,
      query: 'path=archives%2F',
      accept: '*/*',
      parts: [{ name: 'filename', filename: 'keep', type: 'application/octet-stream', content: '' }],
      status: 201,
    },
    { name: 'E supprimer un bucket', method: 'DELETE', path: `/buckets/${BUCKET}`, status: 202 },
    { name: 'E supprimer un bucket inconnu', method: 'DELETE', path: '/buckets/bkt_inconnu', status: 404 },
  ];
}
