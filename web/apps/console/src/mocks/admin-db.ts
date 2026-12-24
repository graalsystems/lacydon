// SPDX-License-Identifier: Apache-2.0
/**
 * MSW state of lot **L5 — Administration and execution**: quotas and capacity, usage and costs,
 * tickets, firewall rules, runtimes (versions, dependencies, builds), infrastructures,
 * devices and enrollments, bridges. Workspaces, serving endpoints and streams
 * live in `workloads-db.ts`.
 *
 * All shapes are those of the CONTRACT (`merged.yaml`), validated by
 * `handlers.contract.test.ts`: no made-up key. Where the backend differs from the contract without
 * it being measured (for example `CostStats.total` serialized as `amount`/`currency` by
 * `@JsonUnwrapped`, inferred from `CostStatsMixin`), the mock follows the contract and the console reads both.
 *
 * Counter ids, never the clock: screenshots replay identically.
 */
import { NOW } from '@/features/design-lab/fixtures';
import { applyPatch, db, INSTANCE_TYPES, MOCK_PROJECT_ID, type ContractInfrastructure } from './db';
import { GRAAL_INSTANCE_TYPES, graalCatalogRequested } from './pricing-db';

const DAY = 86_400_000;
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();
type PatchOperation = { op: string; path: string; value?: unknown };

// --- quotas and capacity -----------------------------------------------------------

export type MockQuota = {
  id: string;
  key: string;
  level: string;
  scope: string;
  name: string;
  description: string;
  sku: string;
  limit: number;
  current: number;
  created: string;
  updated: string;
};

/**
 * The quotas of the demo tenant, on the REAL keys of `Quotas.java` and in the shape of `GET /quotas`: one row
 * per key, scope `default` (platform default), `sku` (plan) or `tenant` (set for this tenant by
 * the PLATFORM administrator, `PUT /tenants/{tenantId}/quotas/{key}`, decision D6). The platform
 * defaults for the sum of running runs are those of the chart: 8 vCPU (`runs.cpu.max`), 16 GiB
 * (`runs.memory.max`); the demo tenant was raised to 12 vCPU and 64 GiB, and the size of a run to
 * 8 vCPU / 48 GiB (`MOCK_RESOURCE_QUOTAS` of `workloads-handlers.ts` reads them here). The `current` of
 * `run.max.parallel`, `runs.cpu.max` and `runs.memory.max` is a USAGE, recomputed at each `GET /quotas`
 * (`admin-handlers.ts`).
 */
function seedQuotas(): MockQuota[] {
  const quota = (
    key: string,
    scope: 'default' | 'sku' | 'tenant',
    name: string,
    description: string,
    limit: number,
    current: number,
  ) => ({
    id: scope === 'default' ? `${key}-default` : `quo_${key.replace(/\./gu, '_')}`,
    key,
    level: 'tenant',
    scope,
    name,
    description,
    sku: scope === 'sku' ? 'standard' : '',
    limit,
    current,
    created: at(-200 * DAY),
    updated: at(-DAY),
  });
  return [
    quota('jobs.max', 'sku', 'Jobs', 'Jobs declared in the tenant, all projects combined.', 50, 17),
    quota('workspaces.max', 'default', 'Workspaces', 'Declared workspaces.', 10, 5),
    quota('endpoints.max', 'default', 'Endpoints de serving', 'Models served online.', 3, 1),
    quota('devices.max', 'sku', 'Appareils', 'Enrolled edge devices.', 10, 9),
    quota('enrollments.max', 'default', 'Enrôlements', 'Certificates issued and not yet used.', 5, 1),
    quota('run.max.parallel', 'default', 'Concurrent runs', 'Runs in progress at the same time.', 100, 0),
    quota(
      'job.cpu.max',
      'tenant',
      'vCPU d’un run',
      'vCPU of a single run or workspace (sum of its pods).',
      8,
      0,
    ),
    quota(
      'job.memory.max',
      'tenant',
      'Memory of a run',
      'Memory of a single run or workspace, in GiB.',
      48,
      0,
    ),
    quota(
      'runs.cpu.max',
      'tenant',
      'vCPUs in use',
      'vCPU of all runs in progress and running workspaces of the organization.',
      12,
      0,
    ),
    quota(
      'runs.memory.max',
      'tenant',
      'Memory in use',
      'Memory of all runs in progress and running workspaces of the organization, in GiB.',
      64,
      0,
    ),
  ];
}

/** `TargetInfo`: nodes, vCPU and memory of the infrastructure (min, max, current). */
export type MockCapacity = {
  total_nodes: { min: number; max: number; current: number };
  total_cpus: { min: number; max: number; current: number };
  total_memory: { min: string; max: string; current: string };
  availability_zones: string[];
};

const TENANT_CAPACITY: MockCapacity = {
  total_nodes: { min: 3, max: 6, current: 4 },
  total_cpus: { min: 24, max: 96, current: 64 },
  total_memory: { min: '96Gi', max: '384Gi', current: '256Gi' },
  availability_zones: ['fr-par-1', 'fr-par-2'],
};

const GPU_CAPACITY: MockCapacity = {
  total_nodes: { min: 0, max: 2, current: 1 },
  total_cpus: { min: 0, max: 16, current: 8 },
  total_memory: { min: '0Gi', max: '128Gi', current: '64Gi' },
  availability_zones: ['fr-par-2'],
};

/** `Services`: what the cluster of an infrastructure can run. */
export const INFRASTRUCTURE_SERVICES = {
  logging: true,
  workflow: true,
  nvidia: false,
  scheduler: true,
  runtimes: { spark: true, mxnet: false, tensorflow: false, xgboost: false },
};

// --- usage and costs -----------------------------------------------------------------

export type MockUsage = {
  product_type: 'INSTANCE' | 'EGRESS' | 'LOGS' | 'SUPPORT';
  quantity: number;
  product_reference: string;
  created: string;
  dimensions: Record<string, string>;
};

/**
 * Demo price list (EUR), in the manner of `init-data-price.csv`: an instance is priced per
 * month and billed per minute (`CostManager`: `amount / MINUTES_IN_MONTH`), egress and
 * logs per GB. The backend's `graal` context has NONE (review FI-14): zero costs live.
 */
export const PRICES: Record<string, { type: MockUsage['product_type']; monthly?: number; perUnit?: number }> =
  {
    Standard_Development_D2_v1: { type: 'INSTANCE', monthly: 36 },
    Standard_General_D4_v1: { type: 'INSTANCE', monthly: 72 },
    Standard_Memory_E8_v1: { type: 'INSTANCE', monthly: 190 },
    Standard_GPU_N8_v1: { type: 'INSTANCE', monthly: 910 },
    egress: { type: 'EGRESS', perUnit: 0.05 },
    logs: { type: 'LOGS', perUnit: 0.4 },
  };
