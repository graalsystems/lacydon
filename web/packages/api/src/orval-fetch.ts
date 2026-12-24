// SPDX-License-Identifier: Apache-2.0
/**
 * Mutator of the generated client (orval `httpClient: 'fetch'`): runtime base + `X-Tenant` + `Authorization`.
 * Same policy as `apiFetch`, with the signature expected by the generated code.
 */
import { ApiError, parseRetryAfter } from './http-error';
import { getAccessToken, getCurrentTenant } from './tenant';

let baseUrl = '/api/v1';

export function setGeneratedBaseUrl(url: string): void {
  baseUrl = url.replace(/\/+$/, '');
}

/**
 * Nine paths of the contract already carry a query string in the KEY (`/code?download`,
 * `/permissions?metadata`, `/paymentmethods?favorite|random`…). orval then concatenates its own
 * parameters with a second `?` and produces an invalid URL (`/code?download?limit=2`).
 * We patch it up here: only the first `?` remains, the following ones become `&`.
 * This single fix replaces the 7 manual wrappers planned.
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
