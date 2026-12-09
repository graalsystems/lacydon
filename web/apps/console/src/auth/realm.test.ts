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

  it('appelle le chemin public du contrat, sans en-tête de tenant', async () => {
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

  it('ne rappelle pas le backend pour un tenant déjà résolu', async () => {
    const fetchMock = vi
      .spyOn(globalThis, 'fetch')
      .mockResolvedValue(json({ id: 't', name: 't', realm: 'r' }));
    await lookupRealm('t');
    await lookupRealm('t');
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('remonte un 404 en ApiError — c’est ce que /login affiche', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json({ code: 'tenant_not_found' }, 404));
    await expect(lookupRealm('inconnu')).rejects.toBeInstanceOf(ApiError);
  });

  it('refuse un 200 sans realm : le tenant serait inutilisable', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json({ id: 't', name: 't' }));
    await expect(lookupRealm('t')).rejects.toBeInstanceOf(ApiError);
  });
});

describe('domaine personnalisé → locataire (F9.11)', () => {
  beforeEach(() => {
    clearRealmCache();
    clearDomainCache();
    window.__GRAAL_ENV__ = { apiUrl: '/api' };
    resetRuntimeEnv();
  });
  afterEach(() => vi.restoreAllMocks());

  it('résout l’hôte par la route publique, sans tenant ni jeton, et retient le realm', async () => {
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
    // Le realm est connu : le lookup tenant → realm ne repart pas au réseau.
    await lookupRealm('energie-demo');
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('boucle locale, adresse IP ou domaine inconnu : pas de locataire, le parcours ordinaire reprend', async () => {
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

describe('lookup par domaine — la marque publique avant la connexion', () => {
  beforeEach(() => {
    clearDomainCache();
    clearRealmCache();
    window.__GRAAL_ENV__ = { apiUrl: '/api' };
    resetRuntimeEnv();
  });
  afterEach(() => vi.restoreAllMocks());

  it('rend la marque : nom, couleur, logo du même hôte', async () => {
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

  it('écarte un logo d’un autre hôte, une couleur mal formée ; sans marque : pas de brand', async () => {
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
