// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { ContractAmount } from '../billing-api';

/**
 * The "Rates" page (ADR 0089): three operations, all open to an ORDINARY member of the tenant (verified in the
 * backend, `rbac/reads-without-permission.tsv` and `PricingMemberContextTest`):
 *
 * - `GET /prices` (`findPrices`) — the price list (MONTHLY price of an instance type), read by any authenticated
 *   user (decision of 2026-10-05: the price list is the same for everyone and published on the site); writing it
 *   is reserved for the platform administrator (403 otherwise);
 * - `GET /instance-types` (`findInstanceTypes`) — the GLOBAL catalog: vCPU, memory, GPU of each type;
 * - `POST /estimations` (`createEstimation`) — the cost of a quantity (minutes × instances) at the price list,
 *   computed by `CostManager` like the costs and the invoice. Writes nothing.
 *
 * Local typed calls on `merged.yaml` ("TODO generated client"), like the rest of the Billing area.
 */
export type ContractPrice = {
  id?: string;
  amount?: ContractAmount;
  product_type?: string;
  product_reference?: string;
  created?: string;
  metadata?: Record<string, unknown>;
};

export type ContractEstimationRequest = {
  name?: string;
  currency?: string;
  /** The backend's `BigDecimal`: JSON number; the contract says string. */
  amount?: string | number;
  product_type?: 'INSTANCE' | 'BANDWIDTH' | 'SUPPORT';
  product_reference?: string;
  /** Minutes × instances for an instance type (`Usage.quantity`). */
  quantity?: number;
};

export type ContractEstimation = {
  currency?: string;
  amount?: string | number;
  requests?: ContractEstimationRequest[];
};

export const listPrices = (signal?: AbortSignal) =>
  apiFetch<ContractPrice[]>({ url: '/prices', method: 'GET', resource: 'price', signal });

export const createEstimation = (estimation: ContractEstimation, signal?: AbortSignal) =>
  apiFetch<ContractEstimation>({
    url: '/estimations',
    method: 'POST',
    resource: 'estimation',
    data: estimation,
    signal,
  });

export const pricingKeys = {
  prices: (tenant: string) => [tenant, 'prices'] as const,
  estimation: (tenant: string, estimation: ContractEstimation) =>
    [tenant, 'estimation', JSON.stringify(estimation.requests ?? [])] as const,
};

export const pricesQuery = (tenant: string) =>
  queryOptions({
    queryKey: pricingKeys.prices(tenant),
    queryFn: ({ signal }) => listPrices(signal),
  });

/** An estimate is a pure computation: same request, same response — kept 5 min, never rerun in a loop. */
export const estimationQuery = (tenant: string, estimation: ContractEstimation) =>
  queryOptions({
    queryKey: pricingKeys.estimation(tenant, estimation),
    queryFn: ({ signal }) => createEstimation(estimation, signal),
    staleTime: 5 * 60_000,
    retry: false,
  });
