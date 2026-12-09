// SPDX-License-Identifier: Apache-2.0
import { apiFetch, toPage, type JsonPatchOperation, type NormalizedPage, type SpringPage } from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';

/**
 * Bridges (lot L5) — tag `bridge`. TODO client généré : appels typés locaux tant que C7 n'a pas
 * régénéré `@graal/api`.
 *
 * Le seul type proposé est `yarn` : le pont YARN de graal (ADR 0054). Un client Hadoop 3.x ou
 * Spark NON modifié soumet à graal comme à un ResourceManager ; chaque application devient un run
 * du job `yarn-<pont>` du projet que nomme le pont, sous l'identité qu'il nomme. Le pont se décrit
 * par ses `metadata` (`BridgeManager#checkYarnBridge` refuse en 400 `INVALID_DEFINITION` un pont
 * `yarn` sans `identity_id`, `project_id`, `infrastructure_id` et `bucket`) ; `GET /bridges/{id}`
 * rend dans `configuration` les fichiers du client (`core-site.xml`, `yarn-site.xml`,
 * `mapred-site.xml`) et, pour qui peut modifier le pont ET utiliser son identité,
 * `graal-yarn.tokens` (fichier de jetons Hadoop, en base64). Le composant `yarn-bridge` n'est
 * joignable que si la plateforme l'a déployé (`yarnBridge.enabled` du chart) ; la console n'en sait
 * rien, et ne promet donc pas qu'un client aboutira.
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

/** Métadonnées d'un pont `yarn` (`YarnBridgeMetadata`, `YarnApplications`, `YarnClientConfig`). */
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

/** `PATCH /bridges/{id}` (`updateBridge`, au contrat depuis le 2026-10-03) : JSON Patch, `/bridge/edit`. */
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
