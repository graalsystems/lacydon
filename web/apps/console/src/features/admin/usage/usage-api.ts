// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Usage and costs (lot L5) — `GET /usages` and `GET /costs` (tags `usage` and `cost`).
 *
 * TODO generated client: these operations are not in the console client; C7 regenerates
 * `@graal/api` from `backend/protocol`. Local typed calls in the meantime.
 *
 * Shape of the dimension, read in `CostHandler` and `UsageHandler`: `for` absent = `tenant`,
 * `for=project` requires the `project=<id>` parameter (the contract lets it through `params`, an object
 * exploded into query parameters); likewise `for=job&job=<id>` and `for=workflow&workflow=<id>`.
 * `for=job:<id>` does NOT exist: the backend answers 400 WRONG_TYPE_PARAMETER — that is what
 * the Costs tabs of a job and a workflow sent until 2026-10-05 (they now go through here).
 *
 * Permissions (2026-10-05): the whole tenant requires `/tenant/admin`; a project, a job or a
 * workflow, the permission to READ it. Otherwise 403, rendered as a translated "access denied".
 */
export type UsageProductType = 'INSTANCE' | 'EGRESS' | 'LOGS' | 'SUPPORT';

export type ContractUsage = {
  product_type?: UsageProductType;
  quantity?: number;
  product_reference?: string;
  created?: string;
  dimensions?: Record<string, string>;
};

/**
 * The contract's `CostStats`. The backend serializes `total` (a `MonetaryAmount`) with `@JsonUnwrapped`
 * (`CostStatsMixin`): it most probably arrives flat, as `amount` and `currency` (INFERRED from
 * reading, not measured). `costTotal` reads both shapes.
 */
export type ContractCostStats = {
  total?: number;
  amount?: number;
  currency?: string;
  cumulative?: number[];
  budget?: number[];
  period?: string[];
  type?: string;
  by_type?: Record<string, number>;
};

export type CostDimension =
  | { kind: 'tenant' }
  | { kind: 'project'; projectId: string }
  | { kind: 'job'; jobId: string }
  | { kind: 'workflow'; workflowId: string };
export type CostRange = { from: string; to: string };

const dimensionParams = (dimension: CostDimension): Record<string, string> => {
  switch (dimension.kind) {
    case 'project':
      return { for: 'project', project: dimension.projectId };
    case 'job':
      return { for: 'job', job: dimension.jobId };
    case 'workflow':
      return { for: 'workflow', workflow: dimension.workflowId };
    default:
      return { for: 'tenant' };
  }
};

export const listUsages = (dimension: CostDimension, range: CostRange, signal?: AbortSignal) =>
  apiFetch<ContractUsage[]>({
    url: '/usages',
    method: 'GET',
    params: { ...dimensionParams(dimension), ...range },
    signal,
  });

export const getCostStats = (dimension: CostDimension, range: CostRange, signal?: AbortSignal) =>
  apiFetch<ContractCostStats>({
    url: '/costs',
    method: 'GET',
    params: { ...dimensionParams(dimension), ...range },
    signal,
  });

/**
 * The contract's `ProjectCost` (F8.12, 2026-10-10): the cost of ONE project over the window. `project_id`
 * absent = usage attached to no project (workspace without a project, warehouse, endpoint). `unpriced` names
 * the products consumed without a price in the price list (`TYPE/reference`), counted as zero.
 */
export type ContractProjectCost = {
  project_id?: string;
  amount?: number;
  currency?: string;
  by_type?: Record<string, number>;
  unpriced?: string[];
  /**
   * Utilization rate (ADR 0089, workstream 4) — contract additions, ABSENT when unknown (never 0 for "not
   * measured"): vCPU × hours and GiB × hours allocated (INSTANCE usages), consumed by the measured workloads, their
   * ratio over those same workloads, and the share of the allocated that has a measurement (`utilization_coverage`).
   */
  cpu_allocated_core_hours?: number;
  cpu_used_core_hours?: number;
  cpu_utilization?: number;
  memory_allocated_gb_hours?: number;
  memory_used_gb_hours?: number;
  memory_utilization?: number;
  utilization_coverage?: number;
};

/**
 * `GET /costs/projects` (`getCostsByProject`): the cost of each project of the tenant, from most
 * to least expensive, in ONE call (instead of one `GET /costs?for=project` per row). `/tenant/admin`.
 */
export const getCostsByProject = (range: CostRange, signal?: AbortSignal) =>
  apiFetch<ContractProjectCost[]>({
    url: '/costs/projects',
    method: 'GET',
    params: { ...range },
    signal,
  });

const dimensionKey = (dimension: CostDimension) => Object.values(dimensionParams(dimension)).join(':');

export const usageKeys = {
  usages: (tenant: string, dimension: CostDimension, range: CostRange) =>
    [tenant, 'usages', dimensionKey(dimension), range.from, range.to] as const,
  costs: (tenant: string, dimension: CostDimension, range: CostRange) =>
    [tenant, 'cost-stats', dimensionKey(dimension), range.from, range.to] as const,
  byProject: (tenant: string, range: CostRange) =>
    [tenant, 'costs-by-project', range.from, range.to] as const,
};

export const usagesQuery = (tenant: string, dimension: CostDimension, range: CostRange) =>
  queryOptions({
    queryKey: usageKeys.usages(tenant, dimension, range),
    queryFn: ({ signal }) => listUsages(dimension, range, signal),
    retry: false,
  });

export const costStatsQuery = (tenant: string, dimension: CostDimension, range: CostRange) =>
  queryOptions({
    queryKey: usageKeys.costs(tenant, dimension, range),
    queryFn: ({ signal }) => getCostStats(dimension, range, signal),
    retry: false,
  });

export const costsByProjectQuery = (tenant: string, range: CostRange) =>
  queryOptions({
    queryKey: usageKeys.byProject(tenant, range),
    queryFn: ({ signal }) => getCostsByProject(range, signal),
    retry: false,
  });
