// SPDX-License-Identifier: Apache-2.0
import { apiFetch, toPage, type JsonPatchOperation, type NormalizedPage, type SpringPage } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Bridges (lot L5) — `bridge` tag. TODO generated client: local typed calls as long as C7 has not
 * regenerated `@graal/api`.
 *
 * The only type offered is `yarn`: graal's YARN bridge (ADR 0054). An UNMODIFIED Hadoop 3.x or
 * Spark client submits to graal as to a ResourceManager; each application becomes a run
 * of the job `yarn-<bridge>` of the project the bridge names, under the identity it names. The bridge is described
 * by its `metadata` (`BridgeManager#checkYarnBridge` refuses with 400 `INVALID_DEFINITION` a
 * `yarn` bridge without `identity_id`, `project_id`, `infrastructure_id` and `bucket`); `GET /bridges/{id}`
 * returns in `configuration` the client files (`core-site.xml`, `yarn-site.xml`,
 * `mapred-site.xml`) and, to whoever can modify the bridge AND use its identity,
 * `graal-yarn.tokens` (Hadoop token file, in base64). The `yarn-bridge` component is only
 * reachable if the platform deployed it (`yarnBridge.enabled` of the chart); the console knows nothing
 * about it, and therefore does not promise that a client will succeed.
 */
export const BRIDGE_TYPES = ['yarn'] as const;
export type BridgeType = (typeof BRIDGE_TYPES)[number];

export type ContractBridge = {
  id?: string;
  type?: string;
  description?: string;
  owner?: string;
  created?: string;
  updated?: string;
  configuration?: Record<string, string>;
  metadata?: Record<string, unknown>;
  locked?: boolean;
};

/** Metadata of a `yarn` bridge (`YarnBridgeMetadata`, `YarnApplications`, `YarnClientConfig`). */
export const YARN_METADATA = {
  project: 'project_id',
  identity: 'identity_id',
  infrastructure: 'infrastructure_id',
  bucket: 'bucket',
  mode: 'mode',
  instanceType: 'instance_type',
  s3Endpoint: 's3_endpoint',
} as const;

export type BridgeInput = { type: BridgeType; description?: string; metadata: Record<string, string> };

const enc = encodeURIComponent;
export const BRIDGES_PAGE_SIZE = 20;

export const listBridges = (params: { page: number; size: number }, signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractBridge>>({ url: '/bridges', method: 'GET', params, signal }).then(
    (payload): NormalizedPage<ContractBridge> => toPage(payload),
  );

export const getBridge = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractBridge>({ url: `/bridges/${enc(id)}`, method: 'GET', signal });

export const createBridge = (input: BridgeInput) =>
  apiFetch<ContractBridge>({ url: '/bridges', method: 'POST', data: input, resource: 'bridge' });

/** `PATCH /bridges/{id}` (`updateBridge`, in the contract since 2026-10-03): JSON Patch, `/bridge/edit`. */
export const patchBridge = (id: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractBridge>({ url: `/bridges/${enc(id)}`, method: 'PATCH', data: operations });

export const deleteBridge = (id: string) => apiFetch<void>({ url: `/bridges/${enc(id)}`, method: 'DELETE' });

export const bridgeKeys = {
  bridges: (tenant: string, page: number) => [tenant, 'bridges', page] as const,
  all: (tenant: string) => [tenant, 'bridges'] as const,
  bridge: (tenant: string, id: string) => [tenant, 'bridge', id] as const,
};

export const bridgesQuery = (tenant: string, page: number) =>
  queryOptions({
    queryKey: bridgeKeys.bridges(tenant, page),
    queryFn: ({ signal }) => listBridges({ page, size: BRIDGES_PAGE_SIZE }, signal),
    placeholderData: keepPreviousData,
  });

export const bridgeQuery = (tenant: string, id: string) =>
  queryOptions({ queryKey: bridgeKeys.bridge(tenant, id), queryFn: ({ signal }) => getBridge(id, signal) });
