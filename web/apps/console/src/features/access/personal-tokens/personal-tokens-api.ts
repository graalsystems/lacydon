// SPDX-License-Identifier: Apache-2.0
import { ApiError, apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import type { TFunction } from 'i18next';
import { classifyError, errorDetail } from '@/components/patterns';

/**
 * Personal tokens (ADR 0138): a person's own `/me/tokens`, and `/users/{id}/tokens` for the administrator.
 *
 * **The value of a token never enters the cache.** `POST /me/tokens` returns it ONCE; the screen keeps it in
 * local state for the time of a display.
 */
export type PersonalToken = {
  id: string;
  name: string;
  /** Absent from the administrator's view, like `last_four`. */
  scopes?: string[];
  last_four?: string;
  created: string;
  expires: string;
  revoked?: string;
  last_used?: string;
};

/** The answer to a creation, the only one that carries the value. */
export type CreatedPersonalToken = PersonalToken & { token: string };

/** The only scope there is today. */
export const QUERY_SCOPE = 'lake:query';

export const getOwnTokens = (signal?: AbortSignal) =>
  apiFetch<PersonalToken[]>({ url: '/me/tokens', method: 'GET', signal });

export const createOwnToken = (token: { name: string; scopes: string[]; days: number }) =>
  apiFetch<CreatedPersonalToken>({
    url: '/me/tokens',
    method: 'POST',
    data: token,
    headers: { 'Content-Type': 'application/json' },
  });

export const revokeOwnToken = (tokenId: string) =>
  apiFetch<void>({ url: `/me/tokens/${encodeURIComponent(tokenId)}`, method: 'DELETE' });

export const getTokensOfUser = (userId: string, signal?: AbortSignal) =>
  apiFetch<PersonalToken[]>({ url: `/users/${encodeURIComponent(userId)}/tokens`, method: 'GET', signal });

export const revokeTokenOfUser = (userId: string, tokenId: string) =>
  apiFetch<void>({
    url: `/users/${encodeURIComponent(userId)}/tokens/${encodeURIComponent(tokenId)}`,
    method: 'DELETE',
  });

export const personalTokenKeys = {
  own: (tenant: string) => [tenant, 'personal-tokens', 'own'] as const,
  ofUser: (tenant: string, userId: string) => [tenant, 'personal-tokens', 'user', userId] as const,
};

export const ownTokensQuery = (tenant: string) =>
  queryOptions({
    queryKey: personalTokenKeys.own(tenant),
    queryFn: ({ signal }) => getOwnTokens(signal),
    retry: false,
  });

export const userTokensQuery = (tenant: string, userId: string) =>
  queryOptions({
    queryKey: personalTokenKeys.ofUser(tenant, userId),
    queryFn: ({ signal }) => getTokensOfUser(userId, signal),
    retry: false,
  });

export type TokenState = 'active' | 'expired' | 'revoked';

export function tokenState(token: PersonalToken, now: Date): TokenState {
  if (token.revoked) return 'revoked';
  return new Date(token.expires).getTime() > now.getTime() ? 'active' : 'expired';
}

/**
 * The longest lifetime of this installation, in days. The API says it nowhere but in the refusal of a longer
 * one (`Personal token invalid: days: 1 to 90`).
 */
export function longestLifetime(error: unknown): number | undefined {
  if (!(error instanceof ApiError) || error.code !== 'PERSONAL_TOKEN_INVALID') return undefined;
  const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
    message?: unknown;
    reason?: unknown;
  };
  const found = /days: 1 to (\d+)/u.exec(`${String(body.message)} ${String(body.reason)}`)?.[1];
  return found ? Number(found) : undefined;
}

/** The text of a refused gesture: never the backend's English `message`. */
export function personalTokenFailure(t: TFunction, error: unknown): string {
  if (error instanceof ApiError) {
    if (error.code === 'PERSONAL_TOKEN_LIMIT') return t('personalTokens.errors.limit');
    const most = longestLifetime(error);
    if (most !== undefined) return t('personalTokens.errors.lifetime', { count: most });
    if (error.code === 'PERSONAL_TOKEN_INVALID') return t('personalTokens.errors.invalid');
    if (error.code === 'PERSONAL_TOKEN_BROWSER_ONLY') return t('personalTokens.errors.browserOnly');
  }
  if (classifyError(error) === 'forbidden') return t('personalTokens.errors.forbidden');
  return t('personalTokens.errors.failed', {
    detail: errorDetail(error) ?? t('security.common.unknownDetail'),
  });
}
