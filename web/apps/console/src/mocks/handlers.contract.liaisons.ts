// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { BINDINGS_KEY, jobDefaults, toJobPayload } from '@/features/jobs/job-types';
import { db, MOCK_BOUND_JOB_IDS, MOCK_PROJECT_ID } from './db';
import type { OrchestrationCase } from './handlers.contract.orchestration';

/**
 * Cas du test de contrat pour les connexions LIÉES à un job (ADR 0109) : création et PATCH qui portent
 * `options.connection_bindings` (corps produits par le VRAI `toJobPayload` et par `toJsonPatch`, ce que la
 * console envoie), relecture d'un job lié, et les refus 400 `JOB_INVALID` du mock (mêmes règles que
 * `ConnectionBindingRules`). `handlers.contract.test.ts` les ajoute à `CASES`.
 */
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;
const PATCH_TYPE = 'application/json-patch+json';

const NOT_DECLARED = {
  proof:
    'JobManager.checkConnectionBindings lève JOB_INVALID (corps Error, média type error) — merged.yaml ' +
    'déclare le 400 de createJobForProject et d’updateJob sans contenu',
  symptom: 'non déclaré (aucun corps)',
};

export const LIAISONS_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'créer un job dont une liaison prend un préfixe réservé (400)': NOT_DECLARED,
  'lier une connexion sftp à un job (400)': NOT_DECLARED,
};

function patched(bindings: Record<string, string>[]) {
  const before = structuredClone(db.job('job_77d0')!);
  const after = structuredClone(before) as Record<string, unknown>;
  after['options'] = { ...(before.options ?? {}), connection_bindings: bindings };
  return toJsonPatch(before, after);
}

export function liaisonsCases(): OrchestrationCase[] {
  return [
    {
      name: 'créer un job python qui lie deux connexions du projet (201)',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/jobs`,
      body: toJobPayload(MOCK_PROJECT_ID, {
        ...jobDefaults('python'),
        name: 'essai-liaisons',
        module: 'main',
        [BINDINGS_KEY]: [
          { connection_id: 'cnx_pg_conso', role: 'source', prefix: 'SOURCE_PG' },
          { connection_id: 'cnx_pg_referentiel', role: 'destination', prefix: 'DESTINATION__POSTGRES' },
        ],
      }),
      contentType: vnd('job'),
      status: 201,
    },
    {
      name: 'créer un job dont une liaison prend un préfixe réservé (400)',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/jobs`,
      body: toJobPayload(MOCK_PROJECT_ID, {
        ...jobDefaults('python'),
        name: 'essai-reserve',
        module: 'main',
        [BINDINGS_KEY]: [{ connection_id: 'cnx_pg_conso', role: 'source', prefix: 'AWS_PG' }],
      }),
      contentType: vnd('job'),
      status: 400,
    },
    {
      name: 'lier une connexion http à un job existant (JSON Patch, 200)',
      method: 'PATCH',
      path: '/jobs/job_77d0',
      body: patched([{ connection_id: 'cnx_api_odre', role: 'source', prefix: 'ODRE' }]),
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'lier une connexion sftp à un job (400)',
      method: 'PATCH',
      path: '/jobs/job_77d0',
      body: patched([{ connection_id: 'cnx_sftp_meteo', role: 'source', prefix: 'METEO' }]),
      contentType: PATCH_TYPE,
      status: 400,
    },
    {
      name: 'un job qui lie ses connexions, relu',
      method: 'GET',
      path: `/jobs/${MOCK_BOUND_JOB_IDS.destination}`,
      status: 200,
    },
  ];
}
