// SPDX-License-Identifier: Apache-2.0
import type {
  ContractCostStats,
  ContractProjectCost,
  ContractUsage,
  CostRange,
  UsageProductType,
} from './usage-api';

/**
 * Pure computations of the "Usage and costs" screen (lot L5), tested by `usage-model.test.ts`.
 *
 * Period: the backend keeps the last 365 days by default (`CostHandler`: `from` = now -
 * 365 d). The console offers 30, 90 and 365 days; 365 by default, like the backend.
 */
export const USAGE_PERIODS = [30, 90, 365] as const;
export type UsagePeriod = (typeof USAGE_PERIODS)[number];
export const DEFAULT_PERIOD: UsagePeriod = 365;

export const asPeriod = (value: unknown): UsagePeriod =>
  USAGE_PERIODS.find((period) => String(period) === String(value)) ?? DEFAULT_PERIOD;

const DAY = 86_400_000;

/** Window `[now - days, now]` to the day (midnight UTC): the cache key does not change on each render. */
export function rangeOf(days: UsagePeriod, now: Date): CostRange {
  const end = new Date(now);
  end.setUTCHours(23, 59, 59, 0);
  const start = new Date(end.getTime() - days * DAY);
  start.setUTCHours(0, 0, 0, 0);
  return { from: start.toISOString(), to: end.toISOString() };
}

/** Default currency of the backend (`Constants.DEFAULT_CURRENCY`). */
export const DEFAULT_CURRENCY = 'EUR';

/** Total amount: `total` in the contract, `amount` + `currency` flat in the backend (inferred). */
export function costTotal(stats: ContractCostStats | undefined): { amount: number; currency: string } {
  const amount =
    typeof stats?.total === 'number' ? stats.total : typeof stats?.amount === 'number' ? stats.amount : 0;
  return { amount, currency: stats?.currency || DEFAULT_CURRENCY };
}

export function formatMoney(amount: number, currency: string, locale: string): string {
  try {
    return new Intl.NumberFormat(locale, { style: 'currency', currency, maximumFractionDigits: 2 }).format(
      amount,
    );
  } catch {
    return `${amount.toFixed(2)} ${currency}`;
  }
}

export type CostBucket = { start: string; value: number };

/** Beyond this number of periods, the bars switch from days to weeks. */
export const MAX_DAILY_BARS = 62;

/** Monday (UTC) of the week of an ISO date. */
function weekStart(iso: string): string {
  const date = new Date(iso);
  date.setUTCHours(0, 0, 0, 0);
  const shift = (date.getUTCDay() + 6) % 7;
  return new Date(date.getTime() - shift * DAY).toISOString();
}

/**
 * Cost per period (`period[i]` ↔ `budget[i]`: the backend stores each period's cost in
 * `budget`, a name inherited from the legacy). Sorted by date; grouped by week beyond
 * `MAX_DAILY_BARS` periods so that each bar stays readable.
 */
export function costBuckets(stats: ContractCostStats | undefined): {
  unit: 'day' | 'week';
  buckets: CostBucket[];
} {
  const periods = stats?.period ?? [];
  const values = stats?.budget ?? [];
  const daily = periods
    .map((start, index) => ({ start, value: values[index] ?? 0 }))
    .filter((bucket) => !Number.isNaN(Date.parse(bucket.start)))
    .sort((a, b) => a.start.localeCompare(b.start));
  if (daily.length <= MAX_DAILY_BARS) return { unit: 'day', buckets: daily };
  const weeks = new Map<string, number>();
  for (const bucket of daily)
    weeks.set(weekStart(bucket.start), (weeks.get(weekStart(bucket.start)) ?? 0) + bucket.value);
  return {
    unit: 'week',
    buckets: [...weeks.entries()].map(([start, value]) => ({ start, value: Math.round(value * 100) / 100 })),
  };
}

/** Unit of a usage quantity by type (`CostManager`: instance per minute, egress and logs per GB). */
export const usageUnit = (type: UsageProductType | undefined): 'minutes' | 'gigabytes' | 'units' =>
  type === 'INSTANCE' ? 'minutes' : type === 'EGRESS' || type === 'LOGS' ? 'gigabytes' : 'units';

export type UsageLine = {
  key: string;
  type: UsageProductType | 'UNKNOWN';
  reference: string;
  quantity: number;
  unit: ReturnType<typeof usageUnit>;
  /** Distinct jobs that consumed (`job_id` dimension), for an instance. */
  jobs: number;
  last: string | undefined;
};

/** Groups usage lines by product type and reference (instance type, `egress`, `logs`). */
export function aggregateUsages(usages: readonly ContractUsage[]): UsageLine[] {
  const lines = new Map<string, UsageLine & { jobIds: Set<string> }>();
  for (const usage of usages) {
    const type = usage.product_type ?? 'UNKNOWN';
    const reference = usage.product_reference ?? '—';
    const key = `${type}:${reference}`;
    const line = lines.get(key) ?? {
      key,
      type,
      reference,
      quantity: 0,
      unit: usageUnit(usage.product_type),
      jobs: 0,
      last: undefined,
      jobIds: new Set<string>(),
    };
    line.quantity = Math.round((line.quantity + (usage.quantity ?? 0)) * 100) / 100;
    const job = usage.dimensions?.['job_id'];
    if (job) line.jobIds.add(job);
    if (usage.created && (!line.last || usage.created > line.last)) line.last = usage.created;
    lines.set(key, line);
  }
  return [...lines.values()].map(({ jobIds, ...line }) => ({ ...line, jobs: jobIds.size }));
}

