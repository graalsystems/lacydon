// SPDX-License-Identifier: Apache-2.0
import { MOCK_PROJECT_ID } from './db';

/**
 * Contract test cases for the gaps with the Angular console filled on 2026-10-23: settings and
 * metrics of a project, creation / modification / deletion of a bucket and a warehouse. Each
 * response is validated against `merged.yaml` by `handlers.contract.test.ts`, like the others.
 */
export type DiscrepanciesCase = {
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
 * Deviations OF THE CONTRACT (the mock follows the backend): same rule as `CONTRACT_DEFECTS` of
 * `handlers.contract.test.ts` — the test requires the deviation to still be there.
 */
export const DISCREPANCIES_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'E edit a project without a name (400)': {
    proof:
      'R2dbcProjectRepositoryAdapterImpl#updateProject binds `name` (NOT NULL): a PATCH that removes it returns 400 ' +
      'MISSING_PARAMETER (app.errors.MissingField, Error body) — merged.yaml declares the 400 of updateProject without content',
    symptom: 'not declared (no body)',
  },
};

export function discrepanciesCases(): DiscrepanciesCase[] {
  return [
    // --- settings of a project ------------------------------------------------------------------
    {
      name: 'E edit a project (name, marker, labels)',
      method: 'PATCH',
      path: `/projects/${MOCK_PROJECT_ID}`,
      body: [
        { op: 'replace', path: '/name', value: 'conso-energie-v2' },
        { op: 'replace', path: '/badge', value: 'success' },
        { op: 'add', path: '/labels/criticite', value: 'high' },
      ],
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'E edit a project without a name (400)',
      method: 'PATCH',
      path: `/projects/${MOCK_PROJECT_ID}`,
      body: [{ op: 'remove', path: '/name' }],
      contentType: PATCH_TYPE,
      status: 400,
    },
    {
      name: 'E edit an unknown project',
      method: 'PATCH',
      path: '/projects/prj_unknown',
      body: [{ op: 'replace', path: '/description', value: 'x' }],
      contentType: PATCH_TYPE,
      status: 404,
    },
    { name: 'E delete a project', method: 'DELETE', path: '/projects/prj_bac_a_sable', status: 202 },
    { name: 'E delete an unknown project', method: 'DELETE', path: '/projects/prj_unknown', status: 404 },
    // --- metrics of a project (ADR 0053) --------------------------------------------------------
    {
      name: 'E CPU metrics of a project over 7 days',
      method: 'GET',
      path: `/projects/${MOCK_PROJECT_ID}/metrics`,
      query: 'metric=cpu&from=2026-10-16T10:00:00Z&to=2026-10-23T10:00:00Z',
      status: 200,
    },
    // --- SQL warehouses ---------------------------------------------------------------------------
    {
      name: 'E managed Trino without infrastructure → 501 datawarehouse.trino-platform (ADR 0104)',
      method: 'POST',
      path: '/datawarehouses',
      body: { name: 'conso-sql', description: 'Requêtes', type: 'managed', options: { type: 'trino' } },
      contentType: vnd('datawarehouse'),
      status: 501,
    },
    {
      name: 'E declare an external PostgreSQL database',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'referentiel',
        type: 'external',
        username: 'reader',
        password: 'dummy-value-pg',
        labels: { domain: 'reseau' },
        options: {
          type: 'postgresql',
          host: 'pg.internal.example',
          port: 5432,
          database: 'ref',
          ssl_mode: 'require',
        },
      },
      contentType: vnd('datawarehouse'),
      status: 201,
    },
    {
      name: 'E declare a Snowflake account (password, ADR 0094)',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'ventes-sf',
        type: 'external',
        username: 'GRAAL_READER',
        password: 'dummy-value-sf',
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
      name: 'E declare a Snowflake account (key pair, ADR 0094)',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'ventes-sf-key',
        type: 'external',
        username: 'GRAAL_SERVICE',
        password: 'dummy-key-pkcs8',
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
      name: 'E declare a DB2 database without the IBM driver → 501 datawarehouse.driver.db2',
      method: 'POST',
      path: '/datawarehouses',
      body: {
        name: 'accounting-db2',
        type: 'external',
        username: 'reader',
        password: 'dummy-value',
        options: {
          type: 'db2',
          host: 'db2.internal.example',
          port: 50000,
          database: 'BLUDB',
          ssl_mode: 'verify',
        },
      },
      contentType: vnd('datawarehouse'),
      status: 501,
    },
    {
      name: 'E edit a warehouse',
      method: 'PATCH',
      path: `/datawarehouses/${WAREHOUSE}`,
      body: [
        { op: 'replace', path: '/name', value: 'conso-sql' },
        { op: 'add', path: '/labels/criticite', value: 'high' },
      ],
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'E edit an unknown warehouse',
      method: 'PATCH',
      path: '/datawarehouses/dwh_unknown',
      body: [{ op: 'replace', path: '/name', value: 'x' }],
      contentType: PATCH_TYPE,
      status: 404,
    },
    { name: 'E delete a warehouse', method: 'DELETE', path: `/datawarehouses/${WAREHOUSE}`, status: 202 },
    {
      name: 'E delete an unknown warehouse',
      method: 'DELETE',
      path: '/datawarehouses/dwh_unknown',
      status: 404,
    },
    // --- buckets ----------------------------------------------------------------------------------
    {
      name: 'E declare an S3 bucket',
      method: 'POST',
      path: '/buckets',
      body: {
        name: 'raw-measurements',
        labels: { domain: 'reseau' },
        uri: {
          type: 's3',
          path: 's3://raw-measurements',
          endpoint: 'https://s3.fr-par.example.com',
          region: 'fr-par',
          access_key: 'dummy-key',
          secret_key: 'dummy-value',
        },
      },
      contentType: vnd('bucket'),
      status: 201,
    },
    // Azure Blob (2026-10-27, `AzureBucketStorageAdapter`): account key, or service principal.
    {
      name: 'E declare an Azure bucket (account key)',
      method: 'POST',
      path: '/buckets',
      body: {
        name: 'measurements-azure',
        uri: {
          type: 'azure',
          path: 'https://exampleaccount.blob.core.windows.net/graal-proof/measurements',
          account_key: 'dummy-key',
        },
      },
      contentType: vnd('bucket'),
      status: 201,
    },
    {
      name: 'E declare an Azure bucket (service principal)',
      method: 'POST',
      path: '/buckets',
      body: {
        name: 'measurements-azure-sp',
        uri: {
          type: 'azure',
          path: 'abfss://graal-proof@exampleaccount.dfs.core.windows.net',
          tenant_id: '00000000-0000-0000-0000-000000000000',
          client_id: '00000000-0000-0000-0000-000000000001',
          client_secret: 'dummy-value',
        },
      },
      contentType: vnd('bucket'),
      status: 201,
    },
    {
      name: 'E edit a bucket (name, endpoint)',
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
      name: 'E edit an unknown bucket',
      method: 'PATCH',
      path: '/buckets/bkt_unknown',
      body: [{ op: 'replace', path: '/name', value: 'x' }],
      contentType: PATCH_TYPE,
      status: 404,
    },
    {
      name: 'E create a folder (empty "keep" file, like the legacy)',
      method: 'POST',
      path: `/buckets/${BUCKET}/data`,
      query: 'path=archives%2F',
      accept: '*/*',
      parts: [{ name: 'filename', filename: 'keep', type: 'application/octet-stream', content: '' }],
      status: 201,
    },
    { name: 'E delete a bucket', method: 'DELETE', path: `/buckets/${BUCKET}`, status: 202 },
    { name: 'E delete an unknown bucket', method: 'DELETE', path: '/buckets/bkt_unknown', status: 404 },
  ];
}
