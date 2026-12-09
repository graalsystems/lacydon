// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { z } from 'zod';
import type { FormValues } from '@/components/patterns';

/**
 * Requête SQL sur un entrepôt : `POST /datawarehouses/{datawarehouseId}/queries`
 * (`queryDataWarehouse`, ADR 0020 §5, au contrat depuis le 2026-10-01). Lecture seule, page
 * bornée par le serveur, délai imposé ; un entrepôt `trino` est un schéma du Trino de la
 * plateforme, un moteur externe est interrogé en JDBC.
 *
 * Les types suivent `DataWarehouseQuery` et `DataWarehouseQueryResult` de `merged.yaml` ; le mock
 * (`mocks/data-handlers.ts`) est validé contre ce même schéma par `handlers.contract.test.ts`.
 * Le client orval de `@graal/api` n'est ni versionné ni exporté (génération en spike, voir
 * `packages/api/src/index.ts`) : l'appel passe par `apiFetch`, comme les autres écrans.
 */
export type QueryInput = { sql: string; limit: number; page?: number };
export type QueryResult = {
  columns: { name?: string; type?: string }[];
  rows: unknown[][];
  /** Vrai quand des lignes suivent cette page : l'écran le dit, il ne laisse pas croire à un total. */
  truncated?: boolean;
  page?: number;
  size?: number;
  elapsed_ms?: number;
};

export const runQuery = (warehouseId: string, input: QueryInput) =>
  apiFetch<QueryResult>({
    url: `/datawarehouses/${encodeURIComponent(warehouseId)}/queries`,
    method: 'POST',
    data: input,
    resource: 'query',
  });

/** Plafond de lignes d'une page côté console ; le serveur impose le sien (`graal.datawarehouse.query.max-rows`). */
export const MAX_LIMIT = 1_000;
export const DEFAULT_LIMIT = 100;

/**
 * Le formulaire n'envoie qu'une LECTURE, une seule instruction : le serveur refusera le reste,
 * mais un utilisateur n'a pas à attendre un aller-retour pour l'apprendre.
 */
export const querySchema = z.object({
  sql: z.custom<string>((value) => typeof value === 'string' && isReadOnly(value), 'invalid'),
  limit: z.custom<number>(
    (value) => typeof value === 'number' && Number.isInteger(value) && value >= 1 && value <= MAX_LIMIT,
    'positive',
  ),
});

/** Mêmes familles que le serveur (`ReadOnlySqlClassifier`) ; `EXPLAIN ANALYZE` exécute, donc refusé. */
export function isReadOnly(sql: string): boolean {
  const statement = stripComments(sql).trim().replace(/;\s*$/u, '');
  if (!/^(select|with|values|show|describe|desc|explain)\b/iu.test(statement)) return false;
  if (/^explain\s+analyze\b/iu.test(statement)) return false;
  // Une seconde instruction après un `;` (hors chaîne littérale) n'est pas une lecture seule.
  return !/;/u.test(statement.replace(/'(?:[^']|'')*'/gu, "''"));
}

function stripComments(sql: string): string {
  return sql.replace(/--[^\n]*/gu, '').replace(/\/\*[\s\S]*?\*\//gu, '');
}

export function toQueryInput(values: FormValues): QueryInput {
  return {
    sql: String(values['sql'] ?? '')
      .trim()
      .replace(/;\s*$/u, ''),
    limit: Number(values['limit'] ?? DEFAULT_LIMIT),
  };
}

/** Une cellule de résultat en texte : `NULL` explicite, nombres et booléens tels quels. */
export function cellText(value: unknown): string {
  if (value === null || value === undefined) return 'NULL';
  if (typeof value === 'object') return JSON.stringify(value);
  return String(value);
}
