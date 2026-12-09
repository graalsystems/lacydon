// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Sessions interactives — tag `sessions` de `merged.yaml` (ADR 0042 §5). Une session est un noyau
 * Jupyter vivant, porté par un espace de travail de type `kernel` (droits, quota, arrêt sur
 * inactivité : ceux de l'espace) ; chaque cellule est relayée PAR graal-api, le navigateur ne joint
 * jamais le pod. Contrat legacy du moteur low-code : `application/json`, paramètres en query ; les
 * additions sont des types de média (`session+json` pour la session entière, `sessioncell+json` →
 * `sessionresult+json` pour une cellule). Appels typés locaux, comme le reste de la console.
 */
export type ContractSession = {
  id?: string;
  workspace_id?: string;
  project_id?: string;
  name?: string;
  kernel?: string;
  owner?: string;
  /** État du pod de l'espace (`starting`, `running`, `stopped`…, `unknown` si le cluster ne répond pas). */
  status?: string;
  created?: string;
  last_time_used?: string;
};

/** Une sortie nbformat : `stream`, `execute_result`, `display_data` ou `error`. */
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
  /** Rempli quand la session a exécuté un DAG low-code : le pandas généré. */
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

/** `GET /sessions` — un tableau nu (contrat legacy). */
export const listSessions = (signal?: AbortSignal) =>
  apiFetch<ContractSession[]>({
    url: '/sessions',
    method: 'GET',
    headers: { Accept: 'application/json' },
    signal,
  });

/** `GET /sessions/{id}` avec `Accept: …session+json` : la session entière (sans cet en-tête : son état seul). */
export const getSession = (id: string, signal?: AbortSignal) =>
  apiFetch<ContractSession>({ url: sessionUrl(id), method: 'GET', headers: { Accept: SESSION }, signal });

/** `POST /sessions?workspace_name=&infrastructure_id=&instance_type=[&project_id=&kernel=]`, sans corps. */
export const createSession = (input: SessionInput) =>
  apiFetch<ContractSession>({
    url: '/sessions',
    method: 'POST',
    params: input,
    headers: { Accept: SESSION },
  });

/** `POST /sessions/{id}` : une cellule de code, exécutée dans le noyau. 503 tant que le noyau démarre. */
export const runCell = (id: string, code: string, timeoutSeconds?: number) =>
  apiFetch<SessionResult>({
    url: sessionUrl(id),
    method: 'POST',
    data: { code, ...(timeoutSeconds ? { timeout_seconds: timeoutSeconds } : {}) },
    headers: { 'Content-Type': CELL, Accept: RESULT },
  });

/** `DELETE /sessions/{id}` : la session ET son espace (noyau, ConfigMap, NetworkPolicy). */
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
    // Un noyau qui démarre est relu toutes les 3 s, comme un espace de travail.
    refetchInterval: (query) => (isStarting(query.state.data?.status) ? 3_000 : false),
  });

export const isStarting = (status: string | undefined) =>
  status === undefined || ['starting', 'pending', 'unknown'].includes(status.toLowerCase());

export const sessionsHref = (tenant: string) => `/${tenant}/sessions`;
export const sessionHref = (tenant: string, id: string) =>
  `${sessionsHref(tenant)}/${encodeURIComponent(id)}`;

/** Séquences de couleur ANSI (ESC `[` … `m`), construites sans caractère de contrôle littéral. */
const ANSI = new RegExp(`${String.fromCharCode(27)}\\[[0-9;]*m`, 'gu');

const joined = (value: unknown) =>
  Array.isArray(value) ? value.join('') : typeof value === 'string' ? value : '';

/**
 * Une sortie nbformat → ce que l'écran affiche : un texte et sa nature. Une image ou du HTML ne sont
 * PAS rendus (pas d'`innerHTML` d'une sortie de noyau) : leur repli `text/plain` l'est.
 */
export function renderOutput(output: SessionOutput): {
  kind: 'stdout' | 'stderr' | 'result' | 'error';
  text: string;
} {
  switch (output.output_type) {
    case 'stream':
      return { kind: output.name === 'stderr' ? 'stderr' : 'stdout', text: joined(output.text) };
    case 'error': {
      // Les tracebacks d'IPython portent des séquences ANSI : retirées pour l'affichage.
      const trace = (output.traceback ?? []).join('\n').replace(ANSI, '');
      return { kind: 'error', text: trace || `${output.ename ?? 'Error'}: ${output.evalue ?? ''}` };
    }
    default:
      return { kind: 'result', text: joined(output.data?.['text/plain']) };
  }
}
