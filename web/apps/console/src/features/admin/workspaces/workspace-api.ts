// SPDX-License-Identifier: Apache-2.0
import {
  ApiError,
  apiFetch,
  getAccessToken,
  getCurrentTenant,
  toPage,
  type JsonPatchOperation,
  type NormalizedPage,
  type SpringPage,
} from '@graal/api';
import { keepPreviousData, queryOptions } from '@tanstack/react-query';
import type { ContractLogEntry } from '../shared/log-lines';

/**
 * Espaces de travail (lot L5, revue C13) — tag `workspace`. TODO client généré : appels typés
 * locaux tant que C7 n'a pas régénéré `@graal/api`.
 *
 * Ouverture : `public_url`, calculée à chaque lecture par `SharedPublicUrlsUtils`
 * (`<id>.<tenant>.<infrastructure>.<domaine>`), servie par la passerelle d'applications
 * (`apps-gateway`, C13) qui authentifie AVANT d'ouvrir l'éditeur. La console ouvre un lien sortant,
 * jamais un iframe (brief `vague-2/espace-travail-detail.md`) — et seulement quand l'espace tourne.
 *
 * État du backend (revue du 27/09, C13) : Secret, SA, RoleBinding vers `edit` et Ingress par espace,
 * refusés par le Role de `graal-run` ; images docker.io ; jeton Jupyter vide et `--auth none`. Rien
 * ne démarre sur dev tant que `KubernetesWorkspaceSchedulerAdapter` n'est pas réécrit.
 */
export type ContractWorkspace = {
  id?: string;
  name?: string;
  description?: string;
  version?: string;
  type?: string;
  instance_type?: string;
  owner?: string;
  infrastructure_id?: string;
  device_id?: string;
  public_url?: string;
  /**
   * Projet de rattachement, facultatif (#55, dette 41) : qui peut modifier le projet peut ouvrir,
   * modifier, démarrer et arrêter l'espace. Absent du JSON pour un espace libre (`NON_EMPTY`).
   */
  project_id?: string;
  status?: string;
  created?: string;
  updated?: string;
  labels?: Record<string, string>;
  metadata?: Record<string, unknown>;
};

export type WorkspaceInput = {
  name: string;
  type: string;
  description?: string;
  instance_type: string;
  infrastructure_id: string;
  project_id?: string;
  labels?: Record<string, string>;
};

const enc = encodeURIComponent;
const workspaceUrl = (id: string) => `/workspaces/${enc(id)}`;
/** Assez grand pour qu'un tenant tienne en une page ; le filtre par type est en mémoire. */
export const WORKSPACES_PAGE_SIZE = 100;

export const listWorkspaces = (params: { page: number; size: number }, signal?: AbortSignal) =>
  apiFetch<SpringPage<ContractWorkspace>>({ url: '/workspaces', method: 'GET', params, signal }).then(
    (payload): NormalizedPage<ContractWorkspace> => toPage(payload),
  );

export const getWorkspace = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractWorkspace>({ url: workspaceUrl(id), method: 'GET', signal });

export const createWorkspace = (input: WorkspaceInput) =>
  apiFetch<ContractWorkspace>({ url: '/workspaces', method: 'POST', data: input, resource: 'workspace' });

export const patchWorkspace = (id: string, operations: JsonPatchOperation[]) =>
  apiFetch<ContractWorkspace>({ url: workspaceUrl(id), method: 'PATCH', data: operations });

export const deleteWorkspace = (id: string) => apiFetch<void>({ url: workspaceUrl(id), method: 'DELETE' });

/**
 * `POST /workspaces/{id}/start` · `…/stop` (#55, dette 58) : 202 SANS corps — le statut se relit
 * (`GET /workspaces/{id}`), il ne se déduit pas. Droit : `/workspace/edit` sur l'espace OU
 * `/project/edit` sur son projet ; 404 `WORKSPACE_NOT_FOUND` ; une infrastructure introuvable rend
 * 400 `INFRASTRUCTURE_NOT_FOUND` (plus de succès muet).
 */
export const startWorkspace = (id: string) =>
  apiFetch<void>({ url: `${workspaceUrl(id)}/start`, method: 'POST', headers: { Accept: '*/*' } });

export const stopWorkspace = (id: string) =>
  apiFetch<void>({ url: `${workspaceUrl(id)}/stop`, method: 'POST', headers: { Accept: '*/*' } });

export const getWorkspaceLogs = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractLogEntry[]>({ url: `${workspaceUrl(id)}/logs`, method: 'GET', signal });

