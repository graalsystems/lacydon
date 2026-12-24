// SPDX-License-Identifier: Apache-2.0
import { ApiError, parseRetryAfter } from './http-error';
import { getAccessToken, getCurrentTenant } from './tenant';

/** API base, injected at run time by /env.js (a single image for all environments). */
let baseUrl = '/api/v1';

export function setApiBaseUrl(url: string): void {
  baseUrl = url.replace(/\/+$/, '');
}

/** Prefix of the contract's vendor media types: `application/vnd.graal.systems.v1.<resource>+json`. */
export const VND_PREFIX = 'application/vnd.graal.systems.v1.';

/**
 * Default `Accept`. Measured on 2026-09-25 on `graal-api` (main 9578bd0):
 * `Accept: application/json` → **404** on `GET /api/v1/projects`, `application/*+json` → 200.
 * The backend's WebFlux routers set `RequestPredicates.accept(<vnd>)` on almost all
 * routes, and Spring does not consider `application/json` compatible with `application/vnd.x+json`
 * (`MimeType.isCompatibleWith` only accepts the suffix with a wildcard). The subtype wildcard
 * `*+json` covers both the `vnd` routes and the rare routes in `application/json`
 * (`/permissions`, `/roles/{id}/permissions`).
 */
export const ACCEPT_JSON = 'application/*+json';

export const vndMediaType = (resource: string): string => `${VND_PREFIX}${resource}+json`;

export type RequestConfig = {
  url: string;
  method: string;
  params?: Record<string, unknown> | undefined;
  data?: unknown;
  /**
   * Already encoded body (`FormData` for `POST /code?download`): sent as is, without
   * `JSON.stringify` or `Content-Type` (the browser sets the multipart boundary).
   */
  body?: FormData | Blob | string | undefined;
  headers?: Record<string, string> | undefined;
  signal?: AbortSignal | undefined;
  responseType?: 'json' | 'text' | 'blob' | undefined;
  /**
   * Contract resource (`project`, `job`, `role`…). The backend's writes require the EXACT media
   * type in `Content-Type` (`RequestPredicates.contentType(<vnd>)`, no wildcard possible on
   * a request): `POST /projects` in `application/json` answers 404. When given, the
   * resource also fixes the `Accept`.
   */
  resource?: string | undefined;
};

function buildUrl(config: RequestConfig): string {
  // Nine paths of the contract already contain a query string (`/code?download`, `/permissions?metadata`…):
  // we preserve it and add the parameters behind the right separator.
  const [path, embedded] = config.url.split('?', 2);
  const search = new URLSearchParams(embedded ?? '');
  for (const [key, value] of Object.entries(config.params ?? {})) {
    if (value === undefined || value === null) continue;
    if (Array.isArray(value)) value.forEach((item) => search.append(key, String(item)));
    else search.append(key, String(value));
  }
  const qs = search.toString();
  return `${baseUrl}${path}${qs ? `?${qs}` : ''}`;
}

/**
 * Single mutator of the orval client: runtime base, `X-Tenant`, `Authorization`, vendor media
 * types (`application/vnd.graal.systems.v1.*+json`) and RFC 6902 JSON Patch.
 * No call sets `X-Tenant` by hand.
 */
export async function apiFetch<T>(config: RequestConfig): Promise<T> {
  return (await apiRequest<T>(config)).data;
}

/**
 * Same policy as `apiFetch`, but also returns the response: some operations of the contract
 * carry their pagination in a header and not in the body (`X-Cursor` on
 * `GET /jobs/{jobId}/runs/{runId}/logs`, read by the LogViewer for incremental following).
 */
export async function apiRequest<T>(config: RequestConfig): Promise<{ data: T; response: Response }> {
  const headers = new Headers(config.headers);
  const tenant = getCurrentTenant();
  if (tenant) headers.set('X-Tenant', tenant);
  const token = getAccessToken();
  if (token) headers.set('Authorization', `Bearer ${token}`);
  if (!headers.has('Accept')) {
    headers.set(
      'Accept',
      config.responseType === 'blob' || config.responseType === 'text'
        ? '*/*'
        : config.resource
          ? vndMediaType(config.resource)
          : ACCEPT_JSON,
    );
  }
  const isPatch = config.method.toUpperCase() === 'PATCH';
  if (config.data !== undefined && !headers.has('Content-Type')) {
    headers.set(
      'Content-Type',
      isPatch
        ? 'application/json-patch+json'
        : config.resource
          ? vndMediaType(config.resource)
          : 'application/json',
    );
  }

  const response = await fetch(buildUrl(config), {
    method: config.method.toUpperCase(),
    headers,
    ...(config.body !== undefined
      ? { body: config.body }
      : config.data === undefined
        ? {}
        : { body: JSON.stringify(config.data) }),
    ...(config.signal ? { signal: config.signal } : {}),
    credentials: 'omit',
  });

  const payload = await readBody(response, config.responseType);
  if (!response.ok)
    throw new ApiError(
      response.status,
      payload,
      undefined,
      parseRetryAfter(response.headers.get('Retry-After')),
      response.headers.get('X-Request-Id'),
    );
  return { data: payload as T, response };
}

async function readBody(response: Response, responseType: RequestConfig['responseType']): Promise<unknown> {
  if (response.status === 204 || response.status === 202) return undefined;
  if (responseType === 'blob') return response.blob();
  if (responseType === 'text') return response.text();
  const contentType = response.headers.get('Content-Type') ?? '';
  // The backend returns vendor media types: application/vnd.graal.systems.v1.<resource>+json.
  if (/\bjson\b/.test(contentType)) {
    const text = await response.text();
    return text ? (JSON.parse(text) as unknown) : undefined;
  }
  return response.text();
}