const MINUTES_IN_MONTH = 30 * 24 * 60;

/** Daily consumption over 30 days, deterministic (no randomness): jobs per project. */
function seedUsages(): MockUsage[] {
  const profile: { project: string; job: string; reference: string; minutes: number }[] = [
    { project: MOCK_PROJECT_ID, job: 'job_8f2c', reference: 'Standard_General_D4_v1', minutes: 180 },
    { project: MOCK_PROJECT_ID, job: 'job_1a7e', reference: 'Standard_Memory_E8_v1', minutes: 45 },
    { project: 'prj_meteo', job: 'job_meteo_normales', reference: 'Standard_Development_D2_v1', minutes: 60 },
    {
      project: 'prj_reseau',
      job: 'job_reseau_consolidation',
      reference: 'Standard_General_D4_v1',
      minutes: 30,
    },
  ];
  const usages: MockUsage[] = [];
  for (let day = 29; day >= 0; day -= 1) {
    const created = new Date(NOW.getTime() - day * DAY);
    created.setUTCHours(0, 0, 0, 0);
    const iso = created.toISOString();
    profile.forEach((entry, index) => {
      // Readable and reproducible variation: ±30 % depending on the day and the project.
      const factor = 0.7 + (((day + 3) * (index + 5)) % 7) / 10;
      usages.push({
        product_type: 'INSTANCE',
        quantity: Math.round(entry.minutes * factor),
        product_reference: entry.reference,
        created: iso,
        dimensions: { project_id: entry.project, job_id: entry.job },
      });
    });
    usages.push({
      product_type: 'EGRESS',
      quantity: Math.round((2 + (day % 4)) * 10) / 10,
      product_reference: 'egress',
      created: iso,
      dimensions: { project_id: MOCK_PROJECT_ID },
    });
    usages.push({
      product_type: 'LOGS',
      quantity: Math.round((0.4 + (day % 3) / 10) * 10) / 10,
      product_reference: 'logs',
      created: iso,
      dimensions: { project_id: MOCK_PROJECT_ID },
    });
    // F8.12: a workspace WITHOUT a project — its usage has its own row, "No project".
    usages.push({
      product_type: 'INSTANCE',
      quantity: 120,
      product_reference: 'Standard_Development_D2_v1',
      created: iso,
      dimensions: { workspace_id: 'ws_exploration' },
    });
    // An instance type absent from the price list: counted as zero, named in `unpriced`.
    if (day % 5 === 0)
      usages.push({
        product_type: 'INSTANCE',
        quantity: 30,
        product_reference: 'Standard_GPU_N16_v2',
        created: iso,
        dimensions: { project_id: 'prj_reseau', job_id: 'job_reseau_consolidation' },
      });
  }
  return usages;
}

/** Cost of a usage row according to the price list (`CostManager#computeCostFromUsage`). */
export function usageCost(usage: MockUsage): number {
  const price = PRICES[usage.product_reference];
  if (!price) return 0;
  if (price.monthly !== undefined) return (price.monthly / MINUTES_IN_MONTH) * usage.quantity;
  return (price.perUnit ?? 0) * usage.quantity;
}

const round2 = (value: number) => Math.round(value * 100) / 100;

/** Contract `CostStats`: total, cost per period, cumulative, breakdown by product type. */
export function costStats(usages: MockUsage[], type: string) {
  const byPeriod = new Map<string, number>();
  const byType: Record<string, number> = {};
  let total = 0;
  for (const usage of usages) {
    const cost = usageCost(usage);
    total += cost;
    byPeriod.set(usage.created, (byPeriod.get(usage.created) ?? 0) + cost);
    byType[usage.product_type] = (byType[usage.product_type] ?? 0) + cost;
  }
  // Rounded only at the end: rounding at each addition would make the sum of the types drift from the total.
  for (const key of Object.keys(byType)) byType[key] = round2(byType[key] ?? 0);
  const period = [...byPeriod.keys()].sort();
  const budget = period.map((key) => round2(byPeriod.get(key) ?? 0));
  const cumulative = budget.reduce<number[]>(
    (sums, value) => [...sums, round2((sums.at(-1) ?? 0) + value)],
    [],
  );
  return { total: round2(total), period, budget, cumulative, type, by_type: byType };
}

/**
 * `GET /costs/projects` (`getCostsByProject`, F8.12): one row per project, plus one without a
 * `project_id` for usage attached to no project; amount, breakdown by type, unpriced
 * products (`TYPE/reference`, counted as zero); from the most expensive to the least — like `CostManager`.
 */
export function projectCosts(usages: MockUsage[]) {
  const lines = new Map<
    string,
    { amount: number; byType: Record<string, number>; unpriced: Set<string>; cpu: number; memory: number }
  >();
  for (const usage of usages) {
    const key = usage.dimensions['project_id'] ?? '';
    const line = lines.get(key) ?? { amount: 0, byType: {}, unpriced: new Set<string>(), cpu: 0, memory: 0 };
    const cost = usageCost(usage);
    line.amount += cost;
    line.byType[usage.product_type] = (line.byType[usage.product_type] ?? 0) + cost;
    if (!PRICES[usage.product_reference])
      line.unpriced.add(`${usage.product_type}/${usage.product_reference}`);
    // ADR 0089: allocated = instance minutes × size of the type (a type outside the catalog does not count).
    const size = INSTANCE_SIZES[usage.product_reference];
    if (usage.product_type === 'INSTANCE' && size) {
      line.cpu += (size.vcpus * usage.quantity) / 60;
      line.memory += (size.memoryGib * usage.quantity) / 60;
    }
    lines.set(key, line);
  }
  return [...lines.entries()]
    .map(([project, line]) => ({
      ...(project ? { project_id: project } : {}),
      amount: round2(line.amount),
      currency: 'EUR',
      by_type: Object.fromEntries(Object.entries(line.byType).map(([type, value]) => [type, round2(value)])),
      unpriced: [...line.unpriced].sort(),
      ...utilizationOf(project, line.cpu, line.memory),
    }))
    .sort((a, b) => b.amount - a.amount);
}

/** Size of an instance of the demo types (catalog `GET /instancetypes`), for the allocated figure (ADR 0089). */
export const INSTANCE_SIZES: Record<string, { vcpus: number; memoryGib: number }> = {
  Standard_Development_D2_v1: { vcpus: 2, memoryGib: 8 },
  Standard_General_D4_v1: { vcpus: 4, memoryGib: 16 },
  Standard_Memory_E8_v1: { vcpus: 8, memoryGib: 64 },
  Standard_GPU_N8_v1: { vcpus: 8, memoryGib: 56 },
};

/**
 * The measured rate of the demo, deterministic: a well-sized project, an oversized project (soft alert below
 * 30 %), a project never sampled (rate absent, coverage 0), and the space without a project. The fields follow
 * the contract: ABSENT when unknown.
 */
