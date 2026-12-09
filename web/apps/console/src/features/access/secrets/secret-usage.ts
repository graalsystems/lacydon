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
 * À quoi un secret est rattaché, et qui s'en sert (retour de Vincent du 2026-11-06 : « les secrets ne
 * sont pas rattachés aux projets ou aux jobs »). Le schéma `Secret` n'a ni `project_id` ni lien vers un
 * job (DM-13) : le rattachement passe par ses LABELS, que le backend lit déjà —
 *   - `graal.systems/project` : le projet (`SecretManager`, `DataConnectionManager#bound`) ;
 *   - `lowcode-host` / `lowcode-api-host` : la destination où il part (`LowCodeCredentials`) ;
 * et l'usage par les objets qui le NOMMENT —
 *   - un job : `Job.secrets` contient son identifiant (`findSecretsByIds` à l'exécution) ;
 *   - une connexion : `DataConnection.secret_id`. Le backend refuse une connexion dont le secret n'est
 *     pas lié à SON projet : les connexions qui visent un secret sont donc dans le projet de son label.
 *
 * Lectures : `GET /jobs` (tous les jobs lisibles du locataire, UNE page de 200) et `GET
 * /projects/{id}/connections` une fois par PROJET nommé par les labels (sous la clé de cache de l'écran
 * des connexions) — jamais une requête par secret. Aucune valeur : `GET /secrets` rend la valeur
 * scellée, `redact` la retire ; `?data` n'est appelé nulle part.
 */
export const HOST_LABELS = ['lowcode-host', 'lowcode-api-host'] as const;

/** Labels montrés dans leurs propres colonnes (Projet, Destination), donc retirés des étiquettes brutes. */
export const ATTACHMENT_LABELS: readonly string[] = [PROJECT_LABEL, ...HOST_LABELS];

/** Un job tel que `GET /jobs` le rend, avec la liste des secrets qu'il remet à ses runs. */
export type JobWithSecrets = ContractJob & { secrets?: string[] };

/** Taille de la page lue : le contrat n'a pas de filtre « jobs qui nomment ce secret ». */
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

/** Destinations déclarées (`hôte:port`, puis l'hôte de l'API d'un jeton OAuth), sans doublon. */
export function secretDestinations(secret: Pick<ContractSecret, 'labels'>): string[] {
  const hosts = HOST_LABELS.map((label) => secret.labels?.[label]?.trim()).filter((host): host is string =>
    Boolean(host),
  );
  return [...new Set(hosts)];
}

/** Les étiquettes d'un secret moins celles que les colonnes Projet et Destination montrent déjà. */
export function otherLabels(labels: Record<string, string> | undefined): Record<string, string> | undefined {
  if (!labels) return undefined;
  const rest = Object.fromEntries(Object.entries(labels).filter(([key]) => !ATTACHMENT_LABELS.includes(key)));
  return Object.keys(rest).length > 0 ? rest : undefined;
}

export type SecretUsage = { jobs: JobWithSecrets[]; connections: ContractConnection[] };

/** Index secret → objets qui le nomment. Pur, testé (`secret-usage.test.ts`). */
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

/** Projets distincts nommés par les labels des secrets : une liste de connexions par projet. */
export const projectsOf = (secrets: Pick<ContractSecret, 'labels'>[]): string[] =>
  [...new Set(secrets.map(secretProject).filter((id): id is string => Boolean(id)))].sort();

export type SecretUsageState = {
  isPending: boolean;
  /** Une des lectures a échoué (403, 501…) : l'usage montré peut être incomplet. */
  incomplete: boolean;
  of: (secretId: string | undefined) => SecretUsage;
};

/** L'usage de tous les secrets donnés, en une lecture par sorte (jobs) et par projet (connexions). */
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
