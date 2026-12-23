// SPDX-License-Identifier: Apache-2.0
import { vndMediaType } from '@graal/api';

/**
 * "Copy as…" of the run detail: two formats, and only two.
 *
 * What the 27/09 review found (CW-10, `run-detail.tsx` l.45-47), and which is fixed here:
 *   - the curl targeted `https://api.graal.systems/runs/{id}/logs` with a hardcoded
 *     `X-Tenant: energie-demo`: neither the `/api/v1` prefix, nor the `jobId`, nor the real host, nor
 *     the current tenant. The route is `GET /jobs/{jobId}/runs/{runId}/logs` (`getLogs`), on the
 *     console host (ADR 0006);
 *   - the MCP call passed `run_id` alone and a `follow` that the `get_run_logs` tool does not have: it
 *     requires `job_id` AND `run_id` (following goes through `cursor`);
 *   - the "CLI" entry offered `graal run logs`, a command that does not exist (perimeter-v1 §8).
 */
export type CopyTarget = {
  /** Absolute base of the API, `/api/v1` included (`runtimeEnv().apiUrl` resolved against the origin). */
  apiBase: string;
  tenantId: string;
  jobId: string;
  runId: string;
};

/** Absolute base of the API from `apiUrl` (relative in production: same host as the console). */
export const absoluteApiBase = (apiUrl: string, origin: string): string =>
  new URL(apiUrl.replace(/\/+$/u, ''), `${origin.replace(/\/+$/u, '')}/`).toString().replace(/\/+$/u, '');

export function curlSnippet({ apiBase, tenantId, jobId, runId }: CopyTarget): string {
  const url = `${apiBase}/jobs/${encodeURIComponent(jobId)}/runs/${encodeURIComponent(runId)}/logs`;
  return [
    `curl -sS "${url}" \\`,
    `  -H "Authorization: Bearer $GRAAL_TOKEN" \\`,
    `  -H "X-Tenant: ${tenantId}" \\`,
    `  -H "Accept: ${vndMediaType('log')}"`,
  ].join('\n');
}

/** Exact arguments of the `get_run_logs` MCP tool (`web/apps/mcp/src/tools/read.ts`). */
export const mcpArguments = ({ jobId, runId }: Pick<CopyTarget, 'jobId' | 'runId'>) => ({
  job_id: jobId,
  run_id: runId,
});

export const mcpSnippet = (target: Pick<CopyTarget, 'jobId' | 'runId'>): string =>
  `get_run_logs(${JSON.stringify(mcpArguments(target))})`;
