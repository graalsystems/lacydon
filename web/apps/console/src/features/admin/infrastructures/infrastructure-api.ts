// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import { queryKeys } from '@/api/queries';
import { instanceTypeResources } from '@/lib/instance-type-format';
import type { ContractTargetInfo } from '../quotas/quotas-api';

/**
 * Infrastructures and instance types (lot L5) — `infrastructure` and `instance-type` tags.
 * TODO generated client: local typed calls as long as C7 has not regenerated `@graal/api`.
 *
 * **Kubeconfig (2026-10-24, contract 89a4417c).** The RT-02 review had closed the field: graal-api
 * loaded `target.kubeconfig` as is (exec-plugins, `file:`, `http:`). The server now filters it
 * (`KubeconfigPolicy`, 400 `INVALID_KUBECONFIG`), only lets a tenant admin target
 * a public or allowed apiserver (`KUBECONFIG_SERVER_NOT_ALLOWED`), and replays the check
 * of permissions in the namespace on every write of the target (`KUBECONFIG_INSUFFICIENT_RIGHTS`). So the
 * console sends a kubeconfig, but never reads it back: the server does not return it on read,
 * and it is neither logged nor kept in the mutation cache (`EphemeralMutations`).
 */
export type ContractInstanceTypeFull = {
  id?: string;
  generation?: number;
  family?: string;
  cpus?: number;
  memory?: string;
  storage?: string;
  gpus?: number;
  gpu_memory?: string;
};

export type ContractInfrastructureTarget = {
  type?: string;
  subtype?: string;
  /** `kubeconfig` | `in-cluster` | `frompod`. */
  mode?: string;
  context?: string;
  /** DNS-1123 label; absent = execution namespace of the platform. */
  namespace?: string;
  metadata?: Record<string, unknown>;
};

/** Connection modes the console can create. `frompod` stays readable, never offered. */
export const CONNECTION_MODES = ['in-cluster', 'kubeconfig'] as const;
export type ConnectionMode = (typeof CONNECTION_MODES)[number];

/** Target written by the console. `kubeconfig`: inline YAML or `base64:…`, never read back. */
export type InfrastructureTargetInput = {
  type: 'kubernetes';
  mode: string;
  kubeconfig?: string;
  context?: string;
  namespace?: string;
};

/** `InfrastructureRightCheck`: a permission asked of the apiserver (`SelfSubjectAccessReview`). */
export type ContractRightCheck = {
  verb?: string;
  resource?: string;
  group?: string;
  allowed?: boolean;
  required?: boolean;
  name?: string;
  reason?: string;
};

/** `InfrastructureCheck` : `POST /infrastructures/{id}/check`. */
export type ContractInfrastructureCheck = {
  namespace?: string;
  server?: string;
  checks?: ContractRightCheck[];
  ready?: boolean;
};

export type ContractInfrastructureFull = {
  id?: string;
  name?: string;
  type?: string;
  description?: string;
  latitude?: string;
  longitude?: string;
  location?: string;
  country?: string;
  created?: string;
  updated?: string;
  target?: ContractInfrastructureTarget;
  allowed_instance_types?: string[];
  metadata?: Record<string, unknown>;
  locked?: boolean;
  /**
   * Set by the server, read-only (security review, after 89a4417c): `false` as soon as a tenant admin
   * sets a kubeconfig, a namespace or a context. graal then hands no secret to
   * the target and refuses workspaces, endpoints, streams and warehouses on it (explicit 400s). Absent =
   * earlier server, nothing to report.
   */
  trusted?: boolean;
};

/** `Services`: what the cluster of an infrastructure can run. */
export type ContractServices = {
  logging?: boolean;
  workflow?: boolean;
  nvidia?: boolean;
  scheduler?: boolean;
  runtimes?: Record<string, unknown>;
};

export type InfrastructureInput = {
  name: string;
  type: 'kubernetes';
  description?: string;
  location?: string;
  country?: string;
  allowed_instance_types: string[];
  target: InfrastructureTargetInput;
};

const enc = encodeURIComponent;

export const listInfrastructuresFull = (signal?: AbortSignal) =>
  apiFetch<ContractInfrastructureFull[]>({ url: '/infrastructures', method: 'GET', signal });

export const getInfrastructure = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractInfrastructureFull>({ url: `/infrastructures/${enc(id)}`, method: 'GET', signal });