/**
 * `POST /workspaces/{id}/files?path=` — multipart, une pièce `filename` par fichier (comme le dépôt
 * dans un bucket). `Accept` large : le routeur ne rend pas de corps (201).
 */
export const uploadToWorkspace = (id: string, path: string, files: readonly File[]) => {
  const form = new FormData();
  for (const file of files) form.append('filename', file, file.name);
  return apiFetch<void>({
    url: `${workspaceUrl(id)}/files`,
    method: 'POST',
    params: { path },
    body: form,
    headers: { Accept: '*/*' },
  });
};

export const workspaceKeys = {
  all: (tenant: string) => [tenant, 'workspaces'] as const,
  list: (tenant: string, page: number) => [tenant, 'workspaces', page] as const,
  workspace: (tenant: string, id: string) => [tenant, 'workspace', id] as const,
  logs: (tenant: string, id: string) => [tenant, 'workspace', id, 'logs'] as const,
};

/**
 * Un espace qui démarre (ou s'arrête) est relu toutes les 2 s, jusqu'à ce qu'il tourne, soit arrêté
 * (ou échoue) : c'est le retour d'état de « Démarrer » / « Arrêter », dont la réponse est vide.
 */
export const WORKSPACE_POLL_MS = 2_000;
const TRANSITIONS = ['starting', 'pending', 'stopping'];
export const isTransitioning = (status: string | undefined) => TRANSITIONS.includes(status ?? '');
const isStarting = isTransitioning;

/** Les états où l'espace tourne (ou va tourner) : « Arrêter » ; sinon « Démarrer ». */
export const isUp = (status: string | undefined) =>
  status === 'running' || status === 'starting' || status === 'pending';

export const workspacesQuery = (tenant: string, page = 0) =>
  queryOptions({
    queryKey: workspaceKeys.list(tenant, page),
    queryFn: ({ signal }) => listWorkspaces({ page, size: WORKSPACES_PAGE_SIZE }, signal),
    placeholderData: keepPreviousData,
    refetchInterval: (query) =>
      query.state.data?.items.some((workspace) => isStarting(workspace.status)) ? WORKSPACE_POLL_MS : false,
  });

export const workspaceQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: workspaceKeys.workspace(tenant, id),
    queryFn: ({ signal }) => getWorkspace(id, signal),
    refetchInterval: (query) => (isStarting(query.state.data?.status) ? WORKSPACE_POLL_MS : false),
  });

export const workspaceLogsQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: workspaceKeys.logs(tenant, id),
    queryFn: ({ signal }) => getWorkspaceLogs(id, signal),
  });

/**
 * L'espace peut-il s'ouvrir ? Il tourne ET le backend a donné son adresse : chaque espace est servi
 * par graal-api sur SON hôte, `https://<id>.<domaine des espaces>/` (ADR 0028).
 */
export const canOpen = (
  workspace: ContractWorkspace | undefined,
): workspace is ContractWorkspace & { public_url: string } =>
  workspace?.status === 'running' && /^https:\/\/[a-z0-9-]+\.[^/]+\/$/u.test(workspace.public_url ?? '');

/**
 * Demande l'ouverture d'un espace (ADR 0028) : `POST /api/w/<id>/_session` avec le jeton de la
 * console. graal-api vérifie `/workspace/edit` et rend l'adresse d'ouverture, sur l'hôte de l'espace,
 * porteuse d'un ticket à usage unique (60 s) ; l'hôte de l'espace l'échange contre son cookie. La
 * console ne reçoit, ni ne pose, aucun cookie. Hors `/api/v1` : pas au contrat, comme `/mlflow`.
 */
export async function openWorkspaceSession(workspaceId: string, publicUrl: string): Promise<string> {
  const headers = new Headers({ Accept: 'application/json' });
  const tenant = getCurrentTenant();
  if (tenant) headers.set('X-Tenant', tenant);
  const token = getAccessToken();
  if (token) headers.set('Authorization', `Bearer ${token}`);
  const response = await fetch(`/api/w/${encodeURIComponent(workspaceId)}/_session`, {
    method: 'POST',
    headers,
    credentials: 'omit',
  });
  const payload: unknown = await response.json().catch(() => undefined);
  if (!response.ok) throw new ApiError(response.status, payload);
  const url = (payload as { url?: unknown } | undefined)?.url;
  // On ne navigue que vers l'origine de CET espace, celle que le contrat a donnée.
  if (typeof url !== 'string' || new URL(url).origin !== new URL(publicUrl).origin)
    throw new ApiError(502, payload);
  return url;
}
