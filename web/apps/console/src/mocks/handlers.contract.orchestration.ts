// SPDX-License-Identifier: Apache-2.0
import { NOW } from '@/features/design-lab/fixtures';
import { MOCK_PROJECT_ID } from './db';
import { MOCK_JOB_ID, MOCK_WORKFLOW_ID } from './social-db';

/**
 * Cas du test de contrat pour l'orchestration (2026-10-10, ADR 0046) : tentatives d'étape, backfills,
 * déclencheurs (`handlers.contract.test.ts` les ajoute à `CASES`).
 */
export type OrchestrationCase = {
  name: string;
  method: 'GET' | 'POST' | 'PATCH' | 'DELETE';
  path: string;
  body?: unknown;
  contentType?: string;
  status: number;
  /** Prépare l'état du mock avant la requête (remis à zéro entre deux cas). */
  setup?: () => void;
};

const JSON_TYPE = 'application/json';
const PATCH_TYPE = 'application/json-patch+json;charset=UTF-8';

export function orchestrationCases(): OrchestrationCase[] {
  // Une période PASSÉE par rapport à l'horloge figée des fixtures.
  const day = 86_400_000;
  const backfill = {
    start: new Date(NOW.getTime() - 3 * day).toISOString(),
    end: new Date(NOW.getTime() - day).toISOString(),
    max_parallel: 2,
  };
  return [
    {
      name: 'O tentatives d’étape d’un run',
      method: 'GET',
      path: `/workflows/${MOCK_WORKFLOW_ID}/runs/wfr_conso_42/steps`,
      status: 200,
    },
    {
      name: 'O backfills d’un workflow',
      method: 'GET',
      path: `/workflows/${MOCK_WORKFLOW_ID}/backfills`,
      status: 200,
    },
    { name: 'O backfills d’un job', method: 'GET', path: `/jobs/${MOCK_JOB_ID}/backfills`, status: 200 },
    {
      name: 'O créer un backfill de job',
      method: 'POST',
      path: `/jobs/${MOCK_JOB_ID}/backfills`,
      body: backfill,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'O créer un backfill de workflow',
      method: 'POST',
      path: `/workflows/${MOCK_WORKFLOW_ID}/backfills`,
      body: backfill,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'O lire un backfill',
      method: 'GET',
      path: `/workflows/${MOCK_WORKFLOW_ID}/backfills/bf_conso_sept`,
      status: 200,
    },
    {
      name: 'O lire un backfill de job inconnu',
      method: 'GET',
      path: `/jobs/${MOCK_JOB_ID}/backfills/inconnu`,
      status: 404,
    },
    {
      name: 'O annuler un backfill',
      method: 'DELETE',
      path: `/workflows/${MOCK_WORKFLOW_ID}/backfills/bf_conso_sept`,
      status: 202,
    },
    {
      name: 'O annuler un backfill de job inconnu',
      method: 'DELETE',
      path: `/jobs/${MOCK_JOB_ID}/backfills/inconnu`,
      status: 404,
    },
    {
      name: 'O déclencheurs d’un projet',
      method: 'GET',
      path: `/projects/${MOCK_PROJECT_ID}/triggers`,
      status: 200,
    },
    {
      name: 'O créer un déclencheur webhook',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/triggers`,
      body: {
        name: 'ci',
        type: 'webhook',
        target_kind: 'job',
        target_id: MOCK_JOB_ID,
        infrastructure_id: 'inf_graal_run',
      },
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'O lire un déclencheur', method: 'GET', path: '/triggers/trg_apres_ingestion', status: 200 },
    {
      name: 'O couper un déclencheur',
      method: 'PATCH',
      path: '/triggers/trg_apres_ingestion',
      body: [{ op: 'replace', path: '/enabled', value: false }],
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'O journal d’un déclencheur',
      method: 'GET',
      path: '/triggers/trg_apres_ingestion/events',
      status: 200,
    },
    {
      name: 'O renouveler le secret d’un webhook',
      method: 'POST',
      path: '/triggers/trg_ci/secret',
      status: 200,
    },
    { name: 'O supprimer un déclencheur', method: 'DELETE', path: '/triggers/trg_ci', status: 202 },
  ];
}