const MOCK_MEASURED: Record<string, { cpu: number; memory: number; coverage: number } | undefined> = {
  [MOCK_PROJECT_ID]: { cpu: 0.62, memory: 0.48, coverage: 0.92 },
  prj_meteo: { cpu: 0.18, memory: 0.35, coverage: 1 },
  '': { cpu: 0.41, memory: 0.66, coverage: 1 },
};

function utilizationOf(project: string, cpu: number, memory: number) {
  if (cpu <= 0) return {};
  const round3 = (value: number) => Math.round(value * 1000) / 1000;
  const measured = MOCK_MEASURED[project];
  if (!measured)
    return {
      cpu_allocated_core_hours: round3(cpu),
      memory_allocated_gb_hours: round3(memory),
      utilization_coverage: 0,
    };
  const cpuMeasured = cpu * measured.coverage;
  const memoryMeasured = memory * measured.coverage;
  return {
    cpu_allocated_core_hours: round3(cpu),
    cpu_used_core_hours: round3(cpuMeasured * measured.cpu),
    cpu_utilization: measured.cpu,
    memory_allocated_gb_hours: round3(memory),
    memory_used_gb_hours: round3(memoryMeasured * measured.memory),
    memory_utilization: measured.memory,
    utilization_coverage: measured.coverage,
  };
}

const SUBSCRIPTION_PEAK_AT = new Date(NOW.getTime() - 9 * DAY + 14 * 3_600_000).toISOString();

/**
 * `GET /subscription-usage` (ADR 0089, workstream 5): 64 vCPU subscribed, quota of 48 vCPU, allocated peak of
 * 36 vCPU, 6 running. The e2e tests simulate an unreadable quota with
 * `sessionStorage['graal.mock.subscription'] = 'quota-forbidden'`.
 */
export function subscriptionUsage(from: string, to: string, variant: string | null) {
  const forbidden = variant === 'quota-forbidden';
  return {
    mode: 'self-hosted',
    period: { from, to },
    vcpu_subscribed: variant === 'without-subscription' ? null : 64,
    vcpu_quota: forbidden ? null : 48,
    vcpu_quota_status: forbidden ? 'forbidden' : 'ok',
    vcpu_quota_key: forbidden ? null : 'limits.cpu',
    run_namespace: 'graal-run',
    vcpu_in_use: forbidden ? null : 6,
    vcpu_peak_allocated: 36,
    vcpu_peak_at: SUBSCRIPTION_PEAK_AT,
    unsized_instance_types: ['Standard_GPU_N16_v2'],
    months: subscriptionMonths(from, to),
  };
}

/** The months of the period, the current one last and open: it holds the peak of the period. */
function subscriptionMonths(from: string, to: string) {
  const start = new Date(from);
  const end = new Date(Math.min(new Date(to).getTime(), NOW.getTime()));
  const months = [];
  for (
    let day = new Date(Date.UTC(start.getUTCFullYear(), start.getUTCMonth(), 1));
    day < end;
    day = new Date(Date.UTC(day.getUTCFullYear(), day.getUTCMonth() + 1, 1))
  ) {
    const age = (end.getUTCFullYear() - day.getUTCFullYear()) * 12 + end.getUTCMonth() - day.getUTCMonth();
    months.push({
      month: day.toISOString().slice(0, 7),
      complete: age > 0 && day >= start,
      vcpu_peak_allocated: age === 0 ? 36 : 20 + ((age * 7) % 16),
      vcpu_peak_at:
        age === 0
          ? SUBSCRIPTION_PEAK_AT
          : new Date(Math.max(day.getTime(), start.getTime()) + 14 * 3_600_000).toISOString(),
      unsized_instance_types: age === 1 ? ['Standard_GPU_N16_v2'] : [],
    });
  }
  return months;
}

// --- tickets -----------------------------------------------------------------------

export type MockTicketDetails =
  | { type: 'issue'; severity?: string; resource_type?: string; resource_id?: string }
  | { type: 'quota'; scope?: string; new_value?: number };

export type MockTicket = {
  id: string;
  tenant_id: string;
  status: 'OPEN' | 'CLOSED';
  title: string;
  description: string;
  details: MockTicketDetails;
  created: string;
  updated: string;
};

function seedTickets(): MockTicket[] {
  return [
    {
      id: 'tkt_quota_cpu',
      tenant_id: 'energie-demo',
      status: 'OPEN',
      title: 'Raise the running vCPU limit to 16',
      description: 'The Monday consolidation runs saturate the organization’s 12 vCPU.',
      details: { type: 'quota', scope: 'runs.cpu.max', new_value: 16 },
      created: at(-2 * DAY),
      updated: at(-2 * DAY),
    },
    {
      id: 'tkt_run_bloque',
      tenant_id: 'energie-demo',
      status: 'CLOSED',
      title: 'Run stuck in the queue',
      description: 'Run #41 of conso-regionale stayed "queued" for twenty minutes.',
      details: { type: 'issue', severity: 'p2_moderate', resource_type: 'job', resource_id: 'job_8f2c' },
      created: at(-12 * DAY),
      updated: at(-11 * DAY),
    },
  ];
}

// --- pare-feu ----------------------------------------------------------------------

export type MockFirewallRule = {
  id: string;
  description: string;
  type: 'ingress' | 'egress';
  protocol: string;
  ports: string;
  source: string;
  target: string;
  created: string;
  updated: string;
};

function seedFirewallRules(): MockFirewallRule[] {
  return [
    {
      id: 'fw_bureaux_nantes',
      description: 'Nantes offices — access to the console and the API.',
      type: 'ingress',
      protocol: 'tcp',
      ports: '443',
      source: '81.250.12.0/24',
      target: 'console',
      created: at(-60 * DAY),
      updated: at(-60 * DAY),
    },
    {
      id: 'fw_vpn_astreinte',
      description: 'VPN d’astreinte.',
      type: 'ingress',
      protocol: 'tcp',
      ports: '443',
      source: '10.12.0.0/16',
      target: 'console',
      created: at(-30 * DAY),
      updated: at(-4 * DAY),
    },
    {
      id: 'fw_export_si_region',
      description: 'Forecast export to the region’s information system.',
      type: 'egress',
      protocol: 'tcp',
      ports: '443',
      source: 'graal-run',
      target: '193.51.24.0/24',
      created: at(-20 * DAY),
      updated: at(-20 * DAY),
    },
  ];
}

