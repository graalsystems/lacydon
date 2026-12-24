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
 * Streams — `stream` tag. The contract's `Stream` schema describes, since 2026-10-19, what
 * `StreamManager` accepts and returns: `type` (`managed` | `external`), `options` discriminated by
 * engine (`kafka` | `pulsar`), `infrastructure_id`, and on read `version`, `status` (read from the pod)
 * and `public_url` (the bootstrap address of the Service, in `graal-run`).
 *
 * A MANAGED stream is a Kafka KRaft node or a standalone Pulsar that graal deploys
 * (`KubernetesStreamSchedulerAdapter`): a single node, ephemeral data. An EXTERNAL stream is declared
 * (optional username and password, sealed in the tenant vault).
 *
 * `scope`, inherited from the legacy contract, is read by no backend class (`Stream.java` does not have this
 * field): the console no longer offers it.
 */
export const STREAM_ENGINES = ['kafka', 'pulsar', 'external'] as const;
export type StreamEngine = (typeof STREAM_ENGINES)[number];
export const MANAGED_ENGINES = ['kafka', 'pulsar'] as const;
export type ManagedEngine = (typeof MANAGED_ENGINES)[number];

/** States of a managed stream, read from its pod (`KubernetesStreamSchedulerAdapter#findStatus`). */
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
  /** ADR 0108: the connection graal created for this MANAGED stream in its project (read-only). */
  connection_id?: string;
};

/** `identity_id`: mandatory for EVERY stream (NOT NULL column; 400 `MISSING_PARAMETER` otherwise). */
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

/** The engine of a stream as the console shows it: `kafka`, `pulsar`, or `external`. */
export function engineOf(stream: ContractStream): StreamEngine | undefined {
  if (stream.type === 'external') return 'external';
  const engine = stream.options?.type;
  return MANAGED_ENGINES.find((known) => known === engine);
}

export const statusOf = (stream: ContractStream): StreamStatus | undefined =>
  STREAM_STATUSES.find((status) => status === stream.status);

const enc = encodeURIComponent;

/** Size of the pages read by the stream list (the server returns 20 by default). */
export const STREAMS_PAGE_SIZE = 100;

/**
 * `GET /streams` returns a PAGE (`StreamHandler#findStreams` → `Mono<Page<Stream>>`). `merged.yaml` declared a
 * bare array, without `page` or `size`, and the screen crashed in prod (2026-10-30); since then, the
 * contract declares
 * `StreamPage` and its parameters. The screen searches and sorts on the client side: it reads ALL the pages
 * (`fetchAllPages`, 100 streams per page), not only the first 20 streams. `toPage` still accepts a bare array.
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

// --- explorer (POST /streams/{id}/inspect, read-only) ------------------------------

/** Messages read per topic: the server caps at 100 (default 20). */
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

/** `POST /streams/{id}/inspect`: without a topic, the topics; with a topic, its partitions and its latest messages. */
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
    // A switched-off engine (501) or a stopped stream (409) is not retried on its own.
    retry: false,
  });

/** A managed stream that is starting is re-read every 5 s, until a stable state. */
export const streamQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: streamKeys.stream(tenant, id),
    queryFn: ({ signal }) => getStream(id, signal),
    refetchInterval: (query) => (query.state.data?.status === 'starting' ? 5_000 : false),
  });
