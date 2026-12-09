// SPDX-License-Identifier: Apache-2.0
/**
 * État MSW du lot **L5 — Administration et exécution** : quotas et capacité, usage et coûts,
 * tickets, règles de pare-feu, runtimes (versions, dépendances, constructions), infrastructures,
 * appareils et enrôlements, bridges. Les espaces de travail, endpoints de serving et streams
 * vivent dans `workloads-db.ts`.
 *
 * Toutes les formes sont celles du CONTRAT (`merged.yaml`), validées par
 * `handlers.contract.test.ts` : aucune clé inventée. Là où le backend diffère du contrat sans que
 * ce soit mesuré (par exemple `CostStats.total` sérialisé en `amount`/`currency` par
 * `@JsonUnwrapped`, déduit de `CostStatsMixin`), le mock suit le contrat et la console lit les deux.
 *
 * Identifiants à compteur, jamais l'horloge : les captures se rejouent à l'identique.
 */
import { NOW } from '@/features/design-lab/fixtures';
import { applyPatch, db, INSTANCE_TYPES, MOCK_PROJECT_ID, type ContractInfrastructure } from './db';
import { GRAAL_INSTANCE_TYPES, graalCatalogRequested } from './pricing-db';

const DAY = 86_400_000;
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();
type PatchOperation = { op: string; path: string; value?: unknown };

// --- quotas et capacité ------------------------------------------------------------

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
 * Les quotas du locataire de démo, sur les VRAIES clés de `Quotas.java` et dans la forme de `GET /quotas` : une ligne
 * par clé, portée `default` (défaut de la plateforme), `sku` (offre) ou `tenant` (posée pour ce locataire par
 * l'administrateur de la PLATEFORME, `PUT /tenants/{tenantId}/quotas/{key}`, décision D6). Les défauts de
 * plateforme de la somme des runs en cours sont ceux du chart : 8 vCPU (`runs.cpu.max`), 16 Gio (`runs.memory.max`) ;
 * le locataire de démo a été relevé à 12 vCPU et 64 Gio, et la taille d'un run à 8 vCPU / 48 Gio
 * (`MOCK_RESOURCE_QUOTAS` de `workloads-handlers.ts` les lit ici). Le `current` de `run.max.parallel`,
 * `runs.cpu.max` et `runs.memory.max` est un USAGE, recalculé à chaque `GET /quotas` (`admin-handlers.ts`).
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
    quota('jobs.max', 'sku', 'Jobs', 'Jobs déclarés dans le tenant, tous projets confondus.', 50, 17),
    quota('workspaces.max', 'default', 'Espaces de travail', 'Espaces de travail déclarés.', 10, 5),
    quota('endpoints.max', 'default', 'Endpoints de serving', 'Modèles servis en ligne.', 3, 1),
    quota('devices.max', 'sku', 'Appareils', 'Appareils en périphérie enrôlés.', 10, 9),
    quota('enrollments.max', 'default', 'Enrôlements', 'Certificats émis et pas encore utilisés.', 5, 1),
    quota('run.max.parallel', 'default', 'Runs simultanés', 'Runs en cours au même instant.', 100, 0),
    quota(
      'job.cpu.max',
      'tenant',
      'vCPU d’un run',
      'vCPU d’un seul run ou espace (somme de ses pods).',
      8,
      0,
    ),
    quota('job.memory.max', 'tenant', 'Mémoire d’un run', 'Mémoire d’un seul run ou espace, en Gio.', 48, 0),
    quota(
      'runs.cpu.max',
      'tenant',
      'vCPU en cours',
      'vCPU de tous les runs en cours et espaces en marche de l’organisation.',
      12,
      0,
    ),
    quota(
      'runs.memory.max',
      'tenant',
      'Mémoire en cours',
      'Mémoire de tous les runs en cours et espaces en marche de l’organisation, en Gio.',
      64,
      0,
    ),
  ];
}

/** `TargetInfo` : nœuds, vCPU et mémoire de l'infrastructure (min, max, courant). */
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

/** `Services` : ce que le cluster d'une infrastructure sait exécuter. */
export const INFRASTRUCTURE_SERVICES = {
  logging: true,
  workflow: true,
  nvidia: false,
  scheduler: true,
  runtimes: { spark: true, mxnet: false, tensorflow: false, xgboost: false },
};

// --- usage et coûts ------------------------------------------------------------------

