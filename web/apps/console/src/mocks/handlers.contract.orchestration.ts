// SPDX-License-Identifier: Apache-2.0
import { NOW } from '@/features/design-lab/fixtures';
import { MOCK_PROJECT_ID } from './db';
import { MOCK_JOB_ID, MOCK_WORKFLOW_ID } from './social-db';

/**
 * Contract test cases for orchestration (2026-10-10, ADR 0046): step attempts, backfills,
 * triggers (`handlers.contract.test.ts` adds them to `CASES`).
 */
export type OrchestrationCase = {
  name: string;
  method: 'GET' | 'POST' | 'PATCH' | 'DELETE';
  path: string;
  body?: unknown;
  contentType?: string;
  status: number;
  /** Prepares the mock state before the request (reset between two cases). */
  setup?: () => void;
};

const JSON_TYPE = 'application/json';
const PATCH_TYPE = 'application/json-patch+json;charset=UTF-8';

export function orchestrationCases(): OrchestrationCase[] {
  // A period in the PAST relative to the frozen clock of the fixtures.
  const day = 86_400_000;
  const backfill = {
    start: new Date(NOW.getTime() - 3 * day).toISOString(),
    end: new Date(NOW.getTime() - day).toISOString(),
    max_parallel: 2,
  };
  return [
    {
      name: 'O step attempts of a run',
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
      name: 'O create a job backfill',
      method: 'POST',
      path: `/jobs/${MOCK_JOB_ID}/backfills`,
      body: backfill,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'O create a workflow backfill',
      method: 'POST',
      path: `/workflows/${MOCK_WORKFLOW_ID}/backfills`,
      body: backfill,
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'O read a backfill',
      method: 'GET',
      path: `/workflows/${MOCK_WORKFLOW_ID}/backfills/bf_conso_sept`,
      status: 200,
    },
    {
      name: 'O read an unknown job backfill',
      method: 'GET',
      path: `/jobs/${MOCK_JOB_ID}/backfills/unknown`,
      status: 404,
    },
    {
      name: 'O cancel a backfill',
      method: 'DELETE',
      path: `/workflows/${MOCK_WORKFLOW_ID}/backfills/bf_conso_sept`,
      status: 202,
    },
    {
      name: 'O cancel an unknown job backfill',
      method: 'DELETE',
      path: `/jobs/${MOCK_JOB_ID}/backfills/unknown`,
      status: 404,
    },
    {
      name: 'O triggers of a project',
      method: 'GET',
      path: `/projects/${MOCK_PROJECT_ID}/triggers`,
      status: 200,
    },
    {
      name: 'O create a webhook trigger',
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
    { name: 'O read a trigger', method: 'GET', path: '/triggers/trg_after_ingestion', status: 200 },
    {
      name: 'O turn off a trigger',
      method: 'PATCH',
      path: '/triggers/trg_after_ingestion',
      body: [{ op: 'replace', path: '/enabled', value: false }],
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'O log of a trigger',
      method: 'GET',
      path: '/triggers/trg_after_ingestion/events',
      status: 200,
    },
    {
      name: 'O renew the secret of a webhook',
      method: 'POST',
      path: '/triggers/trg_ci/secret',
      status: 200,
    },
    { name: 'O delete a trigger', method: 'DELETE', path: '/triggers/trg_ci', status: 202 },
  ];
}
