// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';

/**
 * Recherche globale — `GET /search?q=` (`search` du contrat), ADR 0043. graal-api lit les tables
 * sources (PostgreSQL plein texte) et ne rend que ce que l'appelant peut LIRE ; jamais un secret, une
 * identité ni un utilisateur. Chaque résultat est un `Result{type, result}` dont `result` est un
 * résumé : `id`, `name`, `description` et les identifiants qui construisent le lien.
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

/** Schéma `Result` du contrat, tel que `GET /search` le rend. */
export type ContractResult = { type?: string; result?: SearchSummary };

export type SearchRow = { type: SearchType; id: string } & SearchSummary;

export const isSearchType = (value: unknown): value is SearchType =>
  typeof value === 'string' && (SEARCH_TYPES as readonly string[]).includes(value);

/** Les résultats exploitables : un type connu et un identifiant. Le reste est ignoré, jamais affiché vide. */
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

/** L'écran de la console d'un résultat ; `undefined` si le résultat ne porte pas de quoi le construire. */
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
