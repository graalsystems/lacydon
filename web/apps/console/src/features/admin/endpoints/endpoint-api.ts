// SPDX-License-Identifier: Apache-2.0
import {
  apiFetch,
  fetchAllPages,
  toPage,
  type JsonPatchOperation,
  type NormalizedPage,
  type SpringPage,
} from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';
import type { ContractLogEntry } from '../shared/log-lines';

/**
 * Serving endpoints (F7.4, ADR 0063) — `endpoint` tag, under a project (`/projects/{id}/endpoints`).
 *
 * An endpoint serves ONE version of the model registry (`model_id` = `<project>.<name>`, `model_version`)
 * with `replicas` replicas (0 = stopped): graal-api creates a Deployment and a Service in `graal-run`
 * (MLServer behind an Envoy guard) and relays the calls (`proxy/infer`, `proxy/metadata`); the pod
 * is never exposed. The model, its version, the type and the instance type do not change after
 * creation (400): the endpoint is recreated.
 */
export const ENDPOINT_TYPES = [
  'mlflow',
  'sklearn',
  'xgboost',
  'lightgbm',
  'tfserving',
  'torchserve',
] as const;
/** Bounds of `replicas` (`EndpointManager.MAX_REPLICAS`). */
export const MAX_REPLICAS = 10;
export type EndpointType = (typeof ENDPOINT_TYPES)[number];

export type ContractEndpoint = {
  id?: string;
  name?: string;
  description?: string;
  version?: string;
  type?: string;
  model_id?: string;
  model_version?: string;
  replicas?: number;
  uri?: { type?: string; path?: string };
  instance_type?: string;
  owner?: string;
  infrastructure_id?: string;
  device_id?: string;
  public_url?: string;
  status?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
};

export type EndpointInput = {
  name: string;
  type: EndpointType;
  description?: string;
  model_id: string;
  model_version: string;
  replicas: number;
  instance_type: string;
  infrastructure_id: string;
  labels?: Record<string, string>;
};

const enc = encodeURIComponent;
const endpointsUrl = (projectId: string) => `/projects/${enc(projectId)}/endpoints`;
const endpointUrl = (projectId: string, id: string) => `${endpointsUrl(projectId)}/${enc(id)}`;
export const ENDPOINTS_PAGE_SIZE = 20;

export const listEndpoints = (
  projectId: string,
  params: { page: number; size: number },
  signal?: AbortSignal,
) =>
  apiFetch<SpringPage<ContractEndpoint>>({
    url: endpointsUrl(projectId),
    method: 'GET',
    params,
    signal,
  }).then((payload): NormalizedPage<ContractEndpoint> => toPage(payload));

export const getEndpoint = (projectId: string, id: string, signal?: AbortSignal) =>
  apiFetch<ContractEndpoint>({ url: endpointUrl(projectId, id), method: 'GET', signal });

export const createEndpoint = (projectId: string, input: EndpointInput) =>
  apiFetch<ContractEndpoint>({
    url: endpointsUrl(projectId),
    method: 'POST',
    data: input,
    resource: 'endpoint',
  });

export const patchEndpoint = (projectId: string, id: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractEndpoint>({ url: endpointUrl(projectId, id), method: 'PATCH', data: operations });

export const deleteEndpoint = (projectId: string, id: string) =>
  apiFetch<void>({ url: endpointUrl(projectId, id), method: 'DELETE' });

export const getEndpointLogs = (projectId: string, id: string, signal?: AbortSignal) =>
  apiFetch<ContractLogEntry[]>({ url: `${endpointUrl(projectId, id)}/logs`, method: 'GET', signal });

/**
 * `POST …/proxy/infer` — JSON body (an object), relayed to the model server by graal-api: the
 * MLflow form (`dataframe_split`, `dataframe_records`, `instances`, `inputs`) to `/invocations`,
 * V2 protocol tensors to `/v2/models/model/infer`. The response is that of the server, as is.
 */
export const inferEndpoint = (projectId: string, id: string, payload: unknown) =>
  apiFetch<unknown>({
    url: `${endpointUrl(projectId, id)}/proxy/infer`,
    method: 'POST',
    data: payload,
    headers: { Accept: 'application/json' },
  });

/** `GET …/proxy/metadata` — the metadata of the served model (V2 protocol: name, platform, inputs). */
export const endpointMetadata = (projectId: string, id: string, signal?: AbortSignal) =>
  apiFetch<Record<string, unknown>>({
    url: `${endpointUrl(projectId, id)}/proxy/metadata`,
    method: 'GET',
    headers: { Accept: 'application/json' },
    signal,
  });

export const endpointKeys = {
  all: (tenant: string, projectId: string) => [tenant, 'project', projectId, 'endpoints'] as const,
  list: (tenant: string, projectId: string, page: number) =>
    [tenant, 'project', projectId, 'endpoints', page] as const,
  every: (tenant: string, projectId: string) => [tenant, 'project', projectId, 'endpoints', 'every'] as const,
  endpoint: (tenant: string, projectId: string, id: string) =>
    [tenant, 'project', projectId, 'endpoint', id] as const,
  logs: (tenant: string, projectId: string, id: string) =>
    [tenant, 'project', projectId, 'endpoint', id, 'logs'] as const,
};

export const endpointsQuery = (tenant: string, projectId: string, page: number) =>
  queryOptions({
    queryKey: endpointKeys.list(tenant, projectId, page),
    queryFn: ({ signal }) => listEndpoints(projectId, { page, size: ENDPOINTS_PAGE_SIZE }, signal),
    placeholderData: keepPreviousData,
  });

/** All the pages, for a field that offers the endpoints. */
export const everyEndpointQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: endpointKeys.every(tenant, projectId),
    queryFn: ({ signal }) =>
      fetchAllPages((page) =>
        apiFetch<SpringPage<ContractEndpoint>>({
          url: endpointsUrl(projectId),
          method: 'GET',
          params: { page, size: 100 },
          signal,
        }),
      ),
  });

export const endpointQuery = (tenant: string, projectId: string, id: string) =>
  queryOptions({
    queryKey: endpointKeys.endpoint(tenant, projectId, id),
    queryFn: ({ signal }) => getEndpoint(projectId, id, signal),
  });

export const endpointLogsQuery = (tenant: string, projectId: string, id: string) =>
  queryOptions({
    queryKey: endpointKeys.logs(tenant, projectId, id),
    queryFn: ({ signal }) => getEndpointLogs(projectId, id, signal),
  });
