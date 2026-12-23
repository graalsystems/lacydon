// SPDX-License-Identifier: Apache-2.0
import { apiFetch, ApiError } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Lineage, quality and catalog search (lot L07) — tags `lineage` and `table` of `merged.yaml`:
 * `findLineageDatasets`, `findLineageGraph`, `findRunLineage`, `findRunQuality` (the catalog
 * search, `searchCatalogTables`, has lived in `catalog/catalog-api.ts` since its facets).
 * Reads only, with no `Accept` predicate in the backend (`LineageRestApiConfig`): `application/*+json`.
 *
 * Lineage is read under `/catalog/read` on the tenant; the events and quality of a run,
 * under the permission to read that run.
 */
export const QUALITY_STATUSES = ['passed', 'warning', 'failed', 'unknown'] as const;
export type QualityStatus = (typeof QUALITY_STATUSES)[number];
export const asQualityStatus = (value: unknown): QualityStatus | undefined =>
  QUALITY_STATUSES.find((status) => status === (typeof value === 'string' ? value.toLowerCase() : ''));

export type LineageDataset = {
  namespace?: string;
  name?: string;
  fields?: { name?: string; type?: string }[];
  last_run_id?: string;
  last_job_id?: string;
  last_project_id?: string;
  quality_status?: string;
  last_seen?: string;
};

export type LineageNode = {
  id?: string;
  kind?: 'dataset' | 'job';
  namespace?: string;
  name?: string;
  project_id?: string;
  quality_status?: string;
};
export type LineageEdge = { from?: string; to?: string };
export type ColumnLineage = {
  from_dataset?: string;
  from_field?: string;
  to_dataset?: string;
  to_field?: string;
  transformation?: string;
};
export type LineageGraph = { nodes?: LineageNode[]; edges?: LineageEdge[]; columns?: ColumnLineage[] };

export type QualityCheck = {
  task_id?: string;
  check?: string;
  column?: string;
  columns?: string[];
  severity?: string;
  status?: string;
  observed?: unknown;
  expected?: unknown;
  message?: string;
};
export type RunQuality = {
  run_id?: string;
  job_id?: string;
  project_id?: string;
  status?: string;
  report?: { checks?: QualityCheck[]; [key: string]: unknown };
  created?: string;
};

/** An OpenLineage RunEvent, reduced to what the screen reads. */
export type RunEvent = {
  eventType?: string;
  eventTime?: string;
  job?: { namespace?: string; name?: string };
  inputs?: OpenLineageDataset[];
  outputs?: OpenLineageDataset[];
  [key: string]: unknown;
};
export type OpenLineageDataset = {
  namespace?: string;
  name?: string;
  facets?: { schema?: { fields?: { name?: string; type?: string }[] } } & Record<string, unknown>;
};

export const DEFAULT_DEPTH = 2;
export const MAX_DEPTH = 5;
export const LINEAGE_LIMIT = 200;

export const listLineageDatasets = (search: string, signal?: AbortSignal) =>
  apiFetch<LineageDataset[]>({
    url: '/lineage/datasets',
    method: 'GET',
    params: { ...(search ? { search } : {}), limit: LINEAGE_LIMIT },
    signal,
  });

export const getLineageGraph = (namespace: string, name: string, depth: number, signal?: AbortSignal) =>
  apiFetch<LineageGraph>({
    url: '/lineage/graph',
    method: 'GET',
    params: { namespace, name, depth },
    signal,
  });

const runUrl = (jobId: string, runId: string) =>
  `/jobs/${encodeURIComponent(jobId)}/runs/${encodeURIComponent(runId)}`;

export const getRunLineage = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<RunEvent[]>({ url: `${runUrl(jobId, runId)}/lineage`, method: 'GET', signal });

/**
 * `GET …/quality`: a run without a report answers 404 (`RUN_NOT_FOUND`, `LineageHandler#findRunQuality`).
 * It is not an outage: `null`, which the tab displays as "no report".
 */
export const getRunQuality = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<RunQuality>({ url: `${runUrl(jobId, runId)}/quality`, method: 'GET', signal }).catch(
    (error: unknown) => {
      if (error instanceof ApiError && error.status === 404) return null;
      throw error;
    },
  );

// --- queries -----------------------------------------------------------------

export const lineageKeys = {
  datasets: (tenant: string, search: string) => [tenant, 'lineage', 'datasets', search] as const,
  graph: (tenant: string, namespace: string, name: string, depth: number) =>
    [tenant, 'lineage', 'graph', namespace, name, depth] as const,
  runLineage: (tenant: string, jobId: string, runId: string) =>
    [tenant, 'run', jobId, runId, 'lineage'] as const,
  runQuality: (tenant: string, jobId: string, runId: string) =>
    [tenant, 'run', jobId, runId, 'quality'] as const,
};

export const lineageDatasetsQuery = (tenant: string, search: string) =>
  queryOptions({
    queryKey: lineageKeys.datasets(tenant, search),
    queryFn: ({ signal }) => listLineageDatasets(search, signal),
    placeholderData: keepPreviousData,
  });

export const lineageGraphQuery = (tenant: string, namespace: string, name: string, depth: number) =>
  queryOptions({
    queryKey: lineageKeys.graph(tenant, namespace, name, depth),
    queryFn: ({ signal }) => getLineageGraph(namespace, name, depth, signal),
    placeholderData: keepPreviousData,
  });

export const runLineageQuery = (tenant: string, jobId: string, runId: string) =>
  queryOptions({
    queryKey: lineageKeys.runLineage(tenant, jobId, runId),
    queryFn: ({ signal }) => getRunLineage(jobId, runId, signal),
  });

export const runQualityQuery = (tenant: string, jobId: string, runId: string) =>
  queryOptions({
    queryKey: lineageKeys.runQuality(tenant, jobId, runId),
    queryFn: ({ signal }) => getRunQuality(jobId, runId, signal),
  });

/** Addresses of the lineage screens (tenant level). */
export const lineageHref = {
  datasets: (tenant: string) => `/${tenant}/lineage`,
};
