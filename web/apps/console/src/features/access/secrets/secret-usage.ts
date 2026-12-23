// SPDX-License-Identifier: Apache-2.0
import { apiFetch, toPage, type NormalizedPage, type SpringPage } from '@graal/api';
import { queryOptions, useQueries, useQuery } from '@tanstack/react-query';
import type { ContractJob } from '@/api/contract';
import {
  connectionsQuery,
  PROJECT_LABEL,
  type ContractConnection,
} from '@/features/data/connections/connection-api';
import type { ContractSecret } from '../access-api';

/**
 * What a secret is attached to, and who uses it (Vincent's feedback of 2026-11-06: "secrets are not
 * attached to projects or to jobs"). The `Secret` schema has neither `project_id` nor a link to a
 * job (DM-13): the attachment goes through its LABELS, which the backend already reads —
 *   - `graal.systems/project`: the project (`SecretManager`, `DataConnectionManager#bound`);
 *   - `lowcode-host` / `lowcode-api-host`: the destination it goes to (`LowCodeCredentials`);
 * and usage through the objects that NAME it —
 *   - a job: `Job.secrets` contains its id (`findSecretsByIds` at execution);
 *   - a connection: `DataConnection.secret_id`. The backend refuses a connection whose secret is not
 *     bound to ITS project: the connections that target a secret are therefore in the project of its label.
 *
 * Reads: `GET /jobs` (all the tenant's readable jobs, ONE page of 200) and `GET
 * /projects/{id}/connections` once per PROJECT named by the labels (under the cache key of the
 * connections screen) — never one request per secret. No value: `GET /secrets` returns the sealed
 * value, `redact` removes it; `?data` is called nowhere.
 */
export const HOST_LABELS = ['lowcode-host', 'lowcode-api-host'] as const;

/** Labels shown in their own columns (Project, Destination), hence removed from the raw tags. */
export const ATTACHMENT_LABELS: readonly string[] = [PROJECT_LABEL, ...HOST_LABELS];

/** A job as `GET /jobs` returns it, with the list of secrets it hands to its runs. */
export type JobWithSecrets = ContractJob & { secrets?: string[] };

/** Size of the page read: the contract has no "jobs that name this secret" filter. */
export const TENANT_JOBS_PAGE_SIZE = 200;

export const listTenantJobs = (signal?: AbortSignal) =>
  apiFetch<SpringPage<JobWithSecrets>>({
    url: '/jobs',
    method: 'GET',
    params: { page: 0, size: TENANT_JOBS_PAGE_SIZE },
    signal,
  }).then((payload): NormalizedPage<JobWithSecrets> => toPage(payload));

export const tenantJobsQuery = (tenant: string) =>
  queryOptions({
    queryKey: [tenant, 'jobs', 'tenant'] as const,
    queryFn: ({ signal }) => listTenantJobs(signal),
  });

export const secretProject = (secret: Pick<ContractSecret, 'labels'>): string | undefined =>
  secret.labels?.[PROJECT_LABEL]?.trim() || undefined;

/** Declared destinations (`host:port`, then the API host of an OAuth token), without duplicates. */
export function secretDestinations(secret: Pick<ContractSecret, 'labels'>): string[] {
  const hosts = HOST_LABELS.map((label) => secret.labels?.[label]?.trim()).filter((host): host is string =>
    Boolean(host),
  );
  return [...new Set(hosts)];
}

/** The tags of a secret minus those the Project and Destination columns already show. */
export function otherLabels(labels: Record<string, string> | undefined): Record<string, string> | undefined {
  if (!labels) return undefined;
  const rest = Object.fromEntries(Object.entries(labels).filter(([key]) => !ATTACHMENT_LABELS.includes(key)));
  return Object.keys(rest).length > 0 ? rest : undefined;
}

export type SecretUsage = { jobs: JobWithSecrets[]; connections: ContractConnection[] };

/** Index secret → objects that name it. Pure, tested (`secret-usage.test.ts`). */
export function usageIndex(
  jobs: JobWithSecrets[],
  connections: ContractConnection[],
): Map<string, SecretUsage> {
  const index = new Map<string, SecretUsage>();
  const slot = (id: string) => {
    const known = index.get(id);
    if (known) return known;
    const fresh: SecretUsage = { jobs: [], connections: [] };
    index.set(id, fresh);
    return fresh;
  };
  for (const job of jobs) for (const id of new Set(job.secrets ?? [])) slot(id).jobs.push(job);
  for (const connection of connections)
    if (connection.secret_id) slot(connection.secret_id).connections.push(connection);
  return index;
}

export const NO_USAGE: SecretUsage = { jobs: [], connections: [] };

/** Distinct projects named by the secrets' labels: one list of connections per project. */
export const projectsOf = (secrets: Pick<ContractSecret, 'labels'>[]): string[] =>
  [...new Set(secrets.map(secretProject).filter((id): id is string => Boolean(id)))].sort();

export type SecretUsageState = {
  isPending: boolean;
  /** One of the reads failed (403, 501…): the usage shown may be incomplete. */
  incomplete: boolean;
  of: (secretId: string | undefined) => SecretUsage;
};

/** The usage of all the given secrets, in one read per kind (jobs) and per project (connections). */
export function useSecretUsage(
  tenantId: string,
  secrets: Pick<ContractSecret, 'labels'>[],
): SecretUsageState {
  const jobs = useQuery(tenantJobsQuery(tenantId));
  const projects = projectsOf(secrets);
  const connections = useQueries({
    queries: projects.map((projectId) => connectionsQuery(tenantId, projectId)),
  });
  const index = usageIndex(
    jobs.data?.items ?? [],
    connections.flatMap((query) => query.data ?? []),
  );
  return {
    isPending: jobs.isPending || connections.some((query) => query.isPending),
    incomplete: Boolean(jobs.error) || connections.some((query) => Boolean(query.error)),
    of: (secretId) => (secretId ? (index.get(secretId) ?? NO_USAGE) : NO_USAGE),
  };
}
