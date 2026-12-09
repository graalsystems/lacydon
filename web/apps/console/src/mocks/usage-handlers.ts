// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';

/**
 * Séries d'usage d'un espace de travail, d'un endpoint et d'un projet (ADR 0053) :
 * `getMetricsForWorkspace`, `getMetricsForEndpoint`, `getMetricsForProject`. Une série déterministe
 * par métrique sur la fenêtre demandée : 120 points au plus, un toutes les 30 s ou plus espacés pour
 * couvrir toute la fenêtre (le backend allonge son pas de la même façon) ; `metric` hors
 * `cpu`/`memory` → 400, comme le backend.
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
    // 2026-10-23 : écran Métriques d'un projet (porting README #28). Le média est `application/json`
    // (`RestApiConfig` : `accept(APPLICATION_JSON)`), comme au contrat.
    http.get(route('/projects/:projectId/metrics'), ({ params, request }) =>
      series(request, String(params['projectId'])),
    ),
  ];
}