/** `a.b.c.d` in `a.b.c.d/n`? (IPv4 only: that is what `FirewallRuleHandler#matches` tests.) */
export function ipInCidr(ip: string, cidr: string): boolean {
  const toInt = (value: string) =>
    value.split('.').reduce<number | undefined>((acc, part) => {
      const byte = Number(part);
      if (acc === undefined || !/^\d{1,3}$/u.test(part) || byte > 255) return undefined;
      return acc * 256 + byte;
    }, 0);
  const [network = '', bitsText = '32'] = cidr.split('/');
  const bits = Number(bitsText);
  const address = toInt(ip);
  const base = toInt(network);
  if (address === undefined || base === undefined || ip.split('.').length !== 4) return false;
  if (!Number.isInteger(bits) || bits < 0 || bits > 32) return false;
  const size = 2 ** (32 - bits);
  return Math.floor(address / size) === Math.floor(base / size);
}

// --- runtimes ----------------------------------------------------------------------

export type MockRuntime = {
  id: string;
  name: string;
  technical_name: string;
  description: string;
  status: string;
  enabled: boolean;
  created: string;
  updated: string;
  labels?: Record<string, string>;
  dockerfile?: string;
  /** ADR 0097: `platform` (catalog) or `tenant` (built by the organization, base + pip packages). */
  scope: 'platform' | 'tenant';
  base?: string;
  project_id?: string;
};

export type MockRuntimeVersion = {
  id: string;
  runtime_id: string;
  name: string;
  technical_name: string;
  description: string;
  created: string;
  updated: string;
  dependencies: { id: string; reference: string; version: string }[];
  image?: string;
  build_id?: string;
};

export type MockBuild = {
  id: string;
  runtime_id: string;
  initiator: string;
  name: string;
  description: string;
  status: string;
  created: string;
  updated: string;
  parameters: string[];
  metadata?: Record<string, unknown>;
};

/** The repository of the images built by the demo organization (`runtime-build-repository` metadata). */
export const MOCK_BUILD_REPOSITORY = 'registry.example.com/graal-builds/acme';
/** A build launched by the console: running for 2 s (elapsed time, no timer), then `complete`. */
export const BUILD_RUNNING_MS = 2_000;

/** The 4 runtimes in scope, versions ALIGNED with the images (review RT-17: the backend seed is not). */
function seedRuntimes(): MockRuntime[] {
  const runtime = (id: string, name: string, technical: string, description: string, labels = {}) => ({
    id,
    name,
    technical_name: technical,
    description,
    status: 'available',
    enabled: true,
    created: at(-180 * DAY),
    updated: at(-3 * DAY),
    labels,
    scope: 'platform' as const,
  });
  return [
    runtime('rtm_python', 'Python', 'python', 'Python interpreter and data libraries.', {
      family: 'generaliste',
    }),
    runtime('rtm_spark', 'Apache Spark', 'spark-py', 'PySpark en mode local, read S3A.', {
      famille: 'distributed',
    }),
    runtime('rtm_bash', 'Bash', 'toolbox', 'Shell and system tools (curl, jq, aws).'),
    runtime('rtm_lowcode', 'Low-code', 'lowcode', 'Runs the code generated by the low-code editor.'),
    {
      id: 'rtm_pandas',
      name: 'Pandas 2 (organisation)',
      technical_name: 'pandas-2',
      description: 'Platform Python base plus pandas and tabulate (ADR 0097).',
      status: 'available',
      enabled: true,
      created: at(-10 * DAY),
      updated: at(-2 * DAY),
      labels: {},
      scope: 'tenant',
      base: 'python',
      project_id: 'prj_meteo',
    },
  ];
}

const PANDAS_DIGEST = `sha256:${'5c'.repeat(32)}`;

function seedRuntimeVersions(): MockRuntimeVersion[] {
  const version = (
    runtime: string,
    id: string,
    name: string,
    technical: string,
    dependencies: [string, string][],
  ): MockRuntimeVersion => ({
    id,
    runtime_id: runtime,
    name,
    technical_name: technical,
    description: `Image ${technical}.`,
    created: at(-30 * DAY),
    updated: at(-30 * DAY),
    dependencies: dependencies.map(([reference, value], index) => ({
      id: `${id}_dep_${index + 1}`,
      reference,
      version: value,
    })),
  });
  return [
    version('rtm_python', 'rtv_python_311', '3.11', 'python:3.11', [
      ['pandas', '2.3.2'],
      ['pyarrow', '21.0.0'],
      ['boto3', '1.40.21'],
      ['mlflow', '3.16.1'],
    ]),
    version('rtm_spark', 'rtv_spark_359', '3.5.9', 'spark-py:3.5.9', [
      ['pyspark', '3.5.9'],
      ['hadoop-aws', '3.3.4'],
      ['iceberg-spark-runtime', '1.10.0'],
    ]),
    version('rtm_bash', 'rtv_toolbox_321', '3.21', 'toolbox:3.21', [
      ['busybox', '1.37.0'],
      ['aws-cli', '2.27.0'],
    ]),
    version('rtm_lowcode', 'rtv_lowcode_020', '0.2.0', 'lowcode:0.2.0', [['graal-lowcode', '0.2.0']]),
    {
      ...version('rtm_pandas', 'rtv_pandas_1', '1.0', 'v1', [
        ['pandas', '2.2.3'],
        ['tabulate', '0.9.0'],
      ]),
      image: `${MOCK_BUILD_REPOSITORY}/runtime-rtm_pandas@${PANDAS_DIGEST}`,
      build_id: 'bld_pandas_1',
    },
  ];
}

function seedBuilds(): MockBuild[] {
  return [
    {
      id: 'bld_python_1',
      runtime_id: 'rtm_python',
      initiator: 'usr_camille',
      name: '#1',
      description: 'Construction de python:3.11.',
      status: 'succeeded',
      created: at(-30 * DAY),
      updated: at(-30 * DAY + 6 * 60_000),
      parameters: [],
    },
    {
      id: 'bld_pandas_1',
      runtime_id: 'rtm_pandas',
      initiator: 'usr_camille',
      name: 'Build pandas-2 v1',
      description: '',
      status: 'complete',
      created: at(-2 * DAY),
      updated: at(-2 * DAY + 90_000),
      parameters: ['rtv_pandas_1'],
      metadata: {
        results: {
          image: `${MOCK_BUILD_REPOSITORY}/runtime-rtm_pandas@${PANDAS_DIGEST}`,
          digest: PANDAS_DIGEST,
        },
      },
    },
  ];
}

// --- infrastructures, devices, enrollments, bridges ------------------------------------

export type MockDevice = {
  id: string;
  name: string;
  type: string;
  description: string;
  location: string;
  country: string;
  created: string;
  updated: string;
  /** Like the API (ADR 0085, lot E4): `mode` is published, the target of an agent site is not. */
  mode?: string;
  target?: { type: 'kubernetes'; subtype: string; mode: string };
  allowed_instance_types: string[];
  labels: Record<string, string>;
  trusted: boolean;
  /** Agent mode (ADR 0085) only: absent for a `kubeconfig` device. */
  online?: boolean;
  last_seen?: string;
  agent_version?: string;
};

