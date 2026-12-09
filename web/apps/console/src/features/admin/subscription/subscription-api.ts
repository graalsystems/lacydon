// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { CostRange } from '../usage/usage-api';

/**
 * `GET /subscription-usage` (`getSubscriptionUsage`, ADR 0089, chantier 5) : la page « Abonnement » d'une installation
 * `self-hosted`. Administrateur de la PLATEFORME seul (403 sinon) ; 501 `feature_disabled`
 * (`billing.vcpu-subscription`) en `saas`. Un champ inconnu est `null`, jamais 0 : l'écran dit pourquoi.
 */
export type VcpuQuotaStatus = 'ok' | 'forbidden' | 'absent' | 'no_infrastructure' | 'error' | 'unavailable';

export type ContractSubscriptionUsage = {
  mode: 'saas' | 'self-hosted';
  period?: { from?: string; to?: string };
  vcpu_subscribed?: number | null;
  vcpu_quota?: number | null;
  vcpu_quota_status?: VcpuQuotaStatus;
  vcpu_quota_key?: string | null;
  run_namespace?: string | null;
  vcpu_in_use?: number | null;
  vcpu_peak_allocated?: number | null;
  vcpu_peak_at?: string | null;
  unsized_instance_types?: string[];
};

export const getSubscriptionUsage = (range: CostRange, signal?: AbortSignal) =>
  apiFetch<ContractSubscriptionUsage>({
    url: '/subscription-usage',
    method: 'GET',
    params: { ...range },
    signal,
  });

export const subscriptionKeys = {
  usage: (tenant: string, range: CostRange) => [tenant, 'subscription-usage', range.from, range.to] as const,
};

export const subscriptionUsageQuery = (tenant: string, range: CostRange) =>
  queryOptions({
    queryKey: subscriptionKeys.usage(tenant, range),
    queryFn: ({ signal }) => getSubscriptionUsage(range, signal),
    retry: false,
  });
