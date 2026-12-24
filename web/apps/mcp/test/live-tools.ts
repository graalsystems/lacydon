// SPDX-License-Identifier: Apache-2.0
/**
 * The tools that the live suite (`live.test.ts`) exercises against the REAL `graal-api`: the 12
 * original ones (ADR 0012, minus `search` removed by ADR 0026), which carry act 7 of the demo. The tools added
 * by ADR 0022 are only exercised against the fake (`tools-more.test.ts`) — so they are NOT counted here, and the
 * live suite cannot claim them green.
 */
export const LIVE_TOOLS = [
  'list_projects',
  'list_jobs',
  'get_job',
  'get_run',
  'get_run_logs',
  'list_catalog',
  'list_bucket_files',
  'get_costs',
  'upload_code',
  'create_job',
  'run_job',
  'schedule_job',
] as const;