/**
 * `code` and `install_command` are NEVER kept (returned once, as in the backend, which keeps
 * only a digest); `edge` only remembers that a site must arrive for this enrollment.
 */
export type MockEnrollment = {
  id: string;
  description: string;
  device_certificate: string;
  created: string;
  updated: string;
  metadata?: Record<string, unknown>;
};

/** An expected edge site: the agent "pastes the command" {@link EDGE_ARRIVAL_MS} after the code is issued. */
type PendingEdgeSite = { enrollmentId: string; name: string; location: string; issuedAt: number };

/**
 * Delay (REAL clock) between the issue of a code and the arrival of the online site: the time
 * the technician takes to paste the command. Neither timer nor hidden state: the next read observes it.
 */
export const EDGE_ARRIVAL_MS = 4_000;

/** Agent version of the simulated sites (`devices/agent`, `graal_edge_agent.__version__`). */
export const MOCK_AGENT_VERSION = '1.0.0';

/** Timestamp relative to the REAL clock: "last contact 12 s ago" stays true in a screenshot. */
const live = (offsetMs: number) => new Date(Date.now() + offsetMs).toISOString();

/**
 * A bridge as the database keeps it: its `metadata` (ADR 0054). The `configuration` of a YARN bridge
 * is NOT stored: the handler renders it at read time (`bridgeClientFiles`), like `YarnClientConfig`.
 */
export type MockBridge = {
  id: string;
  type: string;
  description: string;
  owner: string;
  created: string;
  updated: string;
  configuration: Record<string, string>;
  metadata: Record<string, string>;
  locked: boolean;
};

function seedDevices(): MockDevice[] {
  return [
    {
      id: 'dev_substation_nantes',
      name: 'substation-nantes',
      type: 'edge',
      description: 'Metering gateway of the Nantes-Est substation.',
      location: 'Nantes',
      country: 'FR',
      created: at(-45 * DAY),
      updated: at(-2 * DAY),
      mode: 'agent',
      allowed_instance_types: ['Standard_Development_D2_v1'],
      labels: { site: 'nantes-est' },
      trusted: false,
      online: true,
      last_seen: live(-12_000),
      agent_version: MOCK_AGENT_VERSION,
    },
    {
      id: 'dev_desk_source_angers',
      name: 'substation-angers',
      type: 'edge',
      description: 'Metering gateway of the Angers substation.',
      location: 'Angers',
      country: 'FR',
      created: at(-20 * DAY),
      updated: at(-20 * DAY),
      mode: 'agent',
      allowed_instance_types: ['Standard_Development_D2_v1'],
      labels: { site: 'angers' },
      trusted: false,
      online: false,
      last_seen: live(-3 * 60 * 60_000 - 10 * 60_000),
      agent_version: '0.9.2',
    },
    {
      // A device from before ADR 0085: kubeconfig mode (ADR 0027), no presence tracking.
      id: 'dev_gateway_laval',
      name: 'gateway-laval',
      type: 'edge',
      description: 'Gateway of the Laval private network (kubeconfig mode).',
      location: 'Laval',
      country: 'FR',
      created: at(-90 * DAY),
      updated: at(-30 * DAY),
      target: { type: 'kubernetes', subtype: 'k3s', mode: 'kubeconfig' },
      allowed_instance_types: ['Standard_Development_D2_v1'],
      labels: { site: 'laval' },
      trusted: true,
    },
  ];
}

/** FAKE device certificate: the PEM shape, not a real key (no entropy). */
/** Like the API (`X509CertificateSerializer`): a base64-encoded PKCS#12 store, not a PEM. */
const fakeCertificate = (id: string) => btoa(`pkcs12-dummy-graal-${id}`);

function seedEnrollments(): MockEnrollment[] {
  return [
    {
      id: 'enr_desk_source_cholet',
      description: 'Cholet substation (delivery expected Monday).',
      device_certificate: fakeCertificate('enr_desk_source_cholet'),
      created: at(-DAY),
      updated: at(-DAY),
    },
  ];
}

function seedBridges(): MockBridge[] {
  return [
    {
      id: 'brg_yarn_cdh_nantes',
      type: 'yarn',
      description: 'YARN bridge for the Hadoop clients of the former Nantes CDH cluster.',
      owner: 'usr_camille',
      created: at(-25 * DAY),
      updated: at(-25 * DAY),
      configuration: {},
      metadata: {
        project_id: MOCK_PROJECT_ID,
        identity_id: 'idn_agent_mcp',
        infrastructure_id: 'inf_graal_run',
        bucket: 'energie-demo',
        mode: 'distributed',
      },
      locked: false,
    },
  ];
}

/** The four metadata entries `BridgeManager#checkYarnBridge` requires; the first missing one, or `undefined`. */
export const YARN_REQUIRED_METADATA = ['identity_id', 'project_id', 'infrastructure_id', 'bucket'] as const;
export function missingYarnMetadata(bridge: { type: string; metadata: Record<string, string> }) {
  if (bridge.type.toLowerCase() !== 'yarn') return undefined;
  return YARN_REQUIRED_METADATA.find((key) => (bridge.metadata[key] ?? '').trim() === '');
}

/** Bridge address in the rendered files (`graal.yarn.bridge-address` by default). */
const YARN_BRIDGE_ADDRESS = 'graal-yarn-bridge:8032';
const xmlProperty = (name: string, value: string) =>
  `  <property><name>${name}</name><value>${value}</value></property>\n`;
const xmlDocument = (body: string) =>
  `<?xml version="1.0"?>\n<!-- Rendered by graal (YARN bridge, ADR 0054). -->\n<configuration>\n${body}</configuration>\n`;

/**
 * The client files (`YarnClientConfig#render`): three XML files and, if `withToken`, a FAKE
 * base64 token file (`HDTS` + non-printable bytes: the shape of a Hadoop `Credentials`,
 * no real value).
 */
