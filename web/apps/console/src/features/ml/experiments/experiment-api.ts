// SPDX-License-Identifier: Apache-2.0
import { apiFetch, toPage, type JsonPatchOperation, type NormalizedPage, type SpringPage } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Experiment tracking — `experiment` tag of `merged.yaml`, under a project
 * (`/projects/{projectId}/experiments/…`): `findExperiments`, `createExperiment`,
 * `findExperimentById`, `updateExperiment`, `deleteExperimentById`, `getExperimentById` (the
 * experiment's metrics), `findRunsForExperiment`, `findExperimentRunById`,
 * `deleteExperimentRunById`, `getExperimentRunMetrics`, `getExperimentRunParams`.
 *
 * TODO generated client: none of these operations is in the console client
 * (`src/api/contract.ts`), and `web/packages/api` is regenerated from `backend/protocol` by C7.
 * These local typed calls disappear in favor of the orval client once it is there.
 *
 * The console LOGS neither metric nor parameter (`LogExperimentRunMetrics`,
 * `LogExperimentRunParams`): that is the training job's work, through the MLflow client.
 * `POST …/params` answers 500 today anyway (review DM-07, workstream C14).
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
  /** Status MLflow : `RUNNING`, `SCHEDULED`, `FINISHED`, `FAILED`, `KILLED`. */
  status?: string;
  start?: string;
  end?: string;
  update?: string;
  artifact_uri?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
  /** The graal job run that produced this MLflow run (run token, ADR 0042 §2); absent otherwise. */
  job_id?: string;
  job_run_id?: string;
};

/** `RunMetric`: `timestamp` is an ISO date in the contract, milliseconds in the backend (`metrics.ts`). */
export type ContractRunMetric = { key?: string; value?: number; step?: number; timestamp?: string | number };

/** `RunParam`: `value` is a number in the contract, a string in the backend (`metrics.ts`). */
export type ContractRunParam = { key?: string; value?: string | number };

const enc = encodeURIComponent;
const experimentsUrl = (projectId: string) => `/projects/${enc(projectId)}/experiments`;
const experimentUrl = (projectId: string, experimentId: string) =>
  `${experimentsUrl(projectId)}/${enc(experimentId)}`;
const runUrl = (projectId: string, experimentId: string, runId: string) =>
  `${experimentUrl(projectId, experimentId)}/runs/${enc(runId)}`;

/** `GET /projects/{id}/experiments?page&size` — `ExperimentPage`: server pagination in the contract. */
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

/** Creation: the backend answers 201 (`ServerResponse.created`), the contract declares 200. */
export const createExperiment = (projectId: string, input: ContractExperiment) =>
  apiFetch<ContractExperiment>({
    url: experimentsUrl(projectId),
    method: 'POST',
    data: input,
    resource: 'experiment',
  });

/** Editing as RFC 6902 JSON Patch — never a full PUT (rule 5 of `web/CLAUDE.md`). */
export const patchExperiment = (projectId: string, experimentId: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractExperiment>({
    url: experimentUrl(projectId, experimentId),
    method: 'PATCH',
    data: operations,
  });

/** Deletion: 202 without a body. */
export const deleteExperiment = (projectId: string, experimentId: string) =>
  apiFetch<void>({ url: experimentUrl(projectId, experimentId), method: 'DELETE' });

/**
 * `GET …/experiments/{id}/metrics` (`getExperimentById` in the contract, misleading name): the points of
 * ALL the experiment's runs. The contract does not say which run a point comes from (the backend emits
 * a `runId` that `RunMetric` does not declare): the screen only draws the tracked metrics from it.
 */
export const getExperimentMetrics = (projectId: string, experimentId: string, signal?: AbortSignal) =>
  apiFetch<ContractRunMetric[]>({
    url: `${experimentUrl(projectId, experimentId)}/metrics`,
    method: 'GET',
    signal,
  });

/**
 * `GET …/runs` — `ExperimentRunPage`. The contract does not declare `page`/`size` on this operation;
 * the backend reads them (`PageUtils.getPageable`, `ExperimentHandler#findRunsForExperiment`): without them,
 * it would serve its default page, and the comparison would not see all the runs.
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

// --- queries -----------------------------------------------------------------

export const EXPERIMENTS_PAGE_SIZE = 20;
/** The runs of an experiment are read in one block: the comparison must be able to offer them all. */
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

/** Console URL of an experiment, of a run, of the comparison. */
export const experimentsHref = (tenant: string, projectId: string) =>
  `/${tenant}/projects/${enc(projectId)}/experiments`;
export const experimentHref = (tenant: string, projectId: string, experimentId: string) =>
  `${experimentsHref(tenant, projectId)}/${enc(experimentId)}`;
export const experimentRunHref = (tenant: string, projectId: string, experimentId: string, runId: string) =>
  `${experimentHref(tenant, projectId, experimentId)}/runs/${enc(runId)}`;
