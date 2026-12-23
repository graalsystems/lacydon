// SPDX-License-Identifier: Apache-2.0
import type { TenantConfig } from '../config.ts';

/**
 * Tenant directory of the `/t/<tenant>/…` routes: the realm comes from graal-api, through the public
 * lookup the console already uses, `GET <api>/tenants/<tenant>?attribute=realm` (200 without token,
 * measured on 2026-10-27 in dev and in prod: `{"id":"graal-admin",…,"realm":"admin"}`).
 *
 * `GRAAL_MCP_TENANTS` remains an optional override, consulted FIRST (it also carries the execution
 * identity of the tools); the directory only serves what it does not say. It never returns a
 * secret: a tenant from the directory has neither `clientSecret` nor identity, it can only serve the
 * token presented by the caller.
 *
 * - name validated BEFORE any call: nothing but a tenant name goes to the API;
 * - positive cache (5 min) and short negative cache (30 s): a created tenant appears quickly, a random
 *   name does not hammer the API;
 * - API unreachable or in error: `TenantDirectoryUnavailable` (503), NEVER a false "unknown";
 *   the failure is not cached;
 * - no token is read, sent or logged.
 */

/** Same grammar as graal-api for a tenant identifier (lowercase, digits, hyphens). */
export const TENANT_ID = /^[a-z0-9][a-z0-9-]{0,62}$/;

export const POSITIVE_TTL_MS = 5 * 60_000;
export const NEGATIVE_TTL_MS = 30_000;
const LOOKUP_TIMEOUT_MS = 3_000;
/** The cache is bounded: a sweep of names does not make it grow without end. */
const MAX_ENTRIES = 1_000;

export class TenantDirectoryUnavailable extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'TenantDirectoryUnavailable';
  }
}

export type TenantDirectoryDeps = {
  fetch?: typeof fetch;
  now?: () => number;
  log?: (line: string) => void;
};

type Entry = { realm: string | null; until: number };

export class TenantDirectory {
  private readonly cache = new Map<string, Entry>();
  private readonly fetchFn: typeof fetch;
  private readonly now: () => number;
  private readonly log: (line: string) => void;

  constructor(
    private readonly apiBaseUrl: string,
    private readonly clientId: string,
    deps: TenantDirectoryDeps = {},
  ) {
    this.fetchFn = deps.fetch ?? fetch;
    this.now = deps.now ?? Date.now;
    this.log = deps.log ?? (() => {});
  }

  /** The tenant, or `undefined` if unknown (or if its name is not a tenant name). */
  async find(name: string): Promise<TenantConfig | undefined> {
    if (!TENANT_ID.test(name)) return undefined;
    const realm = await this.realmOf(name);
    return realm ? { tenant: name, realm, clientId: this.clientId } : undefined;
  }

  /**
   * The tenant of a REALM, for the identity routes: tenant realms are named `<tenant>` or
   * `<tenant>-<uuid>`. We look up these candidates and only keep the one whose realm is exactly
   * the requested one — never a deduction from the name alone.
   */
  async findByRealm(realm: string): Promise<TenantConfig | undefined> {
    const stripped = /^(.+)-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.exec(realm)?.[1];
    for (const name of new Set([realm, ...(stripped ? [stripped] : [])])) {
      const tenant = await this.find(name);
      if (tenant?.realm === realm) return tenant;
    }
    return undefined;
  }

  private async realmOf(name: string): Promise<string | null> {
    const cached = this.cache.get(name);
    if (cached && cached.until > this.now()) return cached.realm;

    const realm = await this.fetchRealm(name);
    if (this.cache.size >= MAX_ENTRIES) this.cache.delete(this.cache.keys().next().value as string);
    this.cache.set(name, { realm, until: this.now() + (realm ? POSITIVE_TTL_MS : NEGATIVE_TTL_MS) });
    return realm;
  }

  private async fetchRealm(name: string): Promise<string | null> {
    const url = `${this.apiBaseUrl}/tenants/${encodeURIComponent(name)}?attribute=realm`;
    let response: Response;
    try {
      response = await this.fetchFn(url, {
        headers: { Accept: 'application/*+json' },
        signal: AbortSignal.timeout(LOOKUP_TIMEOUT_MS),
        redirect: 'error',
      });
    } catch {
      // Neither the URL nor the message: they may carry an internal address.
      this.log(`tenant directory: graal-api unreachable (${name})`);
      throw new TenantDirectoryUnavailable('graal-api unreachable');
    }
    if (response.status === 404) return null;
    if (response.status !== 200) {
      this.log(`tenant directory: graal-api answered ${response.status} (${name})`);
      throw new TenantDirectoryUnavailable(`graal-api answered ${response.status}`);
    }
    let body: unknown;
    try {
      body = await response.json();
    } catch {
      throw new TenantDirectoryUnavailable('unreadable graal-api response');
    }
    const { id, realm } = (typeof body === 'object' && body !== null ? body : {}) as Record<string, unknown>;
    // The returned tenant must be the requested one, with a non-empty realm: otherwise it is the response that is
    // wrong (a 200 from another route, an error page), not the tenant that is absent.
    if (id !== name || typeof realm !== 'string' || realm.trim() === '') {
      this.log(`tenant directory: unexpected graal-api response (${name})`);
      throw new TenantDirectoryUnavailable('unexpected graal-api response');
    }
    return realm;
  }
}
