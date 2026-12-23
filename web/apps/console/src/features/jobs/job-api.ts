// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import type { ContractJob } from '@/api/contract';

/**
 * `POST /projects/{projectId}/jobs` — `createJobForProject` in the contract (`merged.yaml`), body and
 * response `Job`, media type `application/vnd.graal.systems.v1.job+json` (hence `resource: 'job'`).
 *
 * TODO generated client: the operation is missing from the console client (`src/api/contract.ts` has
 * no job creation) and `web/packages/api` is regenerated from `backend/protocol` by C7.
 * This local typed call disappears in favor of the orval client once it is there.
 *
 * Expected responses: 201 (the backend answers `created`, the contract declares 200), 400 if the body
 * is incomplete, 409 if the name already exists in the project, and **501 `feature_disabled`** for a
 * job type not yet proven (C10 allowlist) — which the wizard displays as "feature
 * unavailable", never as a red error.
 */
export const createJob = (projectId: string, job: Record<string, unknown>) =>
  apiFetch<ContractJob>({ url: `/projects/${projectId}/jobs`, method: 'POST', data: job, resource: 'job' });
