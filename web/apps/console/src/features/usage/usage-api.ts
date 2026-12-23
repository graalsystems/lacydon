// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import type { ContractMetric } from '@/api/contract';

/**
 * CPU and memory usage series (ADR 0053): read by graal-api from the `metrics.k8s.io` API
 * every 30 s, summed over the pods of the scope. `cpu` in cores, `memory` in MiB. The legacy disk
 * and network series are no longer served (400).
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

/** The window of a read: the last hour by default, rounded to the minute for the cache. */
export function lastWindow(now: Date, minutes = 60): { from: string; to: string } {
  const to = new Date(Math.ceil(now.getTime() / 60_000) * 60_000);
  return { from: new Date(to.getTime() - minutes * 60_000).toISOString(), to: to.toISOString() };
}
