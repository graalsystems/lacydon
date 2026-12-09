// SPDX-License-Identifier: Apache-2.0
import { vndMediaType } from '@graal/api';

/**
 * « Copier en tant que… » du détail d'un run : deux formats, et seulement deux.
 *
 * Ce que la revue du 27/09 a relevé (CW-10, `run-detail.tsx` l.45-47), et qui est corrigé ici :
 *   - le curl visait `https://api.graal.systems/runs/{id}/logs` avec `X-Tenant: energie-demo` en
 *     dur : ni le préfixe `/api/v1`, ni le `jobId`, ni l'hôte réel, ni le tenant courant. La route
 *     est `GET /jobs/{jobId}/runs/{runId}/logs` (`getLogs`), sur l'hôte de la console (ADR 0006) ;
 *   - l'appel MCP passait `run_id` seul et un `follow` que l'outil `get_run_logs` n'a pas : il exige
 *     `job_id` ET `run_id` (le suivi passe par `cursor`) ;
 *   - l'entrée « CLI » proposait `graal run logs`, une commande qui n'existe pas (perimetre-v1 §8).
 */
export type CopyTarget = {
  /** Base absolue de l'API, `/api/v1` compris (`runtimeEnv().apiUrl` résolu sur l'origine). */
  apiBase: string;
  tenantId: string;
  jobId: string;
  runId: string;
};

/** Base absolue de l'API à partir de `apiUrl` (relatif en production : même hôte que la console). */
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

/** Arguments exacts de l'outil MCP `get_run_logs` (`web/apps/mcp/src/tools/read.ts`). */
export const mcpArguments = ({ jobId, runId }: Pick<CopyTarget, 'jobId' | 'runId'>) => ({
  job_id: jobId,
  run_id: runId,
});

export const mcpSnippet = (target: Pick<CopyTarget, 'jobId' | 'runId'>): string =>
  `get_run_logs(${JSON.stringify(mcpArguments(target))})`;
