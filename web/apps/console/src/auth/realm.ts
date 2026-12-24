// SPDX-License-Identifier: Apache-2.0
import { ACCEPT_JSON, ApiError } from '@graal/api';
import { BRAND_NAME_MAX, isHexColor, isSameOriginLogo } from '@/features/branding/style-api';
import { runtimeEnv } from '@/lib/env';

/**
 * Public `tenant → realm` lookup.
 *
 * `GET /tenants/{tenantId}?attribute=realm` is the **only** contract operation that does not carry
 * `X-Tenant`: it is called before any authentication, to know which Keycloak realm to
 * query (one realm per tenant, see dev/keycloak/README.md §1). The realm is therefore never a
 * build variable.
 *
 * The path already carries a query string in the key: we preserve it (same defect as the 9 paths
 * handled by `normalizeUrl` in @graal/api).
 */
export type TenantRealm = { tenantId: string; realm: string; name: string };

/** The public brand of a custom domain (before sign-in): never anything sensitive. */
export type PublicBrand = { brandName?: string; primaryColor?: string; logoUrl?: string };
export type DomainTenant = TenantRealm & { brand?: PublicBrand };

const cache = new Map<string, TenantRealm>();

export function cachedRealm(tenantId: string): TenantRealm | undefined {
  return cache.get(tenantId);
}

export function rememberRealm(entry: TenantRealm): void {
  cache.set(entry.tenantId, entry);
}

export function clearRealmCache(): void {
  cache.clear();
}

export async function lookupRealm(tenantId: string, signal?: AbortSignal): Promise<TenantRealm> {
  const known = cache.get(tenantId);
  if (known) return known;

  const base = runtimeEnv().apiUrl.replace(/\/+$/, '');
  const response = await fetch(`${base}/tenants/${encodeURIComponent(tenantId)}?attribute=realm`, {
    // `application/json` is not considered compatible with the backend's vnd media types: see
    // `ACCEPT_JSON` in @graal/api (measured: 404 on routes with an `accept` predicate).
    headers: { Accept: ACCEPT_JSON },
    credentials: 'omit',
    ...(signal ? { signal } : {}),
  });

  const text = response.status === 204 ? '' : await response.text();
  const payload: unknown = text ? (JSON.parse(text) as unknown) : undefined;
  if (!response.ok) throw new ApiError(response.status, payload);

  const realm = (payload as { realm?: unknown } | undefined)?.realm;
  if (typeof realm !== 'string' || realm.length === 0) {
    // The contract makes `realm` mandatory nowhere: a 200 without realm is an unusable tenant.
    throw new ApiError(response.status, payload, 'realm missing from the lookup response');
  }
  const name = (payload as { name?: unknown }).name;
  const entry: TenantRealm = {
    tenantId,
    realm,
    name: typeof name === 'string' && name.length > 0 ? name : tenantId,
  };
  cache.set(tenantId, entry);
  return entry;
}

/**
 * F9.11 (2026-10-11): the console served on a tenant's custom domain deduces the tenant from it
 * — `GET /domains/{host}` (public, like the lookup above). `undefined`: no tenant
 * declares this host (404), or the host is not a domain name (loopback, IP address) — the
 * console then keeps its ordinary journey (last tenant, otherwise /login).
 */
const domainCache = new Map<string, DomainTenant | null>();

/** Synchronous read of the cache (filled before the first render by `prefetchHostBrand`). */
export const cachedDomain = (host: string): DomainTenant | undefined =>
  domainCache.get(host.toLowerCase()) ?? undefined;

export function clearDomainCache(): void {
  domainCache.clear();
}

const isDomainName = (host: string) =>
  host.includes('.') && !/^[0-9.]+$/u.test(host) && !host.includes(':') && host !== 'localhost';

export async function lookupDomain(host: string, signal?: AbortSignal): Promise<DomainTenant | undefined> {
  const name = host.toLowerCase();
  if (!isDomainName(name)) return undefined;
  if (domainCache.has(name)) return domainCache.get(name) ?? undefined;
  const base = runtimeEnv().apiUrl.replace(/\/+$/, '');
  let response: Response;
  try {
    response = await fetch(`${base}/domains/${encodeURIComponent(name)}`, {
      headers: { Accept: 'application/json' },
      credentials: 'omit',
      ...(signal ? { signal } : {}),
    });
  } catch {
    return undefined;
  }
  if (!response.ok) {
    if (response.status === 404) domainCache.set(name, null);
    return undefined;
  }
  const payload = (await response.json()) as { id?: unknown; realm?: unknown; brand?: unknown };
  if (typeof payload.id !== 'string' || typeof payload.realm !== 'string') return undefined;
  const brand = parseBrand(payload.brand);
  const entry: DomainTenant = {
    tenantId: payload.id,
    realm: payload.realm,
    name: payload.id,
    ...(brand ? { brand } : {}),
  };
  domainCache.set(name, entry);
  rememberRealm({ tenantId: entry.tenantId, realm: entry.realm, name: entry.name });
  return entry;
}

/** The same rules as `brandingOf`: a malformed value, or a logo from another host, is discarded. */
function parseBrand(raw: unknown): PublicBrand | undefined {
  if (typeof raw !== 'object' || raw === null) return undefined;
  const source = raw as Record<string, unknown>;
  const text = (key: string) => (typeof source[key] === 'string' ? (source[key] as string).trim() : '');
  const brandName = text('brand_name');
  const primaryColor = text('primary_color');
  const logoUrl = text('logo_url');
  const brand: PublicBrand = {
    ...(brandName && brandName.length <= BRAND_NAME_MAX ? { brandName } : {}),
    ...(primaryColor && isHexColor(primaryColor) ? { primaryColor } : {}),
    ...(logoUrl && isSameOriginLogo(logoUrl) ? { logoUrl } : {}),
  };
  return Object.keys(brand).length > 0 ? brand : undefined;
}
