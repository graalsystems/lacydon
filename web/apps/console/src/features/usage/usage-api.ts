// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import type { ContractMetric } from '@/api/contract';

/**
 * Séries d'usage CPU et mémoire (ADR 0053) : relevées par graal-api sur l'API `metrics.k8s.io`
 * toutes les 30 s, sommées sur les pods du périmètre. `cpu` en cœurs, `memory` en Mio. Les séries
 * disque et réseau du legacy ne sont plus servies (400).
 */
export const USAGE_METRICS = ['cpu', 'memory'] as const;
export type UsageMetric = (typeof USAGE_METRICS)[number];

export type UsageScope =
  | { kind: 'workspace'; workspaceId: string }
  | { kind: 'endpoint'; projectId: string; endpointId: string }
  | { kind: 'project'; projectId: string };

const enc = encodeURIComponent;

export function usageUrl(scope: UsageScope): string {
  switch (scope.kind) {
    case 'workspace':
      return `/workspaces/${enc(scope.workspaceId)}/metrics`;
    case 'endpoint':
      return `/projects/${enc(scope.projectId)}/endpoints/${enc(scope.endpointId)}/metrics`;
    case 'project':
      return `/projects/${enc(scope.projectId)}/metrics`;
  }
}

export const getUsage = (
  scope: UsageScope,
  params: { metric: UsageMetric; from: string; to: string },
  signal?: AbortSignal,
) => apiFetch<ContractMetric[]>({ url: usageUrl(scope), method: 'GET', params, signal });

/** La fenêtre d'une lecture : la dernière heure par défaut, arrondie à la minute pour le cache. */
export function lastWindow(now: Date, minutes = 60): { from: string; to: string } {
  const to = new Date(Math.ceil(now.getTime() / 60_000) * 60_000);
  return { from: new Date(to.getTime() - minutes * 60_000).toISOString(), to: to.toISOString() };
}
