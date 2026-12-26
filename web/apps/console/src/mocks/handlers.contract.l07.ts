// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import {
  connectionDefaults,
  connectionValues,
  toConnectionEditPayload,
  toConnectionPayload,
} from '@/features/data/connections/connection-forms';
import { toPreviewInput } from '@/features/jobs/job-preview-tab';
import { MOCK_PROJECT_ID } from './db';
import { LINEAGE_JOB, LINEAGE_RUN_ID, SEED_PREVIEW_ID } from './l07-db';

/**
 * Contract test cases for lot L07 (`handlers.contract.test.ts` adds them to `CASES`):
 * data connections, lineage, quality, catalog search, per-step preview. The request
 * bodies come from the SAME encoders as the screens (connection form, definition, preview):
 * what the console sends is validated against `merged.yaml`.
 */
export type L07Case = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  status: number;
};

const JSON_TYPE = 'application/json';
const CONNECTIONS = `/projects/${MOCK_PROJECT_ID}/connections`;
const PG = `${CONNECTIONS}/cnx_pg_conso`;
const SFTP = `${CONNECTIONS}/cnx_sftp_meteo`;
const RUN = `/jobs/${LINEAGE_JOB.id}/runs/${LINEAGE_RUN_ID}`;

/** The seed's `pg-conso` connection, as the definition screen reads it. */
const PG_SEED = {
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
  ssl_mode: 'require' as const,
};

