// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Interactive sessions — `sessions` tag of `merged.yaml` (ADR 0042 §5). A session is a live
 * Jupyter kernel, carried by a workspace of type `kernel` (permissions, quota, idle
 * shutdown: those of the workspace); each cell is relayed BY graal-api, the browser never
 * reaches the pod. Legacy contract of the low-code engine: `application/json`, parameters as query; the
 * additions are media types (`session+json` for the whole session, `sessioncell+json` →
 * `sessionresult+json` for a cell). Local typed calls, like the rest of the console.
 */
export type ContractSession = {
  id?: string;
  workspace_id?: string;
  project_id?: string;
  name?: string;
  kernel?: string;
  owner?: string;
  /** State of the workspace pod (`starting`, `running`, `stopped`…, `unknown` if the cluster does not answer). */
  status?: string;
  created?: string;
  last_time_used?: string;
};

/** An nbformat output: `stream`, `execute_result`, `display_data` or `error`. */
export type SessionOutput = {
  output_type?: string;
  name?: string;
  text?: string | string[];
  data?: Record<string, unknown>;
  ename?: string;
  evalue?: string;
  traceback?: string[];
};

export type SessionResult = {
  status?: 'ok' | 'error' | string;
  execution_count?: number | null;
  outputs?: SessionOutput[];
  duration_ms?: number;
  /** Filled when the session has executed a low-code DAG: the generated pandas. */
  code?: string;
};

export type SessionInput = {
  workspace_name: string;
  infrastructure_id: string;
  instance_type: string;
  project_id?: string;
  kernel?: string;
};

const SESSION = 'application/vnd.graal.systems.v1.session+json';
const CELL = 'application/vnd.graal.systems.v1.sessioncell+json';
const RESULT = 'application/vnd.graal.systems.v1.sessionresult+json';
const sessionUrl = (id: string) => `/sessions/${encodeURIComponent(id)}`;

/** `GET /sessions` — a bare array (legacy contract). */
export const listSessions = (signal?: AbortSignal) =>
  apiFetch<ContractSession[]>({
    url: '/sessions',
    method: 'GET',
    headers: { Accept: 'application/json' },
    signal,
  });

/** `GET /sessions/{id}` with `Accept: …session+json`: the whole session (without this header: its state only). */
export const getSession = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractSession>({ url: sessionUrl(id), method: 'GET', headers: { Accept: SESSION }, signal });

/** `POST /sessions?workspace_name=&infrastructure_id=&instance_type=[&project_id=&kernel=]`, without body. */
export const createSession = (input: SessionInput) =>
  apiFetch<ContractSession>({
    url: '/sessions',
    method: 'POST',
    params: input,
    headers: { Accept: SESSION },
  });

/** `POST /sessions/{id}`: a code cell, executed in the kernel. 503 while the kernel is starting. */
export const runCell = (id: string, code: string, timeoutSeconds?: number) =>
  apiFetch<SessionResult>({
    url: sessionUrl(id),
    method: 'POST',
    data: { code, ...(timeoutSeconds ? { timeout_seconds: timeoutSeconds } : {}) },
    headers: { 'Content-Type': CELL, Accept: RESULT },
  });

/** `DELETE /sessions/{id}`: the session AND its workspace (kernel, ConfigMap, NetworkPolicy). */
export const deleteSession = (id: string) =>
  apiFetch<string>({ url: sessionUrl(id), method: 'DELETE', headers: { Accept: 'application/json' } });

export const sessionKeys = {
  all: (tenant: string) => [tenant, 'sessions'] as const,
  one: (tenant: string, id: string) => [tenant, 'sessions', id] as const,
};

export const sessionsQuery = (tenant: string) =>
  queryOptions({ queryKey: sessionKeys.all(tenant), queryFn: ({ signal }) => listSessions(signal) });

export const sessionQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: sessionKeys.one(tenant, id),
    queryFn: ({ signal }) => getSession(id, signal),
    // A starting kernel is re-read every 3 s, like a workspace.
    refetchInterval: (query) => (isStarting(query.state.data?.status) ? 3_000 : false),
  });

export const isStarting = (status: string | undefined) =>
  status === undefined || ['starting', 'pending', 'unknown'].includes(status.toLowerCase());

export const sessionsHref = (tenant: string) => `/${tenant}/sessions`;
export const sessionHref = (tenant: string, id: string) =>
  `${sessionsHref(tenant)}/${encodeURIComponent(id)}`;

/** ANSI color sequences (ESC `[` … `m`), built without a literal control character. */
const ANSI = new RegExp(`${String.fromCharCode(27)}\\[[0-9;]*m`, 'gu');

const joined = (value: unknown) =>
  Array.isArray(value) ? value.join('') : typeof value === 'string' ? value : '';

/**
 * An nbformat output → what the screen shows: a text and its nature. An image or HTML are NOT
 * rendered (no `innerHTML` of a kernel output): their `text/plain` fallback is.
 */
export function renderOutput(output: SessionOutput): {
  kind: 'stdout' | 'stderr' | 'result' | 'error';
  text: string;
} {
  switch (output.output_type) {
    case 'stream':
      return { kind: output.name === 'stderr' ? 'stderr' : 'stdout', text: joined(output.text) };
    case 'error': {
      // IPython tracebacks carry ANSI sequences: stripped for display.
      const trace = (output.traceback ?? []).join('\n').replace(ANSI, '');
      return { kind: 'error', text: trace || `${output.ename ?? 'Error'}: ${output.evalue ?? ''}` };
    }
    default:
      return { kind: 'result', text: joined(output.data?.['text/plain']) };
  }
}
