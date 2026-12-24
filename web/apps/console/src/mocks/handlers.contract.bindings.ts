// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { BINDINGS_KEY, jobDefaults, toJobPayload } from '@/features/jobs/job-types';
import { db, MOCK_BOUND_JOB_IDS, MOCK_PROJECT_ID } from './db';
import type { OrchestrationCase } from './handlers.contract.orchestration';

/**
 * Contract test cases for connections BOUND to a job (ADR 0109): creation and PATCH carrying
 * `options.connection_bindings` (bodies produced by the REAL `toJobPayload` and by `toJsonPatch`, what the
 * console sends), re-reading of a bound job, and the mock's 400 `JOB_INVALID` refusals (same rules as
 * `ConnectionBindingRules`). `handlers.contract.test.ts` adds them to `CASES`.
 */
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;
const PATCH_TYPE = 'application/json-patch+json';

const NOT_DECLARED = {
  proof:
    'JobManager.checkConnectionBindings throws JOB_INVALID (Error body, error media type) — merged.yaml ' +
    'declares the 400 of createJobForProject and of updateJob without content',
  symptom: 'not declared (no body)',
};

export const BINDINGS_CONTRACT_DEFECTS: Record<string, { proof: string; symptom: string }> = {
  'create a job with a binding that takes a reserved prefix (400)': NOT_DECLARED,
  'bind an sftp connection to a job (400)': NOT_DECLARED,
};

function patched(bindings: Record<string, string>[]) {
  const before = structuredClone(db.job('job_77d0')!);
  const after = structuredClone(before) as Record<string, unknown>;
  after['options'] = { ...(before.options ?? {}), connection_bindings: bindings };
  return toJsonPatch(before, after);
}

export function bindingsCases(): OrchestrationCase[] {
  return [
    {
      name: 'create a python job that binds two connections of the project (201)',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/jobs`,
      body: toJobPayload(MOCK_PROJECT_ID, {
        ...jobDefaults('python'),
        name: 'trial-liaisons',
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
      name: 'create a job with a binding that takes a reserved prefix (400)',
      method: 'POST',
      path: `/projects/${MOCK_PROJECT_ID}/jobs`,
      body: toJobPayload(MOCK_PROJECT_ID, {
        ...jobDefaults('python'),
        name: 'trial-reserve',
        module: 'main',
        [BINDINGS_KEY]: [{ connection_id: 'cnx_pg_conso', role: 'source', prefix: 'AWS_PG' }],
      }),
      contentType: vnd('job'),
      status: 400,
    },
    {
      name: 'bind an http connection to an existing job (JSON Patch, 200)',
      method: 'PATCH',
      path: '/jobs/job_77d0',
      body: patched([{ connection_id: 'cnx_api_odre', role: 'source', prefix: 'ODRE' }]),
      contentType: PATCH_TYPE,
      status: 200,
    },
    {
      name: 'bind an sftp connection to a job (400)',
      method: 'PATCH',
      path: '/jobs/job_77d0',
      body: patched([{ connection_id: 'cnx_sftp_meteo', role: 'source', prefix: 'METEO' }]),
      contentType: PATCH_TYPE,
      status: 400,
    },
    {
      name: 'a job that binds its connections, read back',
      method: 'GET',
      path: `/jobs/${MOCK_BOUND_JOB_IDS.destination}`,
      status: 200,
    },
  ];
}
