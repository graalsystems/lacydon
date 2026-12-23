// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { ContractLogEntry } from '../shared/log-lines';

/**
 * Runtimes and versions (lot L5) — `runtime` tag: runtimes, versions and their dependencies,
 * builds and their log. TODO generated client: local typed calls as long as C7
 * has not regenerated `@graal/api`.
 *
 * Backend state:
 *   - RT-17: the seed is inconsistent (empty `runtime` table, ten orphan versions unrelated
 *     to the images): in live mode, the catalog is empty;
 *   - ADR 0097 (2026-10-27, debt 53 reopened): a TENANT administrator creates a runtime on a
 *     platform base (`base`, `project_id`), pinned versions (`dependencies`), and
 *     builds it (`PATCH …/builds?version_id=&infrastructure_id=`): PSA restricted Job, pip then
 *     `crane append`, image pinned by digest in the version (`image`). The catalog (`scope:
 *     platform`) is still written by the PLATFORM administrator and built by CI.
 */
export type ContractRuntime = {
  id?: string;
  name?: string;
  technical_name?: string;
  description?: string;
  icon?: string;
  icon_size?: string;
  status?: string;
  enabled?: boolean;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  dockerfile?: string;
  metadata?: Record<string, unknown>;
  /** ADR 0097: `platform` (catalog) or `tenant` (built by the organization). */
  scope?: string;
  base?: string;
  project_id?: string;
};

export type ContractRuntimeVersion = {
  id?: string;
  name?: string;
  technical_name?: string;
  description?: string;
  created?: string;
  updated?: string;
  metadata?: Record<string, unknown>;
  dependencies?: ContractDependency[];
  /** The built image, pinned by digest (read-only). */
  image?: string;
  build_id?: string;
};

export type ContractDependency = { id?: string; reference?: string; version?: string };

export type ContractBuild = {
  id?: string;
  initiator?: string;
  name?: string;
  description?: string;
  status?: string;
  created?: string;
  updated?: string;
  parameters?: string[];
  metadata?: Record<string, unknown>;
};

export type RuntimeInput = {
  name: string;
  technical_name: string;
  description?: string;
  base: string;
  project_id: string;
  labels?: Record<string, string>;
};

export type RuntimeVersionInput = {
  name: string;
  technical_name: string;
  description?: string;
  dependencies: { reference: string; version: string }[];
};

/** The final states of a build (those of a run): beyond them, no more re-reading. */
export const FINAL_BUILD_STATUSES = new Set([
  'complete',
  'completed',
  'succeeded',
  'failed',
  'error',
  'killed',
  'cancelled',
]);

/** The image published by a successful build (`metadata.results.image`), otherwise nothing. */
export function buildImage(build: ContractBuild | undefined): string | undefined {
  const results = build?.metadata?.['results'];
  if (results && typeof results === 'object' && 'image' in results) {
    const image = (results as Record<string, unknown>)['image'];
    return typeof image === 'string' && image ? image : undefined;
  }
  return undefined;
}

const enc = encodeURIComponent;
const runtimeUrl = (id: string) => `/runtimes/${enc(id)}`;

export const listRuntimes = (signal?: AbortSignal) =>
  apiFetch<ContractRuntime[]>({ url: '/runtimes', method: 'GET', signal });

export const getRuntime = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractRuntime>({ url: runtimeUrl(id), method: 'GET', signal });

export const createRuntime = (input: RuntimeInput) =>
  apiFetch<ContractRuntime>({ url: '/runtimes', method: 'POST', data: input, resource: 'runtime' });

export const deleteRuntime = (id: string) => apiFetch<void>({ url: runtimeUrl(id), method: 'DELETE' });

export const createRuntimeVersion = (id: string, input: RuntimeVersionInput) =>
  apiFetch<ContractRuntimeVersion>({
    url: `${runtimeUrl(id)}/versions`,
    method: 'POST',
    data: input,
    resource: 'runtimeversion',
  });

export const listRuntimeVersions = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractRuntimeVersion[]>({ url: `${runtimeUrl(id)}/versions`, method: 'GET', signal });

export const getRuntimeVersion = (id: string, versionId: string, signal?: AbortSignal) =>
  apiFetch<ContractRuntimeVersion>({
    url: `${runtimeUrl(id)}/versions/${enc(versionId)}`,
    method: 'GET',
    signal,
  });

