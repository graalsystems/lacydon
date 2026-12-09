// SPDX-License-Identifier: Apache-2.0
/**
 * Mutator du client généré (orval `httpClient: 'fetch'`) : base d'exécution + `X-Tenant` + `Authorization`.
 * Même politique que `apiFetch`, avec la signature attendue par le code généré.
 */
import { ApiError, parseRetryAfter } from './http-error';
import { getAccessToken, getCurrentTenant } from './tenant';

let baseUrl = '/api/v1';

export function setGeneratedBaseUrl(url: string): void {
  baseUrl = url.replace(/\/+$/, '');
}

/**
 * Neuf chemins du contrat portent déjà une query string dans la CLÉ (`/code?download`,
 * `/permissions?metadata`, `/paymentmethods?favorite|random`…). orval concatène alors ses propres
 * paramètres avec un second `?` et produit une URL invalide (`/code?download?limit=2`).
 * On recolle ici : seul le premier `?` reste, les suivants deviennent `&`.
 * Ce seul correctif remplace les 7 wrappers manuels prévus au plan.
 */
export function normalizeUrl(url: string): string {
  const first = url.indexOf('?');
  if (first === -1) return url;
  return url.slice(0, first + 1) + url.slice(first + 1).replaceAll('?', '&');
}

export async function customFetch<T>(url: string, options: RequestInit = {}): Promise<T> {
  const headers = new Headers(options.headers);
  const tenant = getCurrentTenant();
  if (tenant) headers.set('X-Tenant', tenant);
  const token = getAccessToken();
  if (token) headers.set('Authorization', `Bearer ${token}`);

  const path = normalizeUrl(url.startsWith('/') ? url : `/${url}`);
  const response = await fetch(`${baseUrl}${path}`, {
    ...options,
    headers,
    credentials: 'omit',
  });

  const text = response.status === 204 ? '' : await response.text();
  const payload: unknown = text ? JSON.parse(text) : undefined;
  if (!response.ok)
    throw new ApiError(
      response.status,
      payload,
      undefined,
      parseRetryAfter(response.headers.get('Retry-After')),
      response.headers.get('X-Request-Id'),
    );
  return payload as T;
}
