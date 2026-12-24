// SPDX-License-Identifier: Apache-2.0
import { queryOptions } from '@tanstack/react-query';
import { apiFetch } from '@graal/api';

/**
 * Measures of a run (ADR 0111): `GET …/runs/{id}/measures`, `GET …/jobs/{id}/measures` (known names) and
 * `GET …/jobs/{id}/measures/{name}` (one point per run). The word "metrics" is taken by resource
 * metrics (cpu, memory); here it is "measures".
 */
export type RunMeasure = {
  name?: string;
  value?: number;
  unit?: string;
  dimensions?: Record<string, string>;
  at?: string;
};
export type RunMeasures = { run_id?: string; measures?: RunMeasure[] };
export type RunMeasurePoint = { run_id?: string; at?: string; value?: number };
export type RunMeasureSeries = { name?: string; unit?: string; points?: RunMeasurePoint[] };
export type RunMeasureName = { name?: string; unit?: string; last_at?: string; runs?: number };
export type RunMeasureNames = { names?: RunMeasureName[] };

const JSON_ACCEPT = { Accept: 'application/json' } as const;

export const getRunMeasures = (jobId: string, runId: string, signal?: AbortSignal) =>
  apiFetch<RunMeasures>({
    url: `/jobs/${encodeURIComponent(jobId)}/runs/${encodeURIComponent(runId)}/measures`,
    method: 'GET',
    headers: JSON_ACCEPT,
    signal,
  });

export const getJobMeasureNames = (jobId: string, signal?: AbortSignal) =>
  apiFetch<RunMeasureNames>({
    url: `/jobs/${encodeURIComponent(jobId)}/measures`,
    method: 'GET',
    headers: JSON_ACCEPT,
    signal,
  });

export const getJobMeasureSeries = (jobId: string, name: string, from?: string, signal?: AbortSignal) =>
  apiFetch<RunMeasureSeries>({
    url: `/jobs/${encodeURIComponent(jobId)}/measures/${encodeURIComponent(name)}`,
    method: 'GET',
    headers: JSON_ACCEPT,
    ...(from ? { params: { from } } : {}),
    signal,
  });

export const runMeasuresQuery = (tenant: string, jobId: string, runId: string) =>
  queryOptions({
    queryKey: ['tenant', tenant, 'jobs', jobId, 'runs', runId, 'measures'] as const,
    queryFn: ({ signal }) => getRunMeasures(jobId, runId, signal),
  });

export const jobMeasureNamesQuery = (tenant: string, jobId: string) =>
  queryOptions({
    queryKey: ['tenant', tenant, 'jobs', jobId, 'measures'] as const,
    queryFn: ({ signal }) => getJobMeasureNames(jobId, signal),
  });

export const jobMeasureSeriesQuery = (
  tenant: string,
  jobId: string,
  name: string | undefined,
  from?: string,
) =>
  queryOptions({
    queryKey: ['tenant', tenant, 'jobs', jobId, 'measures', name ?? '', from ?? ''] as const,
    queryFn: ({ signal }) => getJobMeasureSeries(jobId, name ?? '', from, signal),
    enabled: Boolean(name),
  });

/** The dimensions of a point, readable: `command=run, status=success` (sorted by key). */
export function dimensionsLabel(dimensions: Record<string, string> | undefined): string {
  const entries = Object.entries(dimensions ?? {}).sort(([a], [b]) => a.localeCompare(b));
  return entries.map(([key, value]) => `${key}=${value}`).join(', ');
}

/** Start of the 30-day window, rounded to the day: the query key does not change on each render. */
export function thirtyDaysAgo(now: Date): string {
  const day = new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate()));
  day.setUTCDate(day.getUTCDate() - 30);
  return day.toISOString();
}