export type MockUsage = {
  product_type: 'INSTANCE' | 'EGRESS' | 'LOGS' | 'SUPPORT';
  quantity: number;
  product_reference: string;
  created: string;
  dimensions: Record<string, string>;
};

/**
 * Grille de prix (EUR) de la démo, à la manière de `init-data-price.csv` : une instance se paie au
 * mois et se facture à la minute (`CostManager` : `amount / MINUTES_IN_MONTH`), l'egress et les
 * journaux au Go. Le contexte `graal` du backend n'en a AUCUNE (revue FI-14) : coûts nuls en live.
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

/** Consommation quotidienne sur 30 jours, déterministe (aucun aléa) : jobs par projet. */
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
      // Variation lisible et reproductible : ±30 % selon le jour et le projet.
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
    // F8.12 : un espace de travail SANS projet — son usage a sa propre ligne, « Sans projet ».
    usages.push({
      product_type: 'INSTANCE',
      quantity: 120,
      product_reference: 'Standard_Development_D2_v1',
      created: iso,
      dimensions: { workspace_id: 'ws_exploration' },
    });
    // Un type d'instance absent de la grille : compté à zéro, nommé dans `unpriced`.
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

/** Coût d'une ligne d'usage selon la grille (`CostManager#computeCostFromUsage`). */
export function usageCost(usage: MockUsage): number {
  const price = PRICES[usage.product_reference];
  if (!price) return 0;
  if (price.monthly !== undefined) return (price.monthly / MINUTES_IN_MONTH) * usage.quantity;
  return (price.perUnit ?? 0) * usage.quantity;
}

const round2 = (value: number) => Math.round(value * 100) / 100;

/** `CostStats` du contrat : total, coût par période, cumul, ventilation par type de produit. */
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
  // Arrondi à la fin seulement : arrondir à chaque ajout ferait dériver la somme des types du total.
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
 * `GET /costs/projects` (`getCostsByProject`, F8.12) : une ligne par projet, plus une sans
 * `project_id` pour l'usage rattaché à aucun projet ; montant, ventilation par type, produits sans
 * prix (`TYPE/référence`, comptés à zéro) ; du plus cher au moins cher — comme `CostManager`.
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
    // ADR 0089 : l'alloué = minutes d'instance × taille du type (un type hors catalogue ne compte pas).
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

/** Taille d'une instance des types de la démo (catalogue `GET /instancetypes`), pour l'alloué (ADR 0089). */
export const INSTANCE_SIZES: Record<string, { vcpus: number; memoryGib: number }> = {
  Standard_Development_D2_v1: { vcpus: 2, memoryGib: 8 },
  Standard_General_D4_v1: { vcpus: 4, memoryGib: 16 },
  Standard_Memory_E8_v1: { vcpus: 8, memoryGib: 64 },
  Standard_GPU_N8_v1: { vcpus: 8, memoryGib: 56 },
};

/**
 * Le taux mesuré de la démo, déterministe : un projet bien dimensionné, un projet surdimensionné (alerte douce sous
 * 30 %), un projet jamais relevé (taux absent, couverture 0), et l'espace sans projet. Les champs suivent le contrat :
 * ABSENTS quand inconnus.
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

/**
 * `GET /subscription-usage` (ADR 0089, chantier 5) : 64 vCPU souscrits, quota de 48 vCPU, pic alloué de 36 vCPU, 6 en
 * cours. Les e2e simulent un quota illisible par `sessionStorage['graal.mock.subscription'] = 'quota-forbidden'`.
 */
