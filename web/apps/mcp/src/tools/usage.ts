// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { id, isoDate } from './shared.ts';
import { assertProjectAllowed, defineTool } from './types.ts';

/**
 * `get_usage_metrics` (ADR 0053) : l'usage CPU (cœurs) et mémoire (Mio) d'un run, d'un job, d'un
 * projet, d'un espace de travail ou d'un endpoint, relevé par graal-api sur l'API `metrics.k8s.io`
 * toutes les 30 s ; au-delà de 7 jours, des moyennes horaires gardées 90 jours. Une seule opération du contrat par périmètre ; le droit de lecture est celui de
 * l'objet (graal-api). La sortie est résumée pour un modèle : dernière valeur, min, max, moyenne,
 * et les points (120 au plus, les plus récents).
 */
const MAX_POINTS = 120;

type Point = { at?: unknown; value?: unknown };

function summarise(points: Point[]) {
  const clean = points
    .filter(
      (point): point is { at: string; value: number } =>
        typeof point.at === 'string' && typeof point.value === 'number',
    )
    .sort((a, b) => a.at.localeCompare(b.at));
  const values = clean.map((point) => point.value);
  const round = (value: number) => Math.round(value * 1000) / 1000;
  return {
    count: clean.length,
    ...(values.length
      ? {
          last: round(values[values.length - 1]!),
          min: round(Math.min(...values)),
          max: round(Math.max(...values)),
          mean: round(values.reduce((sum, value) => sum + value, 0) / values.length),
        }
      : {}),
    points: clean.slice(-MAX_POINTS),
    truncated: clean.length > MAX_POINTS,
  };
}

export const getUsageMetrics = defineTool({
  name: 'get_usage_metrics',
  title: 'Get CPU and memory usage',
  description:
    'CPU usage (in cores) and memory usage (in MiB) over a time window, summed over the pods of a run, a job ' +
    '(all its runs), a project (its runs, workspaces and endpoints), a workspace or a serving endpoint. Sampled ' +
    'every 30 s from the Kubernetes metrics API; points older than 7 days are hourly averages (kept 90 days). ' +
    'Give exactly one scope: `run` needs `job_id` and `run_id`, ' +
    '`job` needs `job_id`, `project` needs `project_id`, `workspace` needs `workspace_id`, `endpoint` needs ' +
    '`project_id` and `endpoint_id`. Defaults to the last hour. Returns last, min, max, mean and the points.',
  readOnly: true,
  inputShape: {
    scope: z.enum(['run', 'job', 'project', 'workspace', 'endpoint']).describe('What to measure.'),
    metric: z.enum(['cpu', 'memory']).describe('cpu (cores) or memory (MiB).'),
    job_id: id('The job (scopes run and job).').optional(),
    run_id: id('The run (scope run).').optional(),
    project_id: id('The project (scopes project and endpoint).').optional(),
    workspace_id: id('The workspace (scope workspace).').optional(),
    endpoint_id: id('The serving endpoint (scope endpoint).').optional(),
    from: isoDate('Start of the window, ISO 8601 (default: one hour before `to`).').optional(),
    to: isoDate('End of the window, ISO 8601 (default: now).').optional(),
  },
  operations: [
    {
      method: 'GET',
      path: '/jobs/{jobId}/runs/{runId}/metrics',
      operationId: 'getMetricsForRun',
      when: 'scope run',
    },
    { method: 'GET', path: '/jobs/{jobId}/metrics', operationId: 'getMetricsForJob', when: 'scope job' },
    {
      method: 'GET',
      path: '/projects/{projectId}/metrics',
      operationId: 'getMetricsForProject',
      when: 'scope project',
    },
    {
      method: 'GET',
      path: '/workspaces/{workspaceId}/metrics',
      operationId: 'getMetricsForWorkspace',
      when: 'scope workspace',
    },
    {
      method: 'GET',
      path: '/projects/{projectId}/endpoints/{endpointId}/metrics',
      operationId: 'getMetricsForEndpoint',
      when: 'scope endpoint',
    },
  ],
  async run(context, args) {
    const need = (value: string | undefined, name: string): string => {
      if (!value) throw new TypeError(`${name} is required for scope ${args.scope}`);
      return value;
    };
    const enc = encodeURIComponent;
    let path: string;
    switch (args.scope) {
      case 'run':
        path = `/jobs/${enc(need(args.job_id, 'job_id'))}/runs/${enc(need(args.run_id, 'run_id'))}/metrics`;
        break;
      case 'job':
        path = `/jobs/${enc(need(args.job_id, 'job_id'))}/metrics`;
        break;
      case 'project':
        assertProjectAllowed(context.tenant, need(args.project_id, 'project_id'));
        path = `/projects/${enc(args.project_id!)}/metrics`;
        break;
      case 'workspace':
        path = `/workspaces/${enc(need(args.workspace_id, 'workspace_id'))}/metrics`;
        break;
      case 'endpoint':
        assertProjectAllowed(context.tenant, need(args.project_id, 'project_id'));
        path = `/projects/${enc(args.project_id!)}/endpoints/${enc(need(args.endpoint_id, 'endpoint_id'))}/metrics`;
        break;
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path,
      query: {
        metric: args.metric,
        ...(args.from ? { from: args.from } : {}),
        ...(args.to ? { to: args.to } : {}),
      },
      accept: 'application/json',
    });
    return {
      scope: args.scope,
      metric: args.metric,
      unit: args.metric === 'cpu' ? 'cores' : 'MiB',
      ...summarise(Array.isArray(data) ? (data as Point[]) : []),
    };
  },
});

export const usageReadTools = [getUsageMetrics];