export function bridgeClientFiles(bridge: MockBridge, withToken: boolean): Record<string, string> {
  if (bridge.type.toLowerCase() !== 'yarn') return bridge.configuration;
  const bucket = bridge.metadata['bucket'] ?? '';
  const endpoint = bridge.metadata['s3_endpoint'] ?? '';
  let core = bucket ? xmlProperty('fs.defaultFS', `s3a://${bucket}`) : '';
  if (endpoint) {
    core += xmlProperty('fs.s3a.endpoint', endpoint);
    core += xmlProperty('fs.s3a.connection.ssl.enabled', String(endpoint.startsWith('https://')));
  }
  core += xmlProperty('fs.s3a.path.style.access', 'true');
  core += xmlProperty('hadoop.security.token.service.use_ip', 'false');
  const files: Record<string, string> = {
    'core-site.xml': xmlDocument(core),
    'yarn-site.xml': xmlDocument(
      xmlProperty('yarn.resourcemanager.address', YARN_BRIDGE_ADDRESS) +
        xmlProperty('yarn.resourcemanager.scheduler.address', 'graal-yarn-bridge:8030'),
    ),
    'mapred-site.xml': xmlDocument(
      xmlProperty('mapreduce.framework.name', 'yarn') +
        xmlProperty('mapreduce.jobhistory.address', 'graal-yarn-bridge:10020') +
        xmlProperty('yarn.app.mapreduce.am.staging-dir', '/tmp/hadoop-yarn/staging'),
    ),
  };
  if (withToken && bridge.metadata['identity_id'] && bridge.metadata['project_id']) {
    files['graal-yarn.tokens'] = btoa(`HDTS\u0000\u0001\u00ffjeton-dummy-${bridge.id}`);
    files['graal-s3.env'] = 'AWS_ACCESS_KEY_ID=FAKE\nAWS_SECRET_ACCESS_KEY=fake\n';
  }
  return files;
}

// --- state --------------------------------------------------------------------------

type State = {
  quotas: MockQuota[];
  usages: MockUsage[];
  tickets: MockTicket[];
  firewallRules: MockFirewallRule[];
  runtimes: MockRuntime[];
  runtimeVersions: MockRuntimeVersion[];
  /** The REAL start (Date.now) of a build launched by the console: its status is derived from elapsed time. */
  buildStartedAt: Record<string, number>;
  builds: MockBuild[];
  /** Infrastructures created during the session, per tenant; the seeds come from `db.ts`. */
  createdInfrastructures: Record<string, ContractInfrastructure[]>;
  deletedInfrastructures: Set<string>;
  patchedInfrastructures: Record<string, Partial<ContractInfrastructure>>;
  devices: MockDevice[];
  enrollments: MockEnrollment[];
  pendingEdgeSites: PendingEdgeSite[];
  bridges: MockBridge[];
  sequence: number;
};

const fresh = (): State => ({
  quotas: seedQuotas(),
  usages: seedUsages(),
  tickets: seedTickets(),
  firewallRules: seedFirewallRules(),
  runtimes: seedRuntimes(),
  runtimeVersions: seedRuntimeVersions(),
  buildStartedAt: {},
  builds: seedBuilds(),
  createdInfrastructures: {},
  deletedInfrastructures: new Set(),
  patchedInfrastructures: {},
  devices: seedDevices(),
  enrollments: seedEnrollments(),
  pendingEdgeSites: [],
  bridges: seedBridges(),
  sequence: 0,
});

let state = fresh();

export function resetAdminDb(): void {
  state = fresh();
}

/** Session id: prefix + counter (no clock). */
const nextId = (prefix: string) => {
  state.sequence += 1;
  return `${prefix}_${String(state.sequence).padStart(3, '0')}`;
};

const slug = (value: string) =>
  value
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, '-')
    .replace(/^-+|-+$/gu, '');

/** JSON Patch on a state object: `updated` advances, the id never changes. */
function patchItem<T extends { id: string; updated: string }>(item: T, operations: PatchOperation[]): T {
  const next = structuredClone(item) as unknown as Record<string, unknown>;
  for (const operation of operations) if (operation.path !== '/id') applyPatch(next, operation);
  next['updated'] = new Date(NOW.getTime() + state.sequence * 1000).toISOString();
  state.sequence += 1;
  return next as unknown as T;
}

function replaceIn<T extends { id: string; updated: string }>(
  items: T[],
  id: string,
  operations: PatchOperation[],
): T | undefined {
  const index = items.findIndex((item) => item.id === id);
  if (index < 0) return undefined;
  const next = patchItem(items[index]!, operations);
  items[index] = next;
  return next;
}

/** Creation time of a session object: after the seed, at the counter's pace. */
const createdAt = () => new Date(NOW.getTime() + (state.sequence + 1) * 60_000).toISOString();

/** FAKE code `XXXX-XXXX` ([A-Z2-9] without I nor O), deterministic: no entropy, nothing to protect. */
const CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const fakeCode = (seed: number) => {
  const chars = Array.from(
    { length: 8 },
    (_, index) => CODE_ALPHABET[(seed * 7 + index * 11) % CODE_ALPHABET.length],
  );
  return `${chars.slice(0, 4).join('')}-${chars.slice(4).join('')}`;
};

/**
 * The expected sites whose delay has passed "paste their command": like `POST /edge/enroll`
 * then the first `presence` — the enrollment is consumed, the device is born ONLINE, in agent mode
 * (`DeviceManager#enrollAgent`). It carries the typed name (the backend would today take the agent's
 * host name: gap reported to lot E1).
 */
function edgeSitesArrive(): void {
  const now = Date.now();
  const due = state.pendingEdgeSites.filter((site) => now - site.issuedAt >= EDGE_ARRIVAL_MS);
  if (due.length === 0) return;
  state.pendingEdgeSites = state.pendingEdgeSites.filter((site) => now - site.issuedAt < EDGE_ARRIVAL_MS);
  for (const site of due) {
    if (!state.enrollments.some((enrollment) => enrollment.id === site.enrollmentId)) continue;
    state.enrollments = state.enrollments.filter((enrollment) => enrollment.id !== site.enrollmentId);
    const created = createdAt();
    state.devices.push({
      id: nextId('dev'),
      name: site.name || 'My new edge device',
      type: 'edge-agent',
      description: '',
      location: site.location,
      country: '',
      created,
      updated: created,
      mode: 'agent',
      allowed_instance_types: [],
      labels: {},
      trusted: false,
      online: true,
      last_seen: new Date(now).toISOString(),
      agent_version: MOCK_AGENT_VERSION,
    });
  }
}

