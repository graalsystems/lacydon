// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';

/**
 * Usage series of a workspace, an endpoint and a project (ADR 0053):
 * `getMetricsForWorkspace`, `getMetricsForEndpoint`, `getMetricsForProject`. A deterministic series
 * per metric over the requested window: 120 points at most, one every 30 s or more spaced out to
 * cover the whole window (the backend lengthens its step the same way); `metric` other than
 * `cpu`/`memory` → 400, like the backend.
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const SCALE: Record<string, number> = { cpu: 0.8, memory: 900 };

function series(request: Request, seedText: string) {
  const url = new URL(request.url);
  const metric = url.searchParams.get('metric') ?? '';
  if (!(metric in SCALE)) {
    return HttpResponse.json(
      {
        code: 'WRONG_TYPE_PARAMETER',
        message: `Parameter metric is expected to be one of cpu, memory, got value: ${metric}`,
      },
      { status: 400, headers: MEDIA('error') },
    );
  }
  const to = Date.parse(url.searchParams.get('to') ?? '') || Date.now();
  const from = Date.parse(url.searchParams.get('from') ?? '') || to - 3_600_000;
  const step = Math.max(30_000, Math.ceil((to - from) / 120));
  const count = Math.max(1, Math.min(120, Math.floor((to - from) / step)));
  const seed = [...seedText].reduce((sum, char) => sum + char.charCodeAt(0), 0);
  const points = Array.from({ length: count }, (_, index) => ({
    at: new Date(from + index * step).toISOString(),
    value: Math.round((SCALE[metric] ?? 1) * (0.6 + 0.3 * Math.sin((index + seed) / 5)) * 1000) / 1000,
  }));
  return HttpResponse.json(points);
}

export function usageHandlers() {
  return [
    http.get(route('/workspaces/:workspaceId/metrics'), ({ params, request }) =>
      series(request, String(params['workspaceId'])),
    ),
    http.get(route('/projects/:projectId/endpoints/:endpointId/metrics'), ({ params, request }) =>
      series(request, String(params['endpointId'])),
    ),
    // 2026-10-23: Metrics screen of a project (porting README #28). The media type is `application/json`
    // (`RestApiConfig`: `accept(APPLICATION_JSON)`), as in the contract.
    http.get(route('/projects/:projectId/metrics'), ({ params, request }) =>
      series(request, String(params['projectId'])),
    ),
  ];
}