/** Breakdown by product type (`by_type`), in a stable order and without the types at zero. */
export function costByType(stats: ContractCostStats | undefined): { type: string; amount: number }[] {
  const order = ['INSTANCE', 'EGRESS', 'LOGS', 'SUPPORT'];
  return Object.entries(stats?.by_type ?? {})
    .filter(([, amount]) => typeof amount === 'number' && amount > 0)
    .map(([type, amount]) => ({ type, amount }))
    .sort((a, b) => {
      const ia = order.indexOf(a.type);
      const ib = order.indexOf(b.type);
      return (ia < 0 ? order.length : ia) - (ib < 0 ? order.length : ib) || a.type.localeCompare(b.type);
    });
}

/** A row of the "Costs per project" table (`GET /costs/projects`, F8.12). */
export type ProjectCostRow = {
  /** Stable key: the project id, `''` for usage attached to no project. */
  key: string;
  projectId: string | undefined;
  /** Name resolved by `GET /projects` when it is readable; otherwise `undefined` (the screen shows the id). */
  name: string | undefined;
  amount: number;
  currency: string;
  byType: { type: string; amount: number }[];
  unpriced: string[];
  /** Utilization rate (ADR 0089); `undefined` without instance usage over the period. */
  utilization: Utilization | undefined;
};

/**
 * A project's utilization rate as the screen shows it (ADR 0089, workstream 4). `cpu` and `memory` are
 * ratios (0–1, above 1 possible) or `null` when nothing was measured — never 0 for "unknown".
 */
export type Utilization = {
  cpu: number | null;
  memory: number | null;
  cpuAllocated: number;
  cpuUsed: number | null;
  memoryAllocated: number | null;
  memoryUsed: number | null;
  /** Share of the allocated vCPU × hours that has a measurement (0–1), `null` if unknown. */
  coverage: number | null;
};

/** Below this, the reservation is oversized: soft alert (`dataviz` skill: never color alone). */
export const LOW_UTILIZATION = 0.3;

export type UtilizationLevel = 'low' | 'normal' | 'unknown';

export function utilizationLevel(ratio: number | null | undefined): UtilizationLevel {
  if (ratio === null || ratio === undefined || Number.isNaN(ratio)) return 'unknown';
  return ratio < LOW_UTILIZATION ? 'low' : 'normal';
}

const finite = (value: unknown): number | null =>
  typeof value === 'number' && Number.isFinite(value) ? value : null;

/** The rate of a contract row; `undefined` if it carries nothing allocated (no instance usage). */
export function utilizationOf(cost: ContractProjectCost): Utilization | undefined {
  const cpuAllocated = finite(cost.cpu_allocated_core_hours);
  if (cpuAllocated === null) return undefined;
  return {
    cpu: finite(cost.cpu_utilization),
    memory: finite(cost.memory_utilization),
    cpuAllocated,
    cpuUsed: finite(cost.cpu_used_core_hours),
    memoryAllocated: finite(cost.memory_allocated_gb_hours),
    memoryUsed: finite(cost.memory_used_gb_hours),
    coverage: finite(cost.utilization_coverage),
  };
}

/** A ratio as a whole percentage (`0.3333` → `33%`), in the screen's language. */
export function formatRatio(ratio: number, locale: string): string {
  return new Intl.NumberFormat(locale, { style: 'percent', maximumFractionDigits: 0 }).format(ratio);
}

/** Hours (vCPU × h, GiB × h) with at most one decimal. */
export function formatHours(value: number, locale: string): string {
  return new Intl.NumberFormat(locale, { maximumFractionDigits: value < 10 ? 2 : 1 }).format(value);
}

/**
 * Rows of the costs-per-project table, in the server's order (most to least expensive). A
 * project's name comes from the project list WHEN it is readable: a project one cannot
 * read (or since deleted) keeps its raw id, usage without a project has neither id nor name.
 */
export function projectCostRows(
  costs: readonly ContractProjectCost[] | undefined,
  projects: readonly { id?: string; name?: string }[] | undefined,
): ProjectCostRow[] {
  const names = new Map<string, string>();
  for (const project of projects ?? []) if (project.id && project.name) names.set(project.id, project.name);
  return (costs ?? []).map((cost) => {
    const projectId = cost.project_id?.trim() ? cost.project_id : undefined;
    return {
      key: projectId ?? '',
      projectId,
      name: projectId ? names.get(projectId) : undefined,
      amount: typeof cost.amount === 'number' ? cost.amount : 0,
      currency: cost.currency || DEFAULT_CURRENCY,
      byType: costByType({ by_type: cost.by_type ?? {} }),
      unpriced: [...new Set(cost.unpriced ?? [])].sort(),
      utilization: utilizationOf(cost),
    };
  });
}
