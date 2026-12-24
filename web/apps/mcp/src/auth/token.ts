// SPDX-License-Identifier: Apache-2.0
import type { ServerConfig, TenantConfig } from '../config.ts';

/**
 * Agent tokens: `client_credentials` on the tenant's graal Application.
 *
 * The graal Application is the `Application` schema of the contract (`remote_application_id` /
 * `remote_application_secret`); on the Keycloak side it is a confidential client of the **tenant's
 * realm** (one realm per tenant, see `dev/keycloak/README.md` §1 and §5).
 *
 * Two guards hold the tenant boundary:
 * 1. a token cache **per tenant** — no structure shared between tenants;
 * 2. a check of the `iss` of the received token: it must designate the tenant's realm, otherwise the
 *    token is rejected and nothing is sent to the API. It is belt and braces
 *    (the authoritative check remains the backend's).
 */

export class AuthError extends Error {
  readonly tenant: string;
  readonly status: number | undefined;
  readonly detail: string | undefined;
  constructor(tenant: string, message: string, status?: number, detail?: string) {
    super(message);
    this.name = 'AuthError';
    this.tenant = tenant;
    this.status = status;
    this.detail = detail;
  }
}

type CacheEntry = { token: string; expiresAt: number };

/** Safety margin: a token is renewed 30 s before its announced expiry. */
const SKEW_MS = 30_000;

export type Fetcher = typeof fetch;

/**
 * Token source. Two implementations, and that is the whole subject of authentication:
 * - `TokenProvider` — the server holds the graal Application credentials (the plan's mode);
 * - `PresentedToken` — the caller presents its own agent token (`Authorization: Bearer …`),
 *   which the console's "Connect an agent" screen already offers. The server then only
 *   relays: it holds no secret and can issue nothing.
 */
export interface TokenSource {
  accessToken(tenant: TenantConfig): Promise<string>;
  invalidate(tenant: string): void;
  /**
   * Identity under which the session **writes** when the token is a machine token.
   *
   * It is the `owner` field that `graal-api` requires from a CLIENT token when creating a job or
   * a run: `JobManager.createJob` / `createRun` answer 400 `MISSING_OWNER` if it is empty
   * (measured on 2026-09-25 with `graal-seed`), and the `job-owner` assignment is set on the
   * pair `('client', owner)` — so `owner` must be the token's `azp`, the identifier under
   * which RBAC knows this client (`backend/SECURITY.md` §1).
   *
   * `undefined` for a user token: the backend takes the user themselves.
   */
  principal(tenant: TenantConfig): Promise<string | undefined>;
}

/** OIDC client of the console: a token whose `azp` is this one is a USER token. */
export const UI_CLIENT_ID = 'graal-ui';

/**
 * Write identity carried by a presented token, following the exact rule of the `graal-api`
 * resolver (`TenantBasedReactiveAuthenticationManagerResolver`): `azp == graal-ui` ⇒ USER,
 * otherwise CLIENT identified by its `azp` (failing that `sub`). Since R2.1 (review of 2026-09-28),
 * an Application's `user` claim no longer counts: it no longer inherits from its creator.
 */
export function principalOf(token: string, uiClientId: string = UI_CLIENT_ID): string | undefined {
  const payload = token.split('.')[1];
  if (!payload) return undefined;
  let claims: { azp?: unknown; sub?: unknown };
  try {
    claims = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8')) as typeof claims;
  } catch {
    return undefined;
  }
  const azp = typeof claims.azp === 'string' ? claims.azp : undefined;
  // Exact comparison, like graal-api (review of 2026-09-29): a Keycloak clientId is case-sensitive.
  if (azp !== undefined && azp === uiClientId) return undefined;
  return azp ?? (typeof claims.sub === 'string' ? claims.sub : undefined);
}

export class TokenProvider implements TokenSource {
  readonly #config: ServerConfig;
  readonly #fetch: Fetcher;
  readonly #cache = new Map<string, CacheEntry>();
  readonly #inflight = new Map<string, Promise<string>>();

  constructor(config: ServerConfig, fetcher: Fetcher = fetch) {
    this.#config = config;
    this.#fetch = fetcher;
  }

  tokenEndpoint(tenant: TenantConfig): string {
    return `${this.#config.keycloakUrl}/realms/${encodeURIComponent(tenant.realm)}/protocol/openid-connect/token`;
  }

  /** Empties the cache: used by the tests and by a token refused with 401 (not 403: see `api/client.ts`). */
  invalidate(tenant: string): void {
    this.#cache.delete(tenant);
  }

  /**
   * Same rule as for a presented token, applied to the token the server has just obtained.
   * Since R2.1 (review of 2026-09-28), a graal Application is a CLIENT token even if its
   * Keycloak client still carries the `user` claim: it writes under its `azp`, like
   * `graal-seed` or a client created by hand.
   */
  async principal(tenant: TenantConfig): Promise<string | undefined> {
    return principalOf(await this.accessToken(tenant));
  }

