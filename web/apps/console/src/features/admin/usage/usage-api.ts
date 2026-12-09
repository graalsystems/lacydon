// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Usage et coûts (lot L5) — `GET /usages` et `GET /costs` (tags `usage` et `cost`).
 *
 * TODO client généré : ces opérations ne sont pas dans le client de la console ; C7 régénère
 * `@graal/api` depuis `backend/protocol`. Appels typés locaux en attendant.
 *
 * Forme de la dimension, lue dans `CostHandler` et `UsageHandler` : `for` absent = `tenant`,
 * `for=project` exige le paramètre `project=<id>` (le contrat le laisse passer par `params`, objet
 * éclaté en paramètres de query) ; de même `for=job&job=<id>` et `for=workflow&workflow=<id>`.
 * `for=job:<id>` n'existe PAS : le backend répond 400 WRONG_TYPE_PARAMETER — c'est ce qu'envoyaient
 * les onglets Coûts d'un job et d'un workflow jusqu'au 2026-10-05 (ils passent par ici désormais).
 *
 * Droits (2026-10-05) : le locataire entier exige `/tenant/admin` ; un projet, un job ou un
 * workflow, le droit de le LIRE. Sinon 403, rendu « accès refusé » traduit.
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
 * `CostStats` du contrat. Le backend sérialise `total` (un `MonetaryAmount`) avec `@JsonUnwrapped`
 * (`CostStatsMixin`) : il arrive très probablement à plat, en `amount` et `currency` (DÉDUIT de la
 * lecture, non mesuré). `costTotal` lit les deux formes.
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
 * `ProjectCost` du contrat (F8.12, 2026-10-10) : le coût d'UN projet sur la fenêtre. `project_id`
 * absent = l'usage rattaché à aucun projet (espace sans projet, entrepôt, endpoint). `unpriced` nomme
 * les produits consommés sans prix dans la grille (`TYPE/référence`), comptés à zéro.
 */
export type ContractProjectCost = {
  project_id?: string;
  amount?: number;
  currency?: string;
  by_type?: Record<string, number>;
  unpriced?: string[];
  /**
   * Taux d'utilisation (ADR 0089, chantier 4) — ajouts du contrat, ABSENTS quand inconnus (jamais 0 pour « non
   * mesuré ») : vCPU × heures et Gio × heures alloués (usages INSTANCE), consommés par les charges mesurées, leur
   * rapport sur ces mêmes charges, et la part de l'alloué qui a une mesure (`utilization_coverage`).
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
 * `GET /costs/projects` (`getCostsByProject`) : le coût de chaque projet du locataire, du plus cher
 * au moins cher, en UN appel (au lieu d'un `GET /costs?for=project` par ligne). `/tenant/admin`.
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