export const adminDb = {
  // --- quotas and capacity --------------------------------------------------------
  quotas: () => state.quotas,
  quota: (key: string) => state.quotas.find((quota) => quota.key === key),
  capacity: () => TENANT_CAPACITY,
  infrastructureCapacity: (id: string) => (id === 'inf_graal_run_gpu' ? GPU_CAPACITY : TENANT_CAPACITY),

  // --- usage and costs --------------------------------------------------------------
  /** `GET /usages` and `GET /costs`: dimension `tenant` (default) or `project` + `project=<id>`. */
  usagesFor: (dimension: { project?: string; job?: string; workflow?: string }, from?: string, to?: string) =>
    state.usages.filter(
      (usage) =>
        (!dimension.project || usage.dimensions['project_id'] === dimension.project) &&
        (!dimension.job || usage.dimensions['job_id'] === dimension.job) &&
        (!dimension.workflow || usage.dimensions['workflow_id'] === dimension.workflow) &&
        (!from || usage.created >= from) &&
        (!to || usage.created <= to),
    ),

  // --- tickets ----------------------------------------------------------------------
  tickets: () => state.tickets,
  ticket: (id: string) => state.tickets.find((ticket) => ticket.id === id),
  createTicket(tenant: string, input: { title: string; description?: string; details: MockTicketDetails }) {
    const created = createdAt();
    const ticket: MockTicket = {
      id: nextId('tkt'),
      tenant_id: tenant,
      status: 'OPEN',
      title: input.title,
      description: input.description ?? '',
      details: input.details,
      created,
      updated: created,
    };
    state.tickets.unshift(ticket);
    return ticket;
  },
  patchTicket: (id: string, operations: PatchOperation[]) => replaceIn(state.tickets, id, operations),
  deleteTicket(id: string) {
    const before = state.tickets.length;
    state.tickets = state.tickets.filter((ticket) => ticket.id !== id);
    return state.tickets.length < before;
  },

  // --- pare-feu -----------------------------------------------------------------------
  firewallRules: () => state.firewallRules,
  firewallRule: (id: string) => state.firewallRules.find((rule) => rule.id === id),
  createFirewallRule(input: Omit<MockFirewallRule, 'id' | 'created' | 'updated'>) {
    const created = createdAt();
    const rule: MockFirewallRule = { id: nextId('fw'), ...input, created, updated: created };
    state.firewallRules.push(rule);
    return rule;
  },
  patchFirewallRule: (id: string, operations: PatchOperation[]) =>
    replaceIn(state.firewallRules, id, operations),
  deleteFirewallRule(id: string) {
    const before = state.firewallRules.length;
    state.firewallRules = state.firewallRules.filter((rule) => rule.id !== id);
    return state.firewallRules.length < before;
  },
  /**
   * `checkAccessByIp`: an INBOUND rule whose source contains the address allows it. The backend
   * compares `"Ingress"` (capitalized) with the type, which the contract enumerates in lowercase: live, only
   * `0.0.0.0` passes (reading of `FirewallRuleHandler#checkIp`). The mock applies the intent.
   */
  checkIp: (ip: string) =>
    ip === '0.0.0.0' ||
    state.firewallRules.some((rule) => rule.type === 'ingress' && ipInCidr(ip, rule.source)),

  // --- runtimes ---------------------------------------------------------------------
  runtimes: () => state.runtimes,
  runtime: (id: string) => state.runtimes.find((runtime) => runtime.id === id),
  /** ADR 0097: a runtime of the ORGANIZATION (platform base + project), never a Dockerfile. */
  createRuntime(input: {
    name: string;
    technical_name: string;
    description?: string;
    base: string;
    project_id: string;
    labels?: Record<string, string>;
  }) {
    const created = createdAt();
    const runtime: MockRuntime = {
      id: nextId('rtm'),
      name: input.name,
      technical_name: input.technical_name,
      description: input.description ?? '',
      status: 'available',
      enabled: true,
      created,
      updated: created,
      scope: 'tenant',
      base: input.base,
      project_id: input.project_id,
      labels: input.labels ?? {},
    };
    state.runtimes.push(runtime);
    return runtime;
  },
  createVersion(
    runtimeId: string,
    input: {
      name: string;
      technical_name: string;
      description?: string;
      dependencies: { reference: string; version: string }[];
    },
  ) {
    const created = createdAt();
    const id = nextId('rtv');
    const version: MockRuntimeVersion = {
      id,
      runtime_id: runtimeId,
      name: input.name,
      technical_name: input.technical_name,
      description: input.description ?? '',
      created,
      updated: created,
      dependencies: input.dependencies.map((dependency, index) => ({
        id: `${id}_dep_${index + 1}`,
        ...dependency,
      })),
    };
    state.runtimeVersions.push(version);
    return version;
  },
  deleteRuntime(id: string) {
    const before = state.runtimes.length;
    state.runtimes = state.runtimes.filter((runtime) => runtime.id !== id);
    return state.runtimes.length < before;
  },
  versions: (runtimeId: string) =>
    state.runtimeVersions.filter((version) => version.runtime_id === runtimeId),
  version: (runtimeId: string, versionId: string) =>
    state.runtimeVersions.find((version) => version.runtime_id === runtimeId && version.id === versionId),
  builds: (runtimeId: string) =>
    state.builds.filter((build) => build.runtime_id === runtimeId).map((build) => advanceBuild(build)),
  build(runtimeId: string, buildId: string) {
    const build = state.builds.find((item) => item.runtime_id === runtimeId && item.id === buildId);
    return build ? advanceBuild(build) : undefined;
  },
  /**
   * `PATCH /runtimes/{id}/builds?version_id=&infrastructure_id=` (ADR 0097): a build run, in progress for
   * {@link BUILD_RUNNING_MS}, then `complete` with the image pinned by digest, copied into the version.
   */
  startBuild(runtimeId: string, initiator: string, versionId: string) {
    const created = createdAt();
    const version = state.runtimeVersions.find((item) => item.id === versionId);
    const build: MockBuild = {
      id: nextId('bld'),
      runtime_id: runtimeId,
      initiator,
      name: `Build ${state.runtimes.find((item) => item.id === runtimeId)?.technical_name ?? runtimeId} ${version?.technical_name ?? versionId}`,
      description: '',
      status: 'running',
      created,
      updated: created,
      parameters: [versionId],
    };
    state.builds.unshift(build);
    state.buildStartedAt[build.id] = Date.now();
    return build;
  },
  /** The log of a build: `install` (pip in the base) then the push container (crane). */
  buildLogs(build: MockBuild) {
    const lines = [
      {
        at: build.created,
        level: 'INFO',
        source: 'install',
        message: '[graal] base : Python 3.11.14, site user /home/graal/.local',
      },
      {
        at: build.created,
        level: 'INFO',
        source: 'install',
        message: 'Successfully installed pandas-2.2.3 tabulate-0.9.0',
      },
    ];
    const image = (build.metadata?.['results'] as Record<string, unknown> | undefined)?.['image'];
    return typeof image === 'string'
      ? [
          ...lines,
          {
            at: build.updated,
            level: 'INFO',
            source: 'driver',
            message: '[graal] layer : /home/graal/.local (61M)',
          },
          { at: build.updated, level: 'INFO', source: 'driver', message: `[graal] image : ${image}` },
        ]
      : lines;
  },

  // --- infrastructures ----------------------------------------------------------------
  infrastructures(tenant: string | null): ContractInfrastructure[] {
    const key = tenant ?? '';
    return [...db.infrastructures(tenant), ...(state.createdInfrastructures[key] ?? [])]
      .filter((infrastructure) => !state.deletedInfrastructures.has(infrastructure.id))
      .map((infrastructure) => ({ ...infrastructure, ...state.patchedInfrastructures[infrastructure.id] }));
  },
  infrastructure: (tenant: string | null, id: string) =>
    adminDb.infrastructures(tenant).find((infrastructure) => infrastructure.id === id),
  createInfrastructure(
    tenant: string | null,
    input: Omit<ContractInfrastructure, 'id' | 'created' | 'updated' | 'locked'>,
  ) {
    const created = createdAt();
    const infrastructure: ContractInfrastructure = {
      id: nextId('inf'),
      ...input,
      locked: false,
      created,
      updated: created,
    };
    const key = tenant ?? '';
    state.createdInfrastructures[key] = [...(state.createdInfrastructures[key] ?? []), infrastructure];
    return infrastructure;
  },
  patchInfrastructure(tenant: string | null, id: string, operations: PatchOperation[]) {
    const current = adminDb.infrastructure(tenant, id);
    if (!current) return undefined;
    const next = patchItem(current, operations);
    state.patchedInfrastructures[id] = next;
    return next;
  },
  deleteInfrastructure(tenant: string | null, id: string) {
    if (!adminDb.infrastructure(tenant, id)) return false;
    state.deletedInfrastructures.add(id);
    return true;
  },
  publicIps: (id: string) =>
    id === 'inf_graal_run_gpu' ? ['51.159.24.18'] : ['51.159.24.10', '51.159.24.11'],

  // --- instance types ---------------------------------------------------------------
  // `graal.mock.instance-catalog = 'graal'`: the real catalog ("Pricing" page, `pricing-db.ts`).
  instanceTypes: () => (graalCatalogRequested() ? GRAAL_INSTANCE_TYPES : INSTANCE_TYPES),
  instanceType: (id: string) =>
    (graalCatalogRequested() ? GRAAL_INSTANCE_TYPES : INSTANCE_TYPES).find((type) => type.id === id),

  // --- devices and enrollments ----------------------------------------------------------
  /** `online`: the presence filter of `GET /devices` (ADR 0085); the expected sites arrive first. */
  devices(online?: boolean) {
    edgeSitesArrive();
    return online === undefined ? state.devices : state.devices.filter((device) => device.online === online);
  },
  device(id: string) {
    edgeSitesArrive();
    return state.devices.find((device) => device.id === id);
  },
  patchDevice: (id: string, operations: PatchOperation[]) => replaceIn(state.devices, id, operations),
  deleteDevice(id: string) {
    const before = state.devices.length;
    state.devices = state.devices.filter((device) => device.id !== id);
    return state.devices.length < before;
  },
  enrollments: () => {
    edgeSitesArrive();
    return state.enrollments;
  },
  enrollment: (id: string) => state.enrollments.find((enrollment) => enrollment.id === id),
  /**
   * `POST /enrollments`. Agent mode (ADR 0085, protocol v1 §7): an `XXXX-XXXX` code and the installation
   * command, returned ONCE and never stored; the site "pastes the command"
   * {@link EDGE_ARRIVAL_MS} later. The PKCS#12 of the kubeconfig mode is still returned.
   */
  createEnrollment(input: { description?: string; metadata?: Record<string, unknown> }, apiOrigin: string) {
    const created = createdAt();
    const id = nextId('enr');
    const enrollment: MockEnrollment = {
      id,
      description: input.description ?? '',
      device_certificate: fakeCertificate(id),
      created,
      updated: created,
      ...(input.metadata ? { metadata: input.metadata } : {}),
    };
    state.enrollments.unshift(enrollment);
    const location = input.metadata?.['location'];
    state.pendingEdgeSites.push({
      enrollmentId: id,
      name: input.description ?? '',
      location: typeof location === 'string' ? location : '',
      issuedAt: Date.now(),
    });
    const code = fakeCode(state.sequence);
    return {
      ...enrollment,
      code,
      install_command: `curl -fsSL ${apiOrigin}/api/v1/edge/install.sh | sudo sh -s -- --code ${code}`,
    };
  },
  deleteEnrollment(id: string) {
    const before = state.enrollments.length;
    state.enrollments = state.enrollments.filter((enrollment) => enrollment.id !== id);
    state.pendingEdgeSites = state.pendingEdgeSites.filter((site) => site.enrollmentId !== id);
    return state.enrollments.length < before;
  },

  // --- bridges ------------------------------------------------------------------------
  bridges: () => state.bridges,
  bridge: (id: string) => state.bridges.find((bridge) => bridge.id === id),
  createBridge(
    input: { type: string; description?: string; metadata: Record<string, string> },
    owner: string,
  ) {
    const created = createdAt();
    const bridge: MockBridge = {
      id: `brg_${slug(input.type)}_${String(state.sequence + 1).padStart(3, '0')}`,
      type: input.type,
      description: input.description ?? '',
      owner,
      created,
      updated: created,
      configuration: {},
      metadata: input.metadata,
      locked: false,
    };
    state.sequence += 1;
    state.bridges.push(bridge);
    return bridge;
  },
  /**
   * JSON Patch (`updateBridge`): returns the patched bridge WITHOUT saving it — the handler validates it
   * first (`saveBridge`), like the backend. `configuration`, rendered at read time, is not written.
   */
  patchBridge(id: string, operations: PatchOperation[]) {
    const index = state.bridges.findIndex((bridge) => bridge.id === id);
    if (index < 0) return undefined;
    const next = patchItem(
      state.bridges[index]!,
      operations.filter((operation) => !operation.path.startsWith('/configuration')),
    );
    next.metadata = Object.fromEntries(
      Object.entries(next.metadata ?? {}).map(([key, value]) => [key, String(value)]),
    );
    return next;
  },
  saveBridge(bridge: MockBridge) {
    state.bridges = state.bridges.map((item) => (item.id === bridge.id ? bridge : item));
  },
  deleteBridge(id: string) {
    const before = state.bridges.length;
    state.bridges = state.bridges.filter((bridge) => bridge.id !== id);
    return state.bridges.length < before;
  },
};

/** A build launched by the console ends after {@link BUILD_RUNNING_MS}: image published and copied. */
function advanceBuild(build: MockBuild): MockBuild {
  const started = state.buildStartedAt[build.id];
  if (started === undefined || build.status !== 'running' || Date.now() - started < BUILD_RUNNING_MS)
    return build;
  const digest = `sha256:${build.id
    .replace(/[^0-9a-f]/gu, '')
    .padEnd(64, 'a')
    .slice(0, 64)}`;
  const image = `${MOCK_BUILD_REPOSITORY}/runtime-${build.runtime_id}@${digest}`;
  build.status = 'complete';
  build.updated = new Date(Date.parse(build.created) + 90_000).toISOString();
  build.metadata = { results: { image, digest } };
  const version = state.runtimeVersions.find((item) => item.id === build.parameters[0]);
  if (version) {
    version.image = image;
    version.build_id = build.id;
  }
  return build;
}