export function subscriptionUsage(from: string, to: string, variant: string | null) {
  const forbidden = variant === 'quota-forbidden';
  return {
    mode: 'self-hosted',
    period: { from, to },
    vcpu_subscribed: variant === 'sans-souscription' ? null : 64,
    vcpu_quota: forbidden ? null : 48,
    vcpu_quota_status: forbidden ? 'forbidden' : 'ok',
    vcpu_quota_key: forbidden ? null : 'limits.cpu',
    run_namespace: 'graal-run',
    vcpu_in_use: forbidden ? null : 6,
    vcpu_peak_allocated: 36,
    vcpu_peak_at: new Date(NOW.getTime() - 9 * DAY + 14 * 3_600_000).toISOString(),
    unsized_instance_types: ['Standard_GPU_N16_v2'],
  };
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
      title: 'Relever le plafond de vCPU en cours à 16',
      description: 'Les runs de consolidation du lundi saturent les 12 vCPU de l’organisation.',
      details: { type: 'quota', scope: 'runs.cpu.max', new_value: 16 },
      created: at(-2 * DAY),
      updated: at(-2 * DAY),
    },
    {
      id: 'tkt_run_bloque',
      tenant_id: 'energie-demo',
      status: 'CLOSED',
      title: 'Run bloqué en file d’attente',
      description: 'Le run #41 de conso-regionale est resté « queued » vingt minutes.',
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
      description: 'Bureaux de Nantes — accès à la console et à l’API.',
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
      description: 'Export des prévisions vers le SI de la région.',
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

/** `a.b.c.d` dans `a.b.c.d/n` ? (IPv4 seulement : c'est ce que teste `FirewallRuleHandler#matches`.) */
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
  /** ADR 0097 : `platform` (catalogue) ou `tenant` (construit par l'organisation, base + paquets pip). */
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

/** Le dépôt des images construites de l'organisation de démo (métadonnée `runtime-build-repository`). */
export const MOCK_BUILD_REPOSITORY = 'registry.example.com/graal-builds/acme';
/** Une construction lancée par la console : en cours 2 s (temps écoulé, aucune minuterie), puis `complete`. */
export const BUILD_RUNNING_MS = 2_000;

/** Les 4 runtimes du périmètre, versions ALIGNÉES sur les images (revue RT-17 : la graine du backend ne l'est pas). */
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
    runtime('rtm_python', 'Python', 'python', 'Interpréteur Python et bibliothèques de données.', {
      famille: 'generaliste',
    }),
    runtime('rtm_spark', 'Apache Spark', 'spark-py', 'PySpark en mode local, lecture S3A.', {
      famille: 'distribue',
    }),
    runtime('rtm_bash', 'Bash', 'toolbox', 'Shell et outils système (curl, jq, aws).'),
    runtime('rtm_lowcode', 'Low-code', 'lowcode', 'Exécute le code généré par l’éditeur low-code.'),
    {
      id: 'rtm_pandas',
      name: 'Pandas 2 (organisation)',
      technical_name: 'pandas-2',
      description: 'Base Python de la plateforme plus pandas et tabulate (ADR 0097).',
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

// --- infrastructures, appareils, enrôlements, bridges --------------------------------

export type MockDevice = {
  id: string;
  name: string;
  type: string;
  description: string;
  location: string;
  country: string;
  created: string;
  updated: string;
  /** Comme l'API (ADR 0085, lot E4) : `mode` est publié, la cible d'un site agent ne l'est pas. */
  mode?: string;
  target?: { type: 'kubernetes'; subtype: string; mode: string };
  allowed_instance_types: string[];
  labels: Record<string, string>;
  trusted: boolean;
  /** Mode agent (ADR 0085) seulement : absents pour un appareil `kubeconfig`. */
  online?: boolean;
  last_seen?: string;
  agent_version?: string;
};

/**
 * `code` et `install_command` ne sont JAMAIS gardés (rendus une fois, comme au backend, qui n'en
 * garde qu'une empreinte) ; `edge` retient seulement qu'un site doit arriver pour cet enrôlement.
 */
export type MockEnrollment = {
  id: string;
  description: string;
  device_certificate: string;
  created: string;
  updated: string;
  metadata?: Record<string, unknown>;
};

/** Un site edge attendu : l'agent « colle la commande » {@link EDGE_ARRIVAL_MS} après l'émission du code. */
type PendingEdgeSite = { enrollmentId: string; name: string; location: string; issuedAt: number };

/**
 * Délai (horloge RÉELLE) entre l'émission d'un code et l'arrivée du site en ligne : le temps que
 * le technicien colle la commande. Ni minuterie ni état caché : la lecture suivante le constate.
 */
export const EDGE_ARRIVAL_MS = 4_000;

/** Version de l'agent des sites simulés (`devices/agent`, `graal_edge_agent.__version__`). */
export const MOCK_AGENT_VERSION = '1.0.0';

/** Horodatage relatif à l'horloge RÉELLE : « dernier contact il y a 12 s » reste vrai dans une capture. */
const live = (offsetMs: number) => new Date(Date.now() + offsetMs).toISOString();

/**
 * Un pont tel que la base le garde : ses `metadata` (ADR 0054). La `configuration` d'un pont YARN
 * n'est PAS stockée : le handler la rend à la lecture (`bridgeClientFiles`), comme `YarnClientConfig`.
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
      id: 'dev_poste_source_nantes',
      name: 'poste-source-nantes',
      type: 'edge',
      description: 'Passerelle de mesure du poste source de Nantes-Est.',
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
      id: 'dev_poste_source_angers',
      name: 'poste-source-angers',
      type: 'edge',
      description: 'Passerelle de mesure du poste source d’Angers.',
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
      // Un appareil d'avant l'ADR 0085 : mode kubeconfig (ADR 0027), pas de présence suivie.
      id: 'dev_passerelle_laval',
      name: 'passerelle-laval',
      type: 'edge',
      description: 'Passerelle du réseau privé de Laval (mode kubeconfig).',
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

/** Certificat d'appareil FACTICE : la forme PEM, pas une clé réelle (aucune entropie). */
/** Comme l'API (`X509CertificateSerializer`) : un magasin PKCS#12 encodé en base64, pas un PEM. */
const fakeCertificate = (id: string) => btoa(`pkcs12-factice-graal-${id}`);

function seedEnrollments(): MockEnrollment[] {
  return [
    {
      id: 'enr_poste_source_cholet',
      description: 'Poste source de Cholet (livraison prévue lundi).',
      device_certificate: fakeCertificate('enr_poste_source_cholet'),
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
      description: 'Pont YARN des clients Hadoop de l’ancien cluster CDH de Nantes.',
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

/** Les quatre métadonnées qu'exige `BridgeManager#checkYarnBridge` ; la première manquante, ou `undefined`. */
export const YARN_REQUIRED_METADATA = ['identity_id', 'project_id', 'infrastructure_id', 'bucket'] as const;
export function missingYarnMetadata(bridge: { type: string; metadata: Record<string, string> }) {
  if (bridge.type.toLowerCase() !== 'yarn') return undefined;
  return YARN_REQUIRED_METADATA.find((key) => (bridge.metadata[key] ?? '').trim() === '');
}

/** Adresse du pont des fichiers rendus (`graal.yarn.bridge-address` par défaut). */
const YARN_BRIDGE_ADDRESS = 'graal-yarn-bridge:8032';
const xmlProperty = (name: string, value: string) =>
  `  <property><name>${name}</name><value>${value}</value></property>\n`;
const xmlDocument = (body: string) =>
  `<?xml version="1.0"?>\n<!-- Rendu par graal (pont YARN, ADR 0054). -->\n<configuration>\n${body}</configuration>\n`;

/**
 * Les fichiers du client (`YarnClientConfig#render`) : trois XML et, si `withToken`, un fichier de
 * jetons FACTICE en base64 (`HDTS` + octets non imprimables : la forme d'un `Credentials` Hadoop,
 * aucune valeur réelle).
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
    files['graal-yarn.tokens'] = btoa(`HDTS\u0000\u0001\u00ffjeton-factice-${bridge.id}`);
    files['graal-s3.env'] = 'AWS_ACCESS_KEY_ID=FACTICE\nAWS_SECRET_ACCESS_KEY=factice\n';
  }
  return files;
}

// --- état ---------------------------------------------------------------------------

type State = {
  quotas: MockQuota[];
  usages: MockUsage[];
  tickets: MockTicket[];
  firewallRules: MockFirewallRule[];
  runtimes: MockRuntime[];
  runtimeVersions: MockRuntimeVersion[];
  /** Le départ RÉEL (Date.now) d'une construction lancée par la console : son statut se déduit du temps écoulé. */
  buildStartedAt: Record<string, number>;
  builds: MockBuild[];
  /** Infrastructures créées pendant la session, par tenant ; les graines viennent de `db.ts`. */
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

/** Identifiant de session : préfixe + compteur (aucune horloge). */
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

/** JSON Patch sur un objet de l'état : `updated` avance, l'identifiant ne change jamais. */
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

/** Heure de création d'un objet de session : après la graine, au pas du compteur. */
const createdAt = () => new Date(NOW.getTime() + (state.sequence + 1) * 60_000).toISOString();

/** Code FACTICE `XXXX-XXXX` ([A-Z2-9] sans I ni O), déterministe : aucune entropie, rien à protéger. */
const CODE_ALPHABET = 'ABCDEFGHJKLMNPQRSTUVWXYZ23456789';
const fakeCode = (seed: number) => {
  const chars = Array.from(
    { length: 8 },
    (_, index) => CODE_ALPHABET[(seed * 7 + index * 11) % CODE_ALPHABET.length],
  );
  return `${chars.slice(0, 4).join('')}-${chars.slice(4).join('')}`;
};

/**
 * Les sites attendus dont le délai est passé « collent leur commande » : comme `POST /edge/enroll`
 * puis la première `presence` — l'enrôlement est consommé, le device naît EN LIGNE, en mode agent
 * (`DeviceManager#enrollAgent`). Il porte le nom saisi (le backend prendrait aujourd'hui le nom
 * d'hôte de l'agent : écart signalé au lot E1).
 */
function arriveEdgeSites(): void {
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
  // --- quotas et capacité ---------------------------------------------------------
  quotas: () => state.quotas,
  quota: (key: string) => state.quotas.find((quota) => quota.key === key),
  capacity: () => TENANT_CAPACITY,
  infrastructureCapacity: (id: string) => (id === 'inf_graal_run_gpu' ? GPU_CAPACITY : TENANT_CAPACITY),

  // --- usage et coûts ---------------------------------------------------------------
  /** `GET /usages` et `GET /costs` : dimension `tenant` (défaut) ou `project` + `project=<id>`. */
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
   * `checkAccessByIp` : une règle ENTRANTE dont la source contient l'adresse l'autorise. Le backend
   * compare `"Ingress"` (majuscule) au type, que le contrat énumère en minuscules : en live, seule
   * `0.0.0.0` passe (lecture de `FirewallRuleHandler#checkIp`). Le mock applique l'intention.
   */
  checkIp: (ip: string) =>
    ip === '0.0.0.0' ||
    state.firewallRules.some((rule) => rule.type === 'ingress' && ipInCidr(ip, rule.source)),

  // --- runtimes ---------------------------------------------------------------------
  runtimes: () => state.runtimes,
  runtime: (id: string) => state.runtimes.find((runtime) => runtime.id === id),
  /** ADR 0097 : un runtime de l'ORGANISATION (base de la plateforme + projet), jamais de Dockerfile. */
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
   * `PATCH /runtimes/{id}/builds?version_id=&infrastructure_id=` (ADR 0097) : un run de construction, en cours
   * {@link BUILD_RUNNING_MS}, puis `complete` avec l'image épinglée par digest, recopiée dans la version.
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
  /** Le journal d'une construction : `install` (pip dans la base) puis le conteneur de poussée (crane). */
  buildLogs(build: MockBuild) {
    const lines = [
      {
        at: build.created,
        level: 'INFO',
        source: 'install',
        message: '[graal] base : Python 3.11.14, site utilisateur /home/graal/.local',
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
            message: '[graal] couche : /home/graal/.local (61M)',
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

  // --- types d'instance -------------------------------------------------------------
  // `graal.mock.instance-catalog = 'graal'` : le catalogue réel (page « Tarifs », `pricing-db.ts`).
  instanceTypes: () => (graalCatalogRequested() ? GRAAL_INSTANCE_TYPES : INSTANCE_TYPES),
  instanceType: (id: string) =>
    (graalCatalogRequested() ? GRAAL_INSTANCE_TYPES : INSTANCE_TYPES).find((type) => type.id === id),

  // --- appareils et enrôlements --------------------------------------------------------
  /** `online` : le filtre de présence de `GET /devices` (ADR 0085) ; les sites attendus arrivent d'abord. */
  devices(online?: boolean) {
    arriveEdgeSites();
    return online === undefined ? state.devices : state.devices.filter((device) => device.online === online);
  },
  device(id: string) {
    arriveEdgeSites();
    return state.devices.find((device) => device.id === id);
  },
  patchDevice: (id: string, operations: PatchOperation[]) => replaceIn(state.devices, id, operations),
  deleteDevice(id: string) {
    const before = state.devices.length;
    state.devices = state.devices.filter((device) => device.id !== id);
    return state.devices.length < before;
  },
  enrollments: () => {
    arriveEdgeSites();
    return state.enrollments;
  },
  enrollment: (id: string) => state.enrollments.find((enrollment) => enrollment.id === id),
  /**
   * `POST /enrollments`. Mode agent (ADR 0085, protocole v1 §7) : un code `XXXX-XXXX` et la commande
   * d'installation, rendus UNE fois et jamais stockés ; le site « colle la commande »
   * {@link EDGE_ARRIVAL_MS} plus tard. Le PKCS#12 du mode kubeconfig reste rendu.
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
   * JSON Patch (`updateBridge`) : rend le pont patché SANS l'enregistrer — le handler le valide
   * d'abord (`saveBridge`), comme le backend. `configuration`, rendue à la lecture, ne s'écrit pas.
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

/** Une construction lancée par la console finit après {@link BUILD_RUNNING_MS} : image publiée et recopiée. */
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
