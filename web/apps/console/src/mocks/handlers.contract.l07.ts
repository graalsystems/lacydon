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
 * Cas du test de contrat pour le lot L07 (`handlers.contract.test.ts` les ajoute à `CASES`) :
 * connexions de données, lignage, qualité, recherche du catalogue, aperçu par étape. Les corps de
 * requête sortent des MÊMES encodeurs que les écrans (formulaire de connexion, définition, aperçu) :
 * ce que la console envoie est validé contre `merged.yaml`.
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

/** La connexion `pg-conso` de la graine, telle que l'écran de définition la lit. */
const PG_SEED = {
  id: 'cnx_pg_conso',
  name: 'pg-conso',
  description: 'Base de consommation horaire du distributeur (lecture seule).',
  type: 'postgresql',
  project_id: MOCK_PROJECT_ID,
  host: 'pg-conso.energie-demo.internal',
  port: 5432,
  database: 'conso',
  schema: 'public',
  username: 'lecteur',
  secret_id: 'pg-conso-lecteur',
  ssl_mode: 'require' as const,
};

export function l07Cases(): L07Case[] {
  const created = toConnectionPayload(
    {
      ...connectionDefaults('postgresql'),
      name: 'pg-reseau',
      host: 'pg-conso.energie-demo.internal',
      database: 'reseau',
      username: 'lecteur',
      sslMode: 'verify',
      secretMode: 'existing',
      secretId: 'pg-conso-lecteur',
    },
    MOCK_PROJECT_ID,
  ).connection;
  const sftp = toConnectionPayload(
    {
      ...connectionDefaults('sftp'),
      name: 'sftp-autre',
      host: 'sftp.autre.example.fr',
      secretMode: 'existing',
      secretId: 'pg-conso-lecteur',
    },
    MOCK_PROJECT_ID,
  ).connection;
  const oauthValues = {
    ...connectionDefaults('http'),
    name: 'api-interne',
    baseUrl: 'https://api.interne.example.fr',
    authType: 'oauth2-client-credentials',
    tokenUrl: 'https://login.microsoftonline.com/tenant/oauth2/v2.0/token',
    clientId: 'app-graal',
    scope: 'api://interne/.default',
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
      description: 'Base de consommation (réplica).',
    }),
  );
  return [
    // --- connexions --------------------------------------------------------------------------
    { name: 'L07 connexions du projet', method: 'GET', path: CONNECTIONS, status: 200 },
    {
      name: 'L07 connexions d’un projet inconnu',
      method: 'GET',
      path: '/projects/prj_inconnu/connections',
      status: 404,
    },
    {
      name: 'L07 créer une connexion PostgreSQL',
      method: 'POST',
      path: CONNECTIONS,
      body: created,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'L07 créer une connexion S3',
      method: 'POST',
      path: CONNECTIONS,
      body: s3,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'L07 un secret lié à une autre destination est refusé',
      method: 'POST',
      path: CONNECTIONS,
      body: sftp,
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'L07 créer une connexion OAuth (client_credentials)',
      method: 'POST',
      path: CONNECTIONS,
      body: oauth,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'L07 OAuth : le secret doit être lié à l’hôte du point de jeton',
      method: 'POST',
      path: CONNECTIONS,
      body: oauthJwt,
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'L07 OAuth : l’URL de base est en https',
      method: 'POST',
      path: CONNECTIONS,
      body: { ...oauth, base_url: 'http://api.interne.example.fr' },
      contentType: JSON_TYPE,
      status: 400,
    },
    { name: 'L07 une connexion', method: 'GET', path: PG, status: 200 },
    { name: 'L07 une connexion inconnue', method: 'GET', path: `${CONNECTIONS}/cnx_inconnue`, status: 404 },
    {
      name: 'L07 définir une connexion (JSON Patch)',
      method: 'PATCH',
      path: PG,
      body: edit,
      contentType: 'application/json-patch+json',
      status: 200,
    },
    {
      name: 'L07 épingler l’empreinte SFTP',
      method: 'PATCH',
      path: SFTP,
      body: [{ op: 'add', path: '/host_key', value: 'SHA256:q3Vb8m0Z5xR1yTqk2pLw7nE4sA9cD6fH0jK3uV5iO2g' }],
      contentType: 'application/json-patch+json',
      status: 200,
    },
    // ADR 0108 : la connexion de la plateforme d'une base gérée (data_warehouse_id, managed), et ses refus.
    {
      name: 'ADR 0108 la connexion d’une base gérée',
      method: 'GET',
      path: `${CONNECTIONS}/cnx_pg_referentiel`,
      status: 200,
    },
    {
      name: 'ADR 0108 son hôte ne se modifie pas',
      method: 'PATCH',
      path: `${CONNECTIONS}/cnx_pg_referentiel`,
      body: [{ op: 'replace', path: '/host', value: '10.0.0.1' }],
      contentType: 'application/json-patch+json',
      status: 400,
    },
    {
      name: 'ADR 0108 elle ne se supprime pas à la main',
      method: 'DELETE',
      path: `${CONNECTIONS}/cnx_pg_referentiel`,
      status: 400,
    },
    {
      name: 'L07 supprimer une connexion',
      method: 'DELETE',
      path: `${CONNECTIONS}/cnx_hdfs_lac`,
      status: 202,
    },
    { name: 'L07 tester une connexion', method: 'POST', path: `${PG}/test`, body: {}, status: 200 },
    {
      name: 'L07 tester un SFTP sans empreinte',
      method: 'POST',
      path: `${SFTP}/test`,
      body: {},
      status: 200,
    },
    {
      name: 'L07 inspecter une base',
      method: 'POST',
      path: `${PG}/inspect`,
      body: { limit: 20 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'L07 inspecter une table',
      method: 'POST',
      path: `${PG}/inspect`,
      body: { object: 'public.consommation_horaire', limit: 20 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'L07 inspecter un dossier SFTP',
      method: 'POST',
      path: `${SFTP}/inspect`,
      body: { object: 'normales/', limit: 20 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'L07 inspecter, limite hors bornes',
      method: 'POST',
      path: `${PG}/inspect`,
      body: { limit: 500 },
      status: 400,
    },
    // --- lignage et qualité ------------------------------------------------------------------
    {
      name: 'L07 jeux du lignage',
      method: 'GET',
      path: '/lineage/datasets',
      query: 'limit=200',
      status: 200,
    },
    {
      name: 'L07 jeux du lignage, recherche',
      method: 'GET',
      path: '/lineage/datasets',
      query: 'search=tmoy&limit=200',
      status: 200,
    },
    {
      name: 'L07 graphe d’un jeu',
      method: 'GET',
      path: '/lineage/graph',
      query: `namespace=${encodeURIComponent('s3://energie-demo')}&name=${encodeURIComponent('curated/conso_temperature')}&depth=2`,
      status: 200,
    },
    {
      name: 'L07 graphe d’un jeu inconnu',
      method: 'GET',
      path: '/lineage/graph',
      query: 'namespace=s3%3A%2F%2Finconnu&name=rien',
      status: 404,
    },
    { name: 'L07 événements OpenLineage d’un run', method: 'GET', path: `${RUN}/lineage`, status: 200 },
    { name: 'L07 rapport de qualité d’un run', method: 'GET', path: `${RUN}/quality`, status: 200 },
    {
      name: 'L07 un run sans rapport de qualité',
      method: 'GET',
      path: '/jobs/job_8f2c/runs/run_8f2c_1284/quality',
      status: 404,
    },
    // --- recherche du catalogue --------------------------------------------------------------
    {
      name: 'L07 rechercher dans le catalogue',
      method: 'GET',
      path: '/tables',
      query: 'search=tmoy&limit=50',
      status: 200,
    },
    // --- aperçu par étape --------------------------------------------------------------------
    {
      name: 'L07 lancer l’aperçu d’une étape',
      method: 'POST',
      path: `/jobs/${LINEAGE_JOB.id}/previews`,
      body: toPreviewInput({ task: 'agregat', limit: 100 }),
      contentType: JSON_TYPE,
      status: 202,
    },
    {
      name: 'L07 aperçu d’une étape inconnue',
      method: 'POST',
      path: `/jobs/${LINEAGE_JOB.id}/previews`,
      body: toPreviewInput({ task: 'inconnue', limit: 100 }),
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'L07 relire un aperçu',
      method: 'GET',
      path: `/jobs/${LINEAGE_JOB.id}/previews/${SEED_PREVIEW_ID}`,
      status: 200,
    },
    {
      name: 'L07 aperçu inconnu',
      method: 'GET',
      path: `/jobs/${LINEAGE_JOB.id}/previews/prv_inconnu`,
      status: 404,
    },
    // --- la table que le lignage verse au catalogue -------------------------------------------
    {
      name: 'L07 table de la couche lineage',
      method: 'GET',
      path: `/layers/lineage/databases/${encodeURIComponent('s3://energie-demo')}/tables/${encodeURIComponent('curated/conso_temperature')}`,
      status: 200,
    },
  ];
}

/**
 * Aucun écart déclaré : `Table1.metadata` est typé `additionalProperties: {type: object}` au contrat
 * alors que le lignage y range des CHAÎNES (`LineageManager#syncOutputs`), mais le validateur de
 * `src/test/openapi.ts` ne descend pas dans `additionalProperties` (mesuré le 2026-10-11 : le cas
 * « table de la couche lineage » passe sans exception). À corriger au contrat (`type: string`).
 */
export const L07_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {};
