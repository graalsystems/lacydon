// SPDX-License-Identifier: Apache-2.0
import { apiFetch, type JsonPatchOperation } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import { queryKeys } from '@/api/queries';
import { instanceTypeResources } from '@/lib/instance-type-format';
import type { ContractTargetInfo } from '../quotas/quotas-api';

/**
 * Infrastructures et types d'instance (lot L5) — tags `infrastructure` et `instance-type`.
 * TODO client généré : appels typés locaux tant que C7 n'a pas régénéré `@graal/api`.
 *
 * **Kubeconfig (2026-10-24, contrat 89a4417c).** La revue RT-02 avait fermé le champ : graal-api
 * chargeait `target.kubeconfig` tel quel (exec-plugins, `file:`, `http:`). Le serveur le filtre
 * désormais (`KubeconfigPolicy`, 400 `INVALID_KUBECONFIG`), ne laisse un admin de locataire viser
 * qu'un apiserver public ou autorisé (`KUBECONFIG_SERVER_NOT_ALLOWED`), et rejoue la vérification
 * des droits dans le namespace à chaque écriture de la cible (`KUBECONFIG_INSUFFICIENT_RIGHTS`). La
 * console envoie donc un kubeconfig, mais ne le relit jamais : le serveur ne le rend pas en lecture,
 * et il n'est ni journalisé ni gardé dans le cache des mutations (`EphemeralMutations`).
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
  /** Label DNS-1123 ; absent = namespace d'exécution de la plateforme. */
  namespace?: string;
  metadata?: Record<string, unknown>;
};

/** Modes de connexion que la console sait créer. `frompod` reste lisible, jamais proposé. */
export const CONNECTION_MODES = ['in-cluster', 'kubeconfig'] as const;
export type ConnectionMode = (typeof CONNECTION_MODES)[number];

/** Cible écrite par la console. `kubeconfig` : YAML en ligne ou `base64:…`, jamais relu. */
export type InfrastructureTargetInput = {
  type: 'kubernetes';
  mode: string;
  kubeconfig?: string;
  context?: string;
  namespace?: string;
};

/** `InfrastructureRightCheck` : un droit demandé à l'apiserver (`SelfSubjectAccessReview`). */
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
   * Posé par le serveur, lecture seule (revue sécurité, après 89a4417c) : `false` dès qu'un admin de
   * locataire pose un kubeconfig, un namespace ou un contexte. graal ne remet alors aucun secret à
   * la cible et y refuse espaces de travail, endpoints, streams et entrepôts (400 nommés). Absent =
   * serveur antérieur, rien à signaler.
   */
  trusted?: boolean;
};

/** `Services` : ce que le cluster d'une infrastructure sait exécuter. */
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
 * Vérifie les droits du kubeconfig dans le namespace effectif. Réponse en `application/json` au
 * contrat (pas de média `vnd`) ; les erreurs, elles, sortent en `vnd…error+json`.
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

/** Rendu en `application/json` au contrat (et non en média `vnd`) : l'`Accept` du client le couvre. */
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
  /** Même clé que la liste lue au lancement d'un run (`queryKeys.infrastructures`) : une création l'invalide. */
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
 * Libellé court d'un type d'instance : « 4 vCPU · 8 Go », GPU compris. La mémoire arrive en OCTETS du serveur
 * (« 8589934592B ») : le formateur partagé la rend lisible.
 */
export function instanceTypeSummary(type: ContractInstanceTypeFull | undefined, locale?: string): string {
  return instanceTypeResources(type, locale);
}
