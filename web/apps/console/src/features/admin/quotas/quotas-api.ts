// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Quotas and capacity (lot L5) — `GET /quotas`, `GET /quotas/{key}`, `GET /capacity`.
 * TODO generated client: local typed calls as long as C7 has not regenerated `@graal/api`.
 *
 * A quota is READ; the tenant does not edit it (neither `POST` nor `PATCH` on `/quotas`). Raising a limit
 * goes through a `quota` ticket (`QuotaDetails`), handled by the PLATFORM administrator, who alone sets
 * the limit of an organization (`PUT /tenants/{tenantId}/quotas/{key}`, decision D6 of 2026-10-27 — not
 * called by the console).
 *
 * Quotas are ENFORCED (SEC-12, 2026-10-06): `QuotaEnforcerJobEnricher` refuses a run beyond a
 * ceiling (400 `QUOTA_EXCEEDED`, `shared/quota-exceeded.ts`). `limit` is the effective ceiling — scope
 * `tenant` (set by the platform for the organization), otherwise `sku` (the offer), otherwise `default` (platform
 * default: 8 vCPU and 16 GiB for the sum of running runs, values of the chart `api.runQuotas`);
 * `current` of `runs.cpu.max`, `runs.memory.max` and `run.max.parallel` is the current USAGE (running runs,
 * running spaces), rounded up.
 */
export type ContractQuota = {
  id?: string;
  key?: string;
  level?: string;
  scope?: string;
  name?: string;
  description?: string;
  sku?: string;
  limit?: number;
  current?: number;
  created?: string;
  updated?: string;
};

export type ContractCapacityRange = { min?: number; max?: number; current?: number };
export type ContractByteCapacityRange = { min?: string; max?: string; current?: string };

/** `TargetInfo`: capacity of an execution target (the tenant, or an infrastructure). */
export type ContractTargetInfo = {
  total_nodes?: ContractCapacityRange;
  total_cpus?: ContractCapacityRange;
  total_memory?: ContractByteCapacityRange;
  availability_zones?: string[];
};

/** The scopes the backend knows (`QuotaManager`: tenant, then sku, then default). */
export const QUOTA_SCOPES = ['default', 'sku', 'tenant'] as const;
export type QuotaScope = (typeof QUOTA_SCOPES)[number];

export function isQuotaScope(scope: string | undefined): scope is QuotaScope {
  return (QUOTA_SCOPES as readonly string[]).includes(scope ?? '');
}

const enc = encodeURIComponent;

export const listQuotas = (signal?: AbortSignal) =>
  apiFetch<ContractQuota[]>({ url: '/quotas', method: 'GET', signal });

export const getQuota = (key: string, signal?: AbortSignal) =>
  apiFetch<ContractQuota>({ url: `/quotas/${enc(key)}`, method: 'GET', signal });

export const getCapacity = (signal?: AbortSignal) =>
  apiFetch<ContractTargetInfo>({ url: '/capacity', method: 'GET', signal });

export const quotaKeys = {
  quotas: (tenant: string) => [tenant, 'quotas'] as const,
  quota: (tenant: string, key: string) => [tenant, 'quota', key] as const,
  capacity: (tenant: string) => [tenant, 'capacity'] as const,
};

export const quotasQuery = (tenant: string) =>
  queryOptions({ queryKey: quotaKeys.quotas(tenant), queryFn: ({ signal }) => listQuotas(signal) });

export const quotaQuery = (tenant: string, key: string) =>
  queryOptions({ queryKey: quotaKeys.quota(tenant, key), queryFn: ({ signal }) => getQuota(key, signal) });

export const capacityQuery = (tenant: string) =>
  queryOptions({ queryKey: quotaKeys.capacity(tenant), queryFn: ({ signal }) => getCapacity(signal) });

/** Kubernetes memory (`256Gi`, `512Mi`, `1Ti`) → GiB, for a gauge; unreadable → `undefined`. */
export function toGibibytes(value: string | undefined): number | undefined {
  const match = /^(\d+(?:\.\d+)?)\s*(Ki|Mi|Gi|Ti)?$/u.exec(value?.trim() ?? '');
  if (!match) return undefined;
  const amount = Number(match[1]);
  const factor = { Ki: 1 / (1024 * 1024), Mi: 1 / 1024, Gi: 1, Ti: 1024 }[match[2] ?? 'Gi'] ?? 1;
  return Math.round(amount * factor * 100) / 100;
}