export function l07Cases(): L07Case[] {
  const created = toConnectionPayload(
    {
      ...connectionDefaults('postgresql'),
      name: 'pg-reseau',
      host: 'pg-conso.energie-demo.internal',
      database: 'reseau',
      username: 'reader',
      sslMode: 'verify',
      secretMode: 'existing',
      secretId: 'pg-conso-reader',
    },
    MOCK_PROJECT_ID,
  ).connection;
  const sftp = toConnectionPayload(
    {
      ...connectionDefaults('sftp'),
      name: 'sftp-other',
      host: 'sftp.other.example.fr',
      secretMode: 'existing',
      secretId: 'pg-conso-reader',
    },
    MOCK_PROJECT_ID,
  ).connection;
  const oauthValues = {
    ...connectionDefaults('http'),
    name: 'internal-api',
    baseUrl: 'https://api.internal.example.fr',
    authType: 'oauth2-client-credentials',
    tokenUrl: 'https://login.microsoftonline.com/tenant/oauth2/v2.0/token',
    clientId: 'app-graal',
    scope: 'api://internal/.default',
    secretMode: 'existing',
    secretId: 'api-oauth-entra',
  };
  const oauth = toConnectionPayload(oauthValues, MOCK_PROJECT_ID).connection;
  const oauthJwt = toConnectionPayload(
    {
      ...oauthValues,
      name: 'api-google',
      authType: 'oauth2-jwt-bearer',
      tokenUrl: 'https://oauth2.googleapis.com/token',
      clientId: '',
      tokenSubject: 'agent@example.fr',
    },
    MOCK_PROJECT_ID,
  ).connection;
  const s3 = toConnectionPayload(
    { ...connectionDefaults('s3'), name: 's3-curated', bucket: 'bkt_energie_demo', path: 'curated/' },
    MOCK_PROJECT_ID,
  ).connection;
  const edit = toJsonPatch(
    PG_SEED,
    toConnectionEditPayload(PG_SEED, {
      ...connectionValues(PG_SEED),
      description: 'Consumption database (replica).',
    }),
  );
  return [
    // --- connections --------------------------------------------------------------------------
    { name: 'L07 kinds declared by add-on modules', method: 'GET', path: '/connections/kinds', status: 200 },
    { name: 'L07 project connections', method: 'GET', path: CONNECTIONS, status: 200 },
    {
      name: 'L07 connections of an unknown project',
      method: 'GET',
      path: '/projects/prj_unknown/connections',
      status: 404,
    },
    {
      name: 'L07 create a PostgreSQL connection',
      method: 'POST',
      path: CONNECTIONS,
      body: created,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'L07 create an S3 connection',
      method: 'POST',
      path: CONNECTIONS,
      body: s3,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'L07 a secret bound to another destination is refused',
      method: 'POST',
      path: CONNECTIONS,
      body: sftp,
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'L07 create an OAuth connection (client_credentials)',
      method: 'POST',
      path: CONNECTIONS,
      body: oauth,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'L07 OAuth: the secret must be bound to the token endpoint’s host',
      method: 'POST',
      path: CONNECTIONS,
      body: oauthJwt,
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'L07 OAuth: the base URL is https',
      method: 'POST',
      path: CONNECTIONS,
      body: { ...oauth, base_url: 'http://api.internal.example.fr' },
      contentType: JSON_TYPE,
      status: 400,
    },
    { name: 'L07 a connection', method: 'GET', path: PG, status: 200 },
    { name: 'L07 an unknown connection', method: 'GET', path: `${CONNECTIONS}/cnx_unknown`, status: 404 },
    {
      name: 'L07 define a connection (JSON Patch)',
      method: 'PATCH',
      path: PG,
      body: edit,
      contentType: 'application/json-patch+json',
      status: 200,
    },
    {
      name: 'L07 pin the SFTP fingerprint',
      method: 'PATCH',
      path: SFTP,
      body: [{ op: 'add', path: '/host_key', value: 'SHA256:q3Vb8m0Z5xR1yTqk2pLw7nE4sA9cD6fH0jK3uV5iO2g' }],
      contentType: 'application/json-patch+json',
      status: 200,
    },
    // ADR 0108: the platform connection of a managed database (data_warehouse_id, managed), and its refusals.
    {
      name: 'ADR 0108 the connection of a managed database',
      method: 'GET',
      path: `${CONNECTIONS}/cnx_pg_referentiel`,
      status: 200,
    },
    {
      name: 'ADR 0108 its host cannot be changed',
      method: 'PATCH',
      path: `${CONNECTIONS}/cnx_pg_referentiel`,
      body: [{ op: 'replace', path: '/host', value: '10.0.0.1' }],
      contentType: 'application/json-patch+json',
      status: 400,
    },
    {
      name: 'ADR 0108 it cannot be deleted by hand',
      method: 'DELETE',
      path: `${CONNECTIONS}/cnx_pg_referentiel`,
      status: 400,
    },
    {
      name: 'L07 delete a connection',
      method: 'DELETE',
      path: `${CONNECTIONS}/cnx_hdfs_lac`,
      status: 202,
    },
    { name: 'L07 test a connection', method: 'POST', path: `${PG}/test`, body: {}, status: 200 },
    {
      name: 'L07 test an SFTP without a fingerprint',
      method: 'POST',
      path: `${SFTP}/test`,
      body: {},
      status: 200,
    },
    {
      name: 'L07 inspect a database',
      method: 'POST',
      path: `${PG}/inspect`,
      body: { limit: 20 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'L07 inspect a table',
      method: 'POST',
      path: `${PG}/inspect`,
      body: { object: 'public.consommation_hourly', limit: 20 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'L07 inspect an SFTP folder',
      method: 'POST',
      path: `${SFTP}/inspect`,
      body: { object: 'normales/', limit: 20 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'L07 inspect, limit out of bounds',
      method: 'POST',
      path: `${PG}/inspect`,
      body: { limit: 500 },
      status: 400,
    },
    // --- lineage and quality -----------------------------------------------------------------
    {
      name: 'L07 lineage datasets',
      method: 'GET',
      path: '/lineage/datasets',
      query: 'limit=200',
      status: 200,
    },
    {
      name: 'L07 lineage datasets, search',
      method: 'GET',
      path: '/lineage/datasets',
      query: 'search=tmoy&limit=200',
      status: 200,
    },
    {
      name: 'L07 graph of a dataset',
      method: 'GET',
      path: '/lineage/graph',
      query: `namespace=${encodeURIComponent('s3://energie-demo')}&name=${encodeURIComponent('curated/conso_temperature')}&depth=2`,
      status: 200,
    },
    {
      name: 'L07 graph of an unknown dataset',
      method: 'GET',
      path: '/lineage/graph',
      query: 'namespace=s3%3A%2F%2Finconnu&name=rien',
      status: 404,
    },
    { name: 'L07 OpenLineage events of a run', method: 'GET', path: `${RUN}/lineage`, status: 200 },
    { name: 'L07 quality report of a run', method: 'GET', path: `${RUN}/quality`, status: 200 },
    {
      name: 'L07 a run without a quality report',
      method: 'GET',
      path: '/jobs/job_8f2c/runs/run_8f2c_1284/quality',
      status: 404,
    },
    // --- catalog search ----------------------------------------------------------------------
    {
      name: 'L07 search the catalog',
      method: 'GET',
      path: '/tables',
      query: 'search=tmoy&limit=50',
      status: 200,
    },
    // --- per-step preview --------------------------------------------------------------------
    {
      name: 'L07 launch the preview of a step',
      method: 'POST',
      path: `/jobs/${LINEAGE_JOB.id}/previews`,
      body: toPreviewInput({ task: 'agregat', limit: 100 }),
      contentType: JSON_TYPE,
      status: 202,
    },
    {
      name: 'L07 preview of an unknown step',
      method: 'POST',
      path: `/jobs/${LINEAGE_JOB.id}/previews`,
      body: toPreviewInput({ task: 'unknown', limit: 100 }),
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'L07 read a preview again',
      method: 'GET',
      path: `/jobs/${LINEAGE_JOB.id}/previews/${SEED_PREVIEW_ID}`,
      status: 200,
    },
    {
      name: 'L07 unknown preview',
      method: 'GET',
      path: `/jobs/${LINEAGE_JOB.id}/previews/prv_unknown`,
      status: 404,
    },
    // --- the table that lineage feeds into the catalog ----------------------------------------
    {
      name: 'L07 table of the lineage layer',
      method: 'GET',
      path: `/layers/lineage/databases/${encodeURIComponent('s3://energie-demo')}/tables/${encodeURIComponent('curated/conso_temperature')}`,
      status: 200,
    },
  ];
}

/**
 * No declared deviation: `Table1.metadata` is typed `additionalProperties: {type: object}` in the contract
 * while lineage stores STRINGS there (`LineageManager#syncOutputs`), but the validator of
 * `src/test/openapi.ts` does not descend into `additionalProperties` (measured on 2026-10-11: the case
 * "table of the lineage layer" passes without exception). To be fixed in the contract (`type: string`).
 */
export const L07_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {};
