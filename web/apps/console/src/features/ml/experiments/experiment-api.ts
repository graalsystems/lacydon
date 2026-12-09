// SPDX-License-Identifier: Apache-2.0
import { apiFetch, toPage, type JsonPatchOperation, type NormalizedPage, type SpringPage } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Suivi d'expériences — tag `experiment` de `merged.yaml`, sous un projet
 * (`/projects/{projectId}/experiments/…`) : `findExperiments`, `createExperiment`,
 * `findExperimentById`, `updateExperiment`, `deleteExperimentById`, `getExperimentById` (les
 * métriques de l'expérience), `findRunsForExperiment`, `findExperimentRunById`,
 * `deleteExperimentRunById`, `getExperimentRunMetrics`, `getExperimentRunParams`.
 *
 * TODO client généré : aucune de ces opérations n'est dans le client de la console
 * (`src/api/contract.ts`), et `web/packages/api` est régénéré depuis `backend/protocol` par C7.
 * Ces appels typés locaux disparaissent au profit du client orval quand il sera là.
 *
 * La console ne JOURNALISE ni métrique ni paramètre (`LogExperimentRunMetrics`,
 * `LogExperimentRunParams`) : c'est le travail du job d'entraînement, par le client MLflow.
 * `POST …/params` répond d'ailleurs 500 aujourd'hui (revue DM-07, chantier C14).
 */

export type ContractExperiment = {
  id?: string;
  name?: string;
  description?: string;
  owner?: string;
  project_id?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
};

export type ContractExperimentRun = {
  id?: string;
  name?: string;
  description?: string;
  experiment_id?: string;
  project_id?: string;
  owner?: string;
  /** Statut MLflow : `RUNNING`, `SCHEDULED`, `FINISHED`, `FAILED`, `KILLED`. */
  status?: string;
  start?: string;
  end?: string;
  update?: string;
  artifact_uri?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
  /** Le run de job graal qui a produit ce run MLflow (jeton de run, ADR 0042 §2) ; absent sinon. */
  job_id?: string;
  job_run_id?: string;
};

/** `RunMetric` : `timestamp` est une date ISO au contrat, des millisecondes au backend (`metrics.ts`). */
export type ContractRunMetric = { key?: string; value?: number; step?: number; timestamp?: string | number };

/** `RunParam` : `value` est un nombre au contrat, une chaîne au backend (`metrics.ts`). */
export type ContractRunParam = { key?: string; value?: string | number };

const enc = encodeURIComponent;
const experimentsUrl = (projectId: string) => `/projects/${enc(projectId)}/experiments`;
const experimentUrl = (projectId: string, experimentId: string) =>
  `${experimentsUrl(projectId)}/${enc(experimentId)}`;
const runUrl = (projectId: string, experimentId: string, runId: string) =>
  `${experimentUrl(projectId, experimentId)}/runs/${enc(runId)}`;

/** `GET /projects/{id}/experiments?page&size` — `ExperimentPage` : pagination serveur au contrat. */
export const listExperiments = (
  projectId: string,
  params: { page: number; size: number },
  signal?: AbortSignal,
) =>
  apiFetch<SpringPage<ContractExperiment>>({
    url: experimentsUrl(projectId),
    method: 'GET',
    params,
    signal,
  }).then((payload): NormalizedPage<ContractExperiment> => toPage(payload));

export const getExperiment = (projectId: string, experimentId: string, signal?: AbortSignal) =>
  apiFetch<ContractExperiment>({ url: experimentUrl(projectId, experimentId), method: 'GET', signal });

/** Création : le backend répond 201 (`ServerResponse.created`), le contrat déclare 200. */
export const createExperiment = (projectId: string, input: ContractExperiment) =>
  apiFetch<ContractExperiment>({
    url: experimentsUrl(projectId),
    method: 'POST',
    data: input,
    resource: 'experiment',
  });

/** Édition en JSON Patch RFC 6902 — jamais de PUT complet (règle 5 de `web/CLAUDE.md`). */
export const patchExperiment = (projectId: string, experimentId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractExperiment>({
    url: experimentUrl(projectId, experimentId),
    method: 'PATCH',
    data: operations,
  });

/** Suppression : 202 sans corps. */
export const deleteExperiment = (projectId: string, experimentId: string) =>
  apiFetch<void>({ url: experimentUrl(projectId, experimentId), method: 'DELETE' });

/**
 * `GET …/experiments/{id}/metrics` (`getExperimentById` au contrat, nom trompeur) : les points de
 * TOUS les runs de l'expérience. Le contrat ne dit pas de quel run vient un point (le backend émet
 * un `runId` que `RunMetric` ne déclare pas) : l'écran n'en tire que les métriques suivies.
 */
export const getExperimentMetrics = (projectId: string, experimentId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunMetric[]>({
    url: `${experimentUrl(projectId, experimentId)}/metrics`,
    method: 'GET',
    signal,
  });

/**
 * `GET …/runs` — `ExperimentRunPage`. Le contrat ne déclare pas `page`/`size` sur cette opération ;
 * le backend les lit (`PageUtils.getPageable`, `ExperimentHandler#findRunsForExperiment`) : sans eux,
 * il servirait sa page par défaut, et la comparaison ne verrait pas tous les runs.
 */
export const listExperimentRuns = (
  projectId: string,
  experimentId: string,
  params: { page: number; size: number },
  signal?: AbortSignal,
) =>
  apiFetch<SpringPage<ContractExperimentRun>>({
    url: `${experimentUrl(projectId, experimentId)}/runs`,
    method: 'GET',
    params,
    signal,
  }).then((payload): NormalizedPage<ContractExperimentRun> => toPage(payload));

export const getExperimentRun = (
  projectId: string,
  experimentId: string,
  runId: string,
  signal?: AbortSignal,
) => apiFetch<ContractExperimentRun>({ url: runUrl(projectId, experimentId, runId), method: 'GET', signal });

export const deleteExperimentRun = (projectId: string, experimentId: string, runId: string) =>
  apiFetch<void>({ url: runUrl(projectId, experimentId, runId), method: 'DELETE' });

export const getRunMetrics = (projectId: string, experimentId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunMetric[]>({
    url: `${runUrl(projectId, experimentId, runId)}/metrics`,
    method: 'GET',
    signal,
  });

export const getRunParams = (projectId: string, experimentId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunParam[]>({
    url: `${runUrl(projectId, experimentId, runId)}/params`,
    method: 'GET',
    signal,
  });

// --- requêtes ----------------------------------------------------------------

export const EXPERIMENTS_PAGE_SIZE = 20;
/** Les runs d'une expérience se lisent d'un bloc : la comparaison doit pouvoir les proposer tous. */
export const RUNS_FETCH_SIZE = 100;

export const experimentKeys = {
  all: (tenant: string, projectId: string) => [tenant, 'project', projectId, 'experiments'] as const,
  list: (tenant: string, projectId: string, page: number) =>
    [tenant, 'project', projectId, 'experiments', 'list', page] as const,
  experiment: (tenant: string, projectId: string, experimentId: string) =>
    [tenant, 'project', projectId, 'experiments', experimentId] as const,
  metrics: (tenant: string, projectId: string, experimentId: string) =>
    [tenant, 'project', projectId, 'experiments', experimentId, 'metrics'] as const,
  runs: (tenant: string, projectId: string, experimentId: string) =>
    [tenant, 'project', projectId, 'experiments', experimentId, 'runs'] as const,
  run: (tenant: string, projectId: string, experimentId: string, runId: string) =>
    [tenant, 'project', projectId, 'experiments', experimentId, 'runs', runId] as const,
  runMetrics: (tenant: string, projectId: string, experimentId: string, runId: string) =>
    [tenant, 'project', projectId, 'experiments', experimentId, 'runs', runId, 'metrics'] as const,
  runParams: (tenant: string, projectId: string, experimentId: string, runId: string) =>
    [tenant, 'project', projectId, 'experiments', experimentId, 'runs', runId, 'params'] as const,
};

export const experimentsQuery = (tenant: string, projectId: string, page: number) =>
  queryOptions({
    queryKey: experimentKeys.list(tenant, projectId, page),
    queryFn: ({ signal }) => listExperiments(projectId, { page, size: EXPERIMENTS_PAGE_SIZE }, signal),
    placeholderData: keepPreviousData,
  });

export const experimentQuery = (tenant: string, projectId: string, experimentId: string) =>
  queryOptions({
    queryKey: experimentKeys.experiment(tenant, projectId, experimentId),
    queryFn: ({ signal }) => getExperiment(projectId, experimentId, signal),
  });

export const experimentMetricsQuery = (tenant: string, projectId: string, experimentId: string) =>
  queryOptions({
    queryKey: experimentKeys.metrics(tenant, projectId, experimentId),
    queryFn: ({ signal }) => getExperimentMetrics(projectId, experimentId, signal),
  });

export const experimentRunsQuery = (tenant: string, projectId: string, experimentId: string) =>
  queryOptions({
    queryKey: experimentKeys.runs(tenant, projectId, experimentId),
    queryFn: ({ signal }) =>
      listExperimentRuns(projectId, experimentId, { page: 0, size: RUNS_FETCH_SIZE }, signal),
  });

export const experimentRunQuery = (tenant: string, projectId: string, experimentId: string, runId: string) =>
  queryOptions({
    queryKey: experimentKeys.run(tenant, projectId, experimentId, runId),
    queryFn: ({ signal }) => getExperimentRun(projectId, experimentId, runId, signal),
  });

export const runMetricsQuery = (tenant: string, projectId: string, experimentId: string, runId: string) =>
  queryOptions({
    queryKey: experimentKeys.runMetrics(tenant, projectId, experimentId, runId),
    queryFn: ({ signal }) => getRunMetrics(projectId, experimentId, runId, signal),
  });

export const runParamsQuery = (tenant: string, projectId: string, experimentId: string, runId: string) =>
  queryOptions({
    queryKey: experimentKeys.runParams(tenant, projectId, experimentId, runId),
    queryFn: ({ signal }) => getRunParams(projectId, experimentId, runId, signal),
  });

/** URL de la console d'une expérience, d'un run, de la comparaison. */
export const experimentsHref = (tenant: string, projectId: string) =>
  `/${tenant}/projects/${enc(projectId)}/experiments`;
export const experimentHref = (tenant: string, projectId: string, experimentId: string) =>
  `${experimentsHref(tenant, projectId)}/${enc(experimentId)}`;
export const experimentRunHref = (tenant: string, projectId: string, experimentId: string, runId: string) =>
  `${experimentHref(tenant, projectId, experimentId)}/runs/${enc(runId)}`;