export const createInfrastructure = (input: InfrastructureInput) =>
  apiFetch<ContractInfrastructureFull>({
    url: '/infrastructures',
    method: 'POST',
    data: input,
    resource: 'infrastructure',
  });

export const patchInfrastructure = (id: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractInfrastructureFull>({
    url: `/infrastructures/${enc(id)}`,
    method: 'PATCH',
    data: operations,
  });

/**
 * Checks the permissions of the kubeconfig in the effective namespace. Response in `application/json` per the
 * contract (no `vnd` media type); errors, however, come out as `vnd…error+json`.
 */
export const checkInfrastructure = (id: string) =>
  apiFetch<ContractInfrastructureCheck>({
    url: `/infrastructures/${enc(id)}/check`,
    method: 'POST',
    headers: { Accept: 'application/json, application/*+json' },
  });

export const deleteInfrastructure = (id: string) =>
  apiFetch<void>({ url: `/infrastructures/${enc(id)}`, method: 'DELETE' });

export const getInfrastructureCapacity = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractTargetInfo>({ url: `/infrastructures/${enc(id)}/capacity`, method: 'GET', signal });

export const getInfrastructureServices = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractServices>({ url: `/infrastructures/${enc(id)}/services`, method: 'GET', signal });

/** Returned as `application/json` per the contract (not as a `vnd` media type): the client's `Accept` covers it. */
export const getInfrastructurePublicIps = (id: string, signal?: AbortSignal) =>
  apiFetch<string[]>({
    url: `/infrastructures/${enc(id)}/public-ips`,
    method: 'GET',
    headers: { Accept: 'application/json' },
    signal,
  });

export const listInstanceTypesFull = (signal?: AbortSignal) =>
  apiFetch<ContractInstanceTypeFull[]>({ url: '/instance-types', method: 'GET', signal });

export const getInstanceType = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractInstanceTypeFull>({ url: `/instance-types/${enc(id)}`, method: 'GET', signal });

export const infrastructureKeys = {
  /** Same key as the list read at the launch of a run (`queryKeys.infrastructures`): a creation invalidates it. */
  list: (tenant: string) => queryKeys.infrastructures(tenant),
  detail: (tenant: string, id: string) => [tenant, 'infrastructure', id] as const,
  capacity: (tenant: string, id: string) => [tenant, 'infrastructure', id, 'capacity'] as const,
  services: (tenant: string, id: string) => [tenant, 'infrastructure', id, 'services'] as const,
  publicIps: (tenant: string, id: string) => [tenant, 'infrastructure', id, 'public-ips'] as const,
  instanceTypes: (tenant: string) => [tenant, 'instance-types', 'full'] as const,
  instanceType: (tenant: string, id: string) => [tenant, 'instance-type', id] as const,
};

export const infrastructuresFullQuery = (tenant: string) =>
  queryOptions({
    queryKey: [...infrastructureKeys.list(tenant), 'full'] as const,
    queryFn: ({ signal }) => listInfrastructuresFull(signal),
  });

export const infrastructureQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: infrastructureKeys.detail(tenant, id),
    queryFn: ({ signal }) => getInfrastructure(id, signal),
  });

export const infrastructureCapacityQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: infrastructureKeys.capacity(tenant, id),
    queryFn: ({ signal }) => getInfrastructureCapacity(id, signal),
  });

export const infrastructureServicesQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: infrastructureKeys.services(tenant, id),
    queryFn: ({ signal }) => getInfrastructureServices(id, signal),
  });

export const infrastructurePublicIpsQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: infrastructureKeys.publicIps(tenant, id),
    queryFn: ({ signal }) => getInfrastructurePublicIps(id, signal),
  });

export const instanceTypesFullQuery = (tenant: string) =>
  queryOptions({
    queryKey: infrastructureKeys.instanceTypes(tenant),
    queryFn: ({ signal }) => listInstanceTypesFull(signal),
    staleTime: 5 * 60_000,
  });

export const instanceTypeQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: infrastructureKeys.instanceType(tenant, id),
    queryFn: ({ signal }) => getInstanceType(id, signal),
  });

/**
 * Short label of an instance type: "4 vCPU · 8 Go", GPU included. Memory arrives in BYTES from the server
 * ("8589934592B"): the shared formatter makes it readable.
 */
export function instanceTypeSummary(type: ContractInstanceTypeFull | undefined, locale?: string): string {
  return instanceTypeResources(type, locale);
}
