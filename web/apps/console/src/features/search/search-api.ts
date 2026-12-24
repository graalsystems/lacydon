// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';

/**
 * Global search — `GET /search?q=` (`search` of the contract), ADR 0043. graal-api reads the source
 * tables (PostgreSQL full text) and returns only what the caller can READ; never a secret, an
 * identity or a user. Each result is a `Result{type, result}` whose `result` is a
 * summary: `id`, `name`, `description` and the ids that build the link.
 */
export const SEARCH_TYPES = [
  'project',
  'job',
  'workflow',
  'infrastructure',
  'endpoint',
  'catalog',
  'database',
  'table',
] as const;
export type SearchType = (typeof SEARCH_TYPES)[number];

export type SearchSummary = {
  id?: string;
  name?: string;
  description?: string;
  project_id?: string;
  layer_id?: string;
  database_id?: string;
  updated?: string;
};

/** `Result` schema of the contract, as `GET /search` returns it. */
export type ContractResult = { type?: string; result?: SearchSummary };

export type SearchRow = { type: SearchType; id: string } & SearchSummary;

export const isSearchType = (value: unknown): value is SearchType =>
  typeof value === 'string' && (SEARCH_TYPES as readonly string[]).includes(value);

/** The usable results: a known type and an id. The rest is ignored, never shown empty. */
export function toRows(results: ContractResult[] | undefined): SearchRow[] {
  return (results ?? []).flatMap((entry) => {
    const id = entry.result?.id;
    return isSearchType(entry.type) && id ? [{ ...entry.result, type: entry.type, id }] : [];
  });
}

export const search = (q: string, signal?: AbortSignal) =>
  apiFetch<ContractResult[]>({ url: '/search', method: 'GET', params: { q }, signal });

export const searchQuery = (tenantId: string, q: string) => ({
  queryKey: ['search', tenantId, q] as const,
  queryFn: ({ signal }: { signal: AbortSignal }) => search(q, signal),
  enabled: q.trim().length > 0,
  staleTime: 15_000,
});

const enc = encodeURIComponent;

/** The console screen of a result; `undefined` if the result does not carry what is needed to build it. */
export function hrefOf(tenantId: string, row: SearchRow): string | undefined {
  const base = `/${enc(tenantId)}`;
  switch (row.type) {
    case 'project':
      return `${base}/projects/${enc(row.id)}`;
    case 'job':
      return row.project_id ? `${base}/projects/${enc(row.project_id)}/jobs/${enc(row.id)}` : undefined;
    case 'workflow':
      return row.project_id ? `${base}/projects/${enc(row.project_id)}/workflows/${enc(row.id)}` : undefined;
    case 'endpoint':
      return row.project_id ? `${base}/projects/${enc(row.project_id)}/endpoints/${enc(row.id)}` : undefined;
    case 'infrastructure':
      return `${base}/resources/infrastructures/${enc(row.id)}`;
    case 'catalog':
      return `${base}/catalog/${enc(row.id)}`;
    case 'database':
      return row.layer_id ? `${base}/catalog/${enc(row.layer_id)}/${enc(row.id)}` : undefined;
    case 'table':
      return row.layer_id && row.database_id
        ? `${base}/catalog/${enc(row.layer_id)}/${enc(row.database_id)}/${enc(row.id)}`
        : undefined;
  }
}
