// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { ContractLogEntry } from '../shared/log-lines';

/**
 * Runtimes et versions (lot L5) — tag `runtime` : runtimes, versions et leurs dépendances,
 * constructions (builds) et leur journal. TODO client généré : appels typés locaux tant que C7
 * n'a pas régénéré `@graal/api`.
 *
 * État du backend :
 *   - RT-17 : la graine est incohérente (table `runtime` vide, dix versions orphelines sans rapport
 *     avec les images) : en live, le catalogue est vide ;
 *   - ADR 0097 (2026-10-27, dette 53 rouverte) : un administrateur du LOCATAIRE crée un runtime sur une
 *     base de la plateforme (`base`, `project_id`), des versions épinglées (`dependencies`), et le
 *     construit (`PATCH …/builds?version_id=&infrastructure_id=`) : Job PSA restricted, pip puis
 *     `crane append`, image épinglée par digest dans la version (`image`). Le catalogue (`scope:
 *     platform`) reste écrit par l'administrateur de la PLATEFORME et construit par la CI.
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
  /** ADR 0097 : `platform` (catalogue) ou `tenant` (construit par l'organisation). */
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
  /** L'image construite, épinglée par digest (lecture seule). */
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

/** Les états finaux d'une construction (ceux d'un run) : au-delà, plus de relecture. */
export const FINAL_BUILD_STATUSES = new Set([
  'complete',
  'completed',
  'succeeded',
  'failed',
  'error',
  'killed',
  'cancelled',
]);

/** L'image publiée par une construction réussie (`metadata.results.image`), sinon rien. */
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
 * `buildRuntimeById` : un `PATCH` SANS corps au contrat (déclenche une construction) ; la version et
 * l'infrastructure passent en paramètres de requête (ADR 0097, ajout au contrat).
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

/** Relue toutes les 3 s tant que la construction n'est pas finie. */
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