export const listVersionDependencies = (id: string, versionId: string, signal?: AbortSignal) =>
  apiFetch<ContractDependency[]>({
    url: `${runtimeUrl(id)}/versions/${enc(versionId)}/dependencies`,
    method: 'GET',
    signal,
  });

export const listBuilds = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractBuild[]>({ url: `${runtimeUrl(id)}/builds`, method: 'GET', signal });

export const getBuild = (id: string, buildId: string, signal?: AbortSignal) =>
  apiFetch<ContractBuild>({ url: `${runtimeUrl(id)}/builds/${enc(buildId)}`, method: 'GET', signal });

/**
 * `buildRuntimeById`: a `PATCH` WITHOUT a body in the contract (triggers a build); the version and
 * the infrastructure are passed as query parameters (ADR 0097, addition to the contract).
 */
export const startBuild = (id: string, input: { versionId?: string | undefined; infrastructureId: string }) =>
  apiFetch<ContractBuild>({
    url: `${runtimeUrl(id)}/builds`,
    method: 'PATCH',
    params: { infrastructure_id: input.infrastructureId, version_id: input.versionId || undefined },
  });

export const getBuildLogs = (id: string, buildId: string, signal?: AbortSignal) =>
  apiFetch<ContractLogEntry[]>({
    url: `${runtimeUrl(id)}/builds/${enc(buildId)}/logs`,
    method: 'GET',
    signal,
  });

export const runtimeKeys = {
  runtimes: (tenant: string) => [tenant, 'runtimes'] as const,
  runtime: (tenant: string, id: string) => [tenant, 'runtime', id] as const,
  versions: (tenant: string, id: string) => [tenant, 'runtime', id, 'versions'] as const,
  version: (tenant: string, id: string, versionId: string) =>
    [tenant, 'runtime', id, 'version', versionId] as const,
  dependencies: (tenant: string, id: string, versionId: string) =>
    [tenant, 'runtime', id, 'version', versionId, 'dependencies'] as const,
  builds: (tenant: string, id: string) => [tenant, 'runtime', id, 'builds'] as const,
  build: (tenant: string, id: string, buildId: string) => [tenant, 'runtime', id, 'build', buildId] as const,
  buildLogs: (tenant: string, id: string, buildId: string) =>
    [tenant, 'runtime', id, 'build', buildId, 'logs'] as const,
};

export const runtimesQuery = (tenant: string) =>
  queryOptions({ queryKey: runtimeKeys.runtimes(tenant), queryFn: ({ signal }) => listRuntimes(signal) });

export const runtimeQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: runtimeKeys.runtime(tenant, id),
    queryFn: ({ signal }) => getRuntime(id, signal),
  });

export const runtimeVersionsQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: runtimeKeys.versions(tenant, id),
    queryFn: ({ signal }) => listRuntimeVersions(id, signal),
  });

export const runtimeVersionQuery = (tenant: string, id: string, versionId: string) =>
  queryOptions({
    queryKey: runtimeKeys.version(tenant, id, versionId),
    queryFn: ({ signal }) => getRuntimeVersion(id, versionId, signal),
  });

export const versionDependenciesQuery = (tenant: string, id: string, versionId: string) =>
  queryOptions({
    queryKey: runtimeKeys.dependencies(tenant, id, versionId),
    queryFn: ({ signal }) => listVersionDependencies(id, versionId, signal),
  });

export const buildsQuery = (tenant: string, id: string) =>
  queryOptions({ queryKey: runtimeKeys.builds(tenant, id), queryFn: ({ signal }) => listBuilds(id, signal) });

/** Re-read every 3 s as long as the build is not finished. */
export const buildQuery = (tenant: string, id: string, buildId: string) =>
  queryOptions({
    queryKey: runtimeKeys.build(tenant, id, buildId),
    queryFn: ({ signal }) => getBuild(id, buildId, signal),
    refetchInterval: (query) =>
      FINAL_BUILD_STATUSES.has(String(query.state.data?.status ?? '').toLowerCase()) ? false : 3000,
  });

export const buildLogsQuery = (tenant: string, id: string, buildId: string) =>
  queryOptions({
    queryKey: runtimeKeys.buildLogs(tenant, id, buildId),
    queryFn: ({ signal }) => getBuildLogs(id, buildId, signal),
  });
