// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Rapport d'exécution d'un run (lot L4, ADR 0083 §4) — `getRunReport` de `merged.yaml`,
 * `GET /jobs/{jobId}/runs/{runId}/report`. Un format de la PLATEFORME, pas d'un outil : n'importe quel
 * run (dbt, un script, une image personnalisée) le déclare par une ligne `GRAAL_RUN_REPORT {…}` de son
 * journal. `producer` n'est qu'un libellé ; l'écran ne connaît que `outcome`, l'issue normalisée.
 * Un run sans rapport répond 200 à listes vides (`available: false`), jamais 404.
 * Route servie en `application/json` (prédicat `accept(APPLICATION_JSON)` du routeur).
 */
export const RUN_OUTCOMES = ['failure', 'warning', 'unknown', 'skipped', 'success'] as const;
export type RunOutcome = (typeof RUN_OUTCOMES)[number];
export const asRunOutcome = (value: unknown): RunOutcome =>
  RUN_OUTCOMES.find((outcome) => outcome === value) ?? 'unknown';

export type RunReportInvocation = {
  command?: string;
  exit_code?: number;
  elapsed?: number;
  truncated?: boolean;
};

export type RunReportStep = {
  id?: string;
  name?: string;
  kind?: string;
  invocation?: string;
  status?: string;
  outcome?: string;
  duration_seconds?: number;
  rows_affected?: number;
  failures?: number;
  message?: string;
  depends_on?: string[];
};

export type RunReport = {
  run_id?: string;
  available?: boolean;
  producer?: string;
  invocations?: RunReportInvocation[];
  steps?: RunReportStep[];
};

export const getRunReport = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<RunReport>({
    url: `/jobs/${encodeURIComponent(jobId)}/runs/${encodeURIComponent(runId)}/report`,
    method: 'GET',
    headers: { Accept: 'application/json' },
    signal,
  });

export const runReportQuery = (tenant: string, jobId: string, runId: string) =>
  queryOptions({
    queryKey: ['tenant', tenant, 'jobs', jobId, 'runs', runId, 'report'] as const,
    queryFn: ({ signal }) => getRunReport(jobId, runId, signal),
  });

/** Échecs d'abord (puis avertissements, inconnues, ignorées, réussies), puis les plus longues, puis l'ordre du rapport. */
export function orderSteps(steps: RunReportStep[]): RunReportStep[] {
  const rank = (step: RunReportStep) => RUN_OUTCOMES.indexOf(asRunOutcome(step.outcome));
  return steps
    .map((step, index) => ({ step, index }))
    .sort(
      (a, b) =>
        rank(a.step) - rank(b.step) ||
        (b.step.duration_seconds ?? 0) - (a.step.duration_seconds ?? 0) ||
        a.index - b.index,
    )
    .map(({ step }) => step);
}

/** Nombre d'étapes par issue, pour le résumé. */
export function countOutcomes(steps: RunReportStep[]): Record<RunOutcome, number> {
  const counts = Object.fromEntries(RUN_OUTCOMES.map((outcome) => [outcome, 0])) as Record<
    RunOutcome,
    number
  >;
  for (const step of steps) counts[asRunOutcome(step.outcome)] += 1;
  return counts;
}
