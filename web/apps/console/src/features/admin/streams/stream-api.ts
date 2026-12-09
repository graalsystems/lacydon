// SPDX-License-Identifier: Apache-2.0
import {
  apiFetch,
  fetchAllPages,
  type JsonPatchOperation,
  type NormalizedPage,
  type SpringPage,
} from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Streams — tag `stream`. Le schéma `Stream` du contrat décrit, depuis le 2026-10-19, ce que
 * `StreamManager` accepte et rend : `type` (`managed` | `external`), `options` discriminées par
 * moteur (`kafka` | `pulsar`), `infrastructure_id`, et en lecture `version`, `status` (lu sur le pod)
 * et `public_url` (l'adresse d'amorçage du Service, dans `graal-run`).
 *
 * Un flux GÉRÉ est un nœud Kafka KRaft ou un Pulsar standalone que graal déploie
 * (`KubernetesStreamSchedulerAdapter`) : un seul nœud, données éphémères. Un flux EXTERNE est déclaré
 * (identifiant et mot de passe facultatifs, scellés dans le coffre du locataire).
 *
 * `scope`, hérité du contrat legacy, n'est lu par aucune classe du backend (`Stream.java` n'a pas ce
 * champ) : la console ne le propose plus.
 */
export const STREAM_ENGINES = ['kafka', 'pulsar', 'external'] as const;
export type StreamEngine = (typeof STREAM_ENGINES)[number];
export const MANAGED_ENGINES = ['kafka', 'pulsar'] as const;
export type ManagedEngine = (typeof MANAGED_ENGINES)[number];

/** États d'un flux géré, lus sur son pod (`KubernetesStreamSchedulerAdapter#findStatus`). */
export const STREAM_STATUSES = ['starting', 'running', 'stopped', 'failed', 'unknown'] as const;
export type StreamStatus = (typeof STREAM_STATUSES)[number];

export type StreamOptions = {
  type: ManagedEngine;
  instance_type?: string;
  broker_instance_type?: string;
  number_brokers?: number;
  conf?: Record<string, string>;
  env?: Record<string, string>;
};

export type ContractStream = {
  id?: string;
  name?: string;
  description?: string;
  scope?: string;
  type?: 'managed' | 'external';
  options?: StreamOptions;
  infrastructure_id?: string;
  version?: string;
  status?: string;
  public_url?: string;
  owner?: string;
  identity_id?: string;
  username?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  /** ADR 0108 : la connexion que graal a créée pour ce flux GÉRÉ dans son projet (lecture seule). */
  connection_id?: string;
};

/** `identity_id` : obligatoire pour TOUT flux (colonne NOT NULL ; 400 `MISSING_PARAMETER` sinon). */
export type StreamInput =
  | {
      name: string;
      identity_id: string;
      description?: string;
      labels?: Record<string, string>;
      type: 'managed';
      infrastructure_id: string;
      options: StreamOptions;
    }
  | {
      name: string;
      identity_id: string;
      description?: string;
      labels?: Record<string, string>;
      type: 'external';
      username?: string;
      password?: string;
    };

/** Le moteur d'un flux tel que la console le montre : `kafka`, `pulsar`, ou `external`. */
export function engineOf(stream: ContractStream): StreamEngine | undefined {
  if (stream.type === 'external') return 'external';
  const engine = stream.options?.type;
  return MANAGED_ENGINES.find((known) => known === engine);
}

export const statusOf = (stream: ContractStream): StreamStatus | undefined =>
  STREAM_STATUSES.find((status) => status === stream.status);

const enc = encodeURIComponent;

/** Taille des pages lues par la liste des flux (le serveur rend 20 par défaut). */
export const STREAMS_PAGE_SIZE = 100;

/**
 * `GET /streams` rend une PAGE (`StreamHandler#findStreams` → `Mono<Page<Stream>>`). `merged.yaml` déclarait un
 * tableau nu, sans `page` ni `size`, et l'écran tombait en prod (2026-10-30) ; depuis, le contrat déclare
 * `StreamPage` et ses paramètres. L'écran cherche et trie côté client : il lit TOUTES les pages
 * (`fetchAllPages`, 100 flux par page), pas seulement les 20 premiers flux. `toPage` accepte encore un tableau nu.
 */
export const listStreams = (signal?: AbortSignal): Promise<NormalizedPage<ContractStream>> =>
  fetchAllPages((page) =>
    apiFetch<SpringPage<ContractStream> | ContractStream[]>({
      url: '/streams',
      method: 'GET',
      params: { page, size: STREAMS_PAGE_SIZE },
      signal,
    }),
  );

export const getStream = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractStream>({ url: `/streams/${enc(id)}`, method: 'GET', signal });

export const createStream = (input: StreamInput) =>
  apiFetch<ContractStream>({ url: '/streams', method: 'POST', data: input, resource: 'stream' });

export const patchStream = (id: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractStream>({ url: `/streams/${enc(id)}`, method: 'PATCH', data: operations });

export const deleteStream = (id: string) => apiFetch<void>({ url: `/streams/${enc(id)}`, method: 'DELETE' });

export const streamKeys = {
  streams: (tenant: string) => [tenant, 'streams'] as const,
  stream: (tenant: string, id: string) => [tenant, 'stream', id] as const,
};

export const streamsQuery = (tenant: string) =>
  queryOptions({ queryKey: streamKeys.streams(tenant), queryFn: ({ signal }) => listStreams(signal) });

// --- explorateur (POST /streams/{id}/inspect, lecture seule) ------------------------------

/** Messages lus par sujet : le serveur plafonne à 100 (défaut 20). */
export const STREAM_MESSAGES_LIMIT = 20;

export type StreamTopic = { name?: string; partitions?: number };
export type StreamPartition = {
  partition?: number;
  begin_offset?: number;
  end_offset?: number;
  messages?: number;
};
export type StreamMessage = {
  id?: string;
  partition?: number;
  offset?: number;
  timestamp?: string;
  key?: string;
  value?: string;
  value_truncated?: boolean;
  value_size?: number;
};
export type StreamInspection = {
  engine?: string;
  topic?: string;
  topics?: StreamTopic[];
  partitions?: StreamPartition[];
  messages?: StreamMessage[];
  truncated?: boolean;
  elapsed_ms?: number;
};

/** `POST /streams/{id}/inspect` : sans sujet, les sujets ; avec un sujet, ses partitions et ses derniers messages. */
export const inspectStream = (id: string, input: { topic?: string; limit?: number }, signal?: AbortSignal) =>
  apiFetch<StreamInspection>({
    url: `/streams/${enc(id)}/inspect`,
    method: 'POST',
    data: input,
    signal,
  });

export const streamInspectionQuery = (tenant: string, id: string, topic: string) =>
  queryOptions({
    queryKey: [tenant, 'stream', id, 'inspect', topic] as const,
    queryFn: ({ signal }) =>
      inspectStream(id, { ...(topic ? { topic } : {}), limit: STREAM_MESSAGES_LIMIT }, signal),
    staleTime: 10_000,
    // Un moteur coupé (501) ou un flux arrêté (409) ne se rejoue pas tout seul.
    retry: false,
  });

/** Un flux géré qui démarre se relit toutes les 5 s, jusqu'à un état stable. */
export const streamQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: streamKeys.stream(tenant, id),
    queryFn: ({ signal }) => getStream(id, signal),
    refetchInterval: (query) => (query.state.data?.status === 'starting' ? 5_000 : false),
  });
