// SPDX-License-Identifier: Apache-2.0
/**
 * Current tenant: lives in the URL (`/$tenant/...`), never passed by hand to API calls.
 * The mutator reads this value and sets the `X-Tenant` header on every request (P8: the
 * orval transformer removes `X-Tenant` from the ~337 operations of the contract that declare it).
 */
let currentTenant = '';

export function setCurrentTenant(tenant: string): void {
  currentTenant = tenant;
}

export function getCurrentTenant(): string {
  return currentTenant;
}

/** Current OIDC access token (set by authService in J2, never persisted here). */
let accessToken: string | null = null;

export function setAccessToken(token: string | null): void {
  accessToken = token;
}

export function getAccessToken(): string | null {
  return accessToken;
}
