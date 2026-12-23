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
 * Workspaces (lot L5, review C13) — tag `workspace`. TODO generated client: local typed
 * calls until C7 has regenerated `@graal/api`.
 *
 * Opening: `public_url`, computed on each read by `SharedPublicUrlsUtils`
 * (`<id>.<tenant>.<infrastructure>.<domain>`), served by the application gateway
 * (`apps-gateway`, C13) which authenticates BEFORE opening the editor. The console opens an outbound link,
 * never an iframe (brief `vague-2/space-work-detail.md`) — and only when the workspace is running.
 *
 * State of the backend (review of 27/09, C13): Secret, SA, RoleBinding to `edit` and Ingress per workspace,
 * rejected by the `graal-run` Role; docker.io images; empty Jupyter token and `--auth none`. Nothing
 * starts on dev until `KubernetesWorkspaceSchedulerAdapter` is rewritten.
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
   * Owning project, optional (#55, debt 41): whoever can modify the project can open,
   * modify, start and stop the workspace. Absent from the JSON for a free workspace (`NON_EMPTY`).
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
/** Large enough for a tenant to fit in one page; the filter by type is in memory. */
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
 * `POST /workspaces/{id}/start` · `…/stop` (#55, debt 58): 202 WITHOUT a body — the status is read again
 * (`GET /workspaces/{id}`), it is not inferred. Permission: `/workspace/edit` on the workspace OR
 * `/project/edit` on its project; 404 `WORKSPACE_NOT_FOUND`; an infrastructure that cannot be found yields
 * 400 `INFRASTRUCTURE_NOT_FOUND` (no more silent success).
 */
export const startWorkspace = (id: string) =>
  apiFetch<void>({ url: `${workspaceUrl(id)}/start`, method: 'POST', headers: { Accept: '*/*' } });

export const stopWorkspace = (id: string) =>
  apiFetch<void>({ url: `${workspaceUrl(id)}/stop`, method: 'POST', headers: { Accept: '*/*' } });

export const getWorkspaceLogs = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractLogEntry[]>({ url: `${workspaceUrl(id)}/logs`, method: 'GET', signal });

/**
 * `POST /workspaces/{id}/files?path=` — multipart, one `filename` part per file (like an upload
 * into a bucket). Broad `Accept`: the router returns no body (201).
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
 * A workspace that is starting (or stopping) is read again every 2 s, until it is running, stopped
 * (or fails): this is the status feedback of "Start" / "Stop", whose response is empty.
 */
export const WORKSPACE_POLL_MS = 2_000;
const TRANSITIONS = ['starting', 'pending', 'stopping'];
export const isTransitioning = (status: string | undefined) => TRANSITIONS.includes(status ?? '');
const isStarting = isTransitioning;

/** The states in which the workspace is running (or about to run): "Stop"; otherwise "Start". */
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
 * Can the workspace be opened? It is running AND the backend gave its address: each workspace is served
 * by graal-api on ITS host, `https://<id>.<workspace domain>/` (ADR 0028).
 */
export const canOpen = (
  workspace: ContractWorkspace | undefined,
): workspace is ContractWorkspace & { public_url: string } =>
  workspace?.status === 'running' && /^https:\/\/[a-z0-9-]+\.[^/]+\/$/u.test(workspace.public_url ?? '');

/**
 * Requests the opening of a workspace (ADR 0028): `POST /api/w/<id>/_session` with the console's
 * token. graal-api checks `/workspace/edit` and returns the opening address, on the workspace's host,
 * carrying a single-use ticket (60 s); the workspace's host exchanges it for its cookie. The
 * console neither receives nor sets any cookie. Outside `/api/v1`: not in the contract, like `/mlflow`.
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
  // We only navigate to the origin of THIS workspace, the one the contract gave.
  if (typeof url !== 'string' || new URL(url).origin !== new URL(publicUrl).origin)
    throw new ApiError(502, payload);
  return url;
}