  async accessToken(tenant: TenantConfig): Promise<string> {
    const cached = this.#cache.get(tenant.tenant);
    if (cached && cached.expiresAt > Date.now()) return cached.token;

    const pending = this.#inflight.get(tenant.tenant);
    if (pending) return pending;

    const request = this.#request(tenant).finally(() => this.#inflight.delete(tenant.tenant));
    this.#inflight.set(tenant.tenant, request);
    return request;
  }

  async #request(tenant: TenantConfig): Promise<string> {
    if (!tenant.clientSecret) {
      throw new AuthError(
        tenant.tenant,
        `No graal Application secret configured for "${tenant.tenant}": this server cannot issue a token. ` +
          'The caller must present its own (Authorization: Bearer … header).',
      );
    }
    const body = new URLSearchParams({
      grant_type: 'client_credentials',
      client_id: tenant.clientId,
      client_secret: tenant.clientSecret,
    });

    let response: Response;
    try {
      response = await this.#fetch(this.tokenEndpoint(tenant), {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' },
        body,
      });
    } catch (cause) {
      throw new AuthError(
        tenant.tenant,
        `Keycloak unreachable at ${this.#config.keycloakUrl} (realm ${tenant.realm}).`,
        undefined,
        cause instanceof Error ? cause.message : String(cause),
      );
    }

    const text = await response.text();
    if (!response.ok) {
      // The Keycloak error body does not contain the secret: it can be passed up as is.
      throw new AuthError(
        tenant.tenant,
        `The graal Application of tenant "${tenant.tenant}" did not obtain a token (HTTP ${response.status}).`,
        response.status,
        text.slice(0, 500),
      );
    }

    let payload: { access_token?: unknown; expires_in?: unknown };
    try {
      payload = JSON.parse(text) as typeof payload;
    } catch {
      throw new AuthError(tenant.tenant, 'Unreadable token endpoint response (JSON expected).');
    }

    const token = payload.access_token;
    if (typeof token !== 'string' || token.length === 0) {
      throw new AuthError(tenant.tenant, 'Token endpoint response without `access_token`.');
    }

    assertIssuedForRealm(token, tenant, this.#config.keycloakUrl);

    const expiresIn = typeof payload.expires_in === 'number' ? payload.expires_in : 60;
    this.#cache.set(tenant.tenant, {
      token,
      expiresAt: Date.now() + Math.max(0, expiresIn * 1000 - SKEW_MS),
    });
    return token;
  }
}

/**
 * The token must have been issued by the tenant's realm: `iss = <origin>/realms/<realm>`
 * (`dev/keycloak/README.md` §6). A token from another realm is refused here, before any API call.
 *
 * The signature is **not** verified: that is not the client's role, it is `graal-api`'s.
 * We only read the `iss` claim, to prevent a configuration error from letting an agent out of
 * its tenant.
 */
export function assertIssuedForRealm(token: string, tenant: TenantConfig, keycloakUrl: string): void {
  const parts = token.split('.');
  if (parts.length !== 3 || !parts[1]) {
    throw new AuthError(tenant.tenant, 'The token received is not a JWT (3 segments expected).');
  }
  let claims: { iss?: unknown };
  try {
    claims = JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8')) as { iss?: unknown };
  } catch {
    throw new AuthError(tenant.tenant, 'Unreadable token payload.');
  }
  const expected = `${keycloakUrl.replace(/\/+$/, '')}/realms/${tenant.realm}`;
  if (claims.iss !== expected) {
    throw new AuthError(
      tenant.tenant,
      `Token refused: it was issued by "${String(claims.iss)}" and not by the tenant’s realm ("${expected}"). ` +
        'An agent token must never leave its tenant.',
    );
  }
}

/**
 * Token provided by the caller. The token's realm is checked against that of the session's tenant:
 * a token from another realm therefore cannot be used to read the neighboring tenant.
 */
export class PresentedToken implements TokenSource {
  readonly #token: string;
  readonly #keycloakUrl: string;

  constructor(token: string, keycloakUrl: string) {
    this.#token = token;
    this.#keycloakUrl = keycloakUrl;
  }

  invalidate(): void {
    // Nothing to invalidate: the token belongs to the caller, the server keeps no copy of it.
  }

  accessToken(tenant: TenantConfig): Promise<string> {
    assertIssuedForRealm(this.#token, tenant, this.#keycloakUrl);
    return Promise.resolve(this.#token);
  }

  /** User token (console) ⇒ `undefined`; machine token ⇒ its `azp`. */
  principal(): Promise<string | undefined> {
    return Promise.resolve(principalOf(this.#token));
  }
}

/** Realm carried by a token, without verifying its signature (the backend takes care of it). */
export function realmOf(token: string, keycloakUrl: string): string | undefined {
  const payload = token.split('.')[1];
  if (!payload) return undefined;
  try {
    const claims = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8')) as { iss?: unknown };
    const prefix = `${keycloakUrl.replace(/\/+$/, '')}/realms/`;
    if (typeof claims.iss !== 'string' || !claims.iss.startsWith(prefix)) return undefined;
    return claims.iss.slice(prefix.length);
  } catch {
    return undefined;
  }
}
