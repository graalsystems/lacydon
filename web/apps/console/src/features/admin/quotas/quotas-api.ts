// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Quotas et capacité (lot L5) — `GET /quotas`, `GET /quotas/{key}`, `GET /capacity`.
 * TODO client généré : appels typés locaux tant que C7 n'a pas régénéré `@graal/api`.
 *
 * Un quota se LIT ; le locataire ne l'édite pas (ni `POST` ni `PATCH` sur `/quotas`). Relever une limite
 * passe par un ticket `quota` (`QuotaDetails`), traité par l'administrateur de la PLATEFORME, qui seul pose
 * la limite d'une organisation (`PUT /tenants/{tenantId}/quotas/{key}`, décision D6 du 2026-10-27 — non
 * appelé par la console).
 *
 * Les quotas sont APPLIQUÉS (SEC-12, 2026-10-06) : `QuotaEnforcerJobEnricher` refuse un run au-delà d'un
 * plafond (400 `QUOTA_EXCEEDED`, `shared/quota-exceeded.ts`). `limit` est le plafond effectif — portée
 * `tenant` (fixé par la plateforme pour l'organisation), sinon `sku` (l'offre), sinon `default` (défaut de la
 * plateforme : 8 vCPU et 16 Gio pour la somme des runs en cours, valeurs du chart `api.runQuotas`) ;
 * `current` de `runs.cpu.max`, `runs.memory.max` et `run.max.parallel` est l'USAGE courant (runs en cours,
 * espaces en marche), arrondi au-dessus.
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

/** `TargetInfo` : capacité d'une cible d'exécution (le tenant, ou une infrastructure). */
export type ContractTargetInfo = {
  total_nodes?: ContractCapacityRange;
  total_cpus?: ContractCapacityRange;
  total_memory?: ContractByteCapacityRange;
  availability_zones?: string[];
};

/** Les portées que le backend connaît (`QuotaManager` : tenant, puis sku, puis default). */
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

/** Mémoire Kubernetes (`256Gi`, `512Mi`, `1Ti`) → Gio, pour une jauge ; illisible → `undefined`. */
export function toGibibytes(value: string | undefined): number | undefined {
  const match = /^(\d+(?:\.\d+)?)\s*(Ki|Mi|Gi|Ti)?$/u.exec(value?.trim() ?? '');
  if (!match) return undefined;
  const amount = Number(match[1]);
  const factor = { Ki: 1 / (1024 * 1024), Mi: 1 / 1024, Gi: 1, Ti: 1024 }[match[2] ?? 'Gi'] ?? 1;
  return Math.round(amount * factor * 100) / 100;
}
