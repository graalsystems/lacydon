// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import { cachedDomain, clearDomainCache, clearRealmCache, lookupDomain, lookupRealm } from './realm';

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

describe('lookup tenant → realm', () => {
  beforeEach(() => {
    clearRealmCache();
    window.__GRAAL_ENV__ = { apiUrl: '/api' };
    resetRuntimeEnv();
  });
  afterEach(() => vi.restoreAllMocks());

  it('calls the public path of the contract, without a tenant header', async () => {
    const fetchMock = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValue(json({ id: 'energie-demo', name: 'Énergie', realm: 'energie-demo' }));
    await expect(lookupRealm('energie-demo')).resolves.toEqual({
      tenantId: 'energie-demo',
      realm: 'energie-demo',
      name: 'Énergie',
    });
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('/api/tenants/energie-demo?attribute=realm');
    expect(new Headers(init?.headers).has('X-Tenant')).toBe(false);
    expect(new Headers(init?.headers).has('Authorization')).toBe(false);
  });

  it('does not call the backend again for an already resolved tenant', async () => {
    const fetchMock = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValue(json({ id: 't', name: 't', realm: 'r' }));
    await lookupRealm('t');
    await lookupRealm('t');
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('surfaces a 404 as ApiError — that is what /login displays', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json({ code: 'tenant_not_found' }, 404));
    await expect(lookupRealm('unknown')).rejects.toBeInstanceOf(ApiError);
  });

  it('refuses a 200 without a realm: the tenant would be unusable', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json({ id: 't', name: 't' }));
    await expect(lookupRealm('t')).rejects.toBeInstanceOf(ApiError);
  });
});

describe('custom domain → tenant (F9.11)', () => {
  beforeEach(() => {
    clearRealmCache();
    clearDomainCache();
    window.__GRAAL_ENV__ = { apiUrl: '/api' };
    resetRuntimeEnv();
  });
  afterEach(() => vi.restoreAllMocks());

  it('resolves the host through the public route, with no tenant or token, and remembers the realm', async () => {
    const fetchMock = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValue(
        json({ id: 'energie-demo', realm: 'energie-demo-realm', domain: 'console.energie.example' }),
      );
    await expect(lookupDomain('Console.Energie.example')).resolves.toMatchObject({
      tenantId: 'energie-demo',
      realm: 'energie-demo-realm',
    });
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(url).toBe('/api/domains/console.energie.example');
    expect(new Headers(init?.headers).has('X-Tenant')).toBe(false);
    expect(new Headers(init?.headers).has('Authorization')).toBe(false);
    // The realm is known: the tenant → realm lookup does not go to the network again.
    await lookupRealm('energie-demo');
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('loopback, IP address or unknown domain: no tenant, the ordinary journey resumes', async () => {
    const fetchMock = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValue(json({ code: 'DOMAIN_NOT_FOUND', message: 'No tenant' }, 404));
    await expect(lookupDomain('localhost')).resolves.toBeUndefined();
    await expect(lookupDomain('127.0.0.1')).resolves.toBeUndefined();
    expect(fetchMock).not.toHaveBeenCalled();
    await expect(lookupDomain('graal.example')).resolves.toBeUndefined();
    await expect(lookupDomain('graal.example')).resolves.toBeUndefined();
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });
});

describe('lookup by domain — the public branding before sign-in', () => {
  beforeEach(() => {
    clearDomainCache();
    clearRealmCache();
    window.__GRAAL_ENV__ = { apiUrl: '/api' };
    resetRuntimeEnv();
  });
  afterEach(() => vi.restoreAllMocks());

  it('returns the branding: name, color, logo from the same host', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      json({
        id: 'energie-demo',
        realm: 'energie-demo',
        domain: 'data.client.com',
        brand: {
          brand_name: 'Énergie Démo',
          primary_color: `#${'0F766E'}`,
          logo_url: '/api/v1/brand/energie-demo/logo?v=0123456789abcdef',
        },
      }),
    );
    const found = await lookupDomain('data.client.com');
    expect(found?.brand).toEqual({
      brandName: 'Énergie Démo',
      primaryColor: `#${'0F766E'}`,
      logoUrl: '/api/v1/brand/energie-demo/logo?v=0123456789abcdef',
    });
    expect(cachedDomain('DATA.client.com')?.brand?.brandName).toBe('Énergie Démo');
  });

  it('discards a logo from another host, a malformed color; without branding: no brand', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      json({
        id: 't',
        realm: 'r',
        brand: { logo_url: 'https://evil.example/l.png', primary_color: 'teal' },
      }),
    );
    expect((await lookupDomain('a.client.com'))?.brand).toBeUndefined();
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json({ id: 't', realm: 'r' }));
    expect((await lookupDomain('b.client.com'))?.brand).toBeUndefined();
  });
});
