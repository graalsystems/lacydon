// SPDX-License-Identifier: Apache-2.0
import { render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { clearDomainCache, clearRealmCache } from '@/auth/realm';
import { LoginPage } from '@/features/auth/login-page';
import { resetRuntimeEnv } from '@/lib/env';
import { applyPublicBrand, BRAND_ICON_ATTRIBUTE, DEFAULT_TITLE, prefetchHostBrand } from './host-brand';
import { BRANDED_TOKEN } from './use-branding';

const json = (body: unknown, status = 200) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
const TEAL = `#${'0F766E'}`;
const BRAND = {
  id: 'energie-demo',
  realm: 'energie-demo',
  domain: 'data.client.com',
  brand: {
    brand_name: 'Énergie Démo',
    primary_color: TEAL,
    logo_url: '/api/v1/brand/energie-demo/logo?v=0123456789abcdef',
  },
};

function reset() {
  clearDomainCache();
  clearRealmCache();
  document.title = DEFAULT_TITLE;
  document.documentElement.style.removeProperty(BRANDED_TOKEN);
  document.head.querySelectorAll('link[rel="icon"]').forEach((node) => node.remove());
  window.__GRAAL_ENV__ = { apiUrl: '/api' };
  resetRuntimeEnv();
}

describe('branding before sign-in (custom domain)', () => {
  beforeEach(reset);
  afterEach(() => vi.restoreAllMocks());

  it('applies color, title and favicon from preloading, before any rendering', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(BRAND));
    await prefetchHostBrand('data.client.com');
    expect(document.documentElement.style.getPropertyValue(BRANDED_TOKEN)).toBe(TEAL);
    expect(document.title).toBe('Énergie Démo');
    const icon = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
    expect(icon?.getAttribute('href')).toBe('/api/v1/brand/energie-demo/logo?v=0123456789abcdef');
    expect(icon?.hasAttribute(BRAND_ICON_ATTRIBUTE)).toBe(true);
  });

  it('makes no call on an ordinary host (localhost, IP) and keeps the graal branding', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch');
    await prefetchHostBrand('localhost');
    await prefetchHostBrand('192.168.1.10');
    expect(fetchMock).not.toHaveBeenCalled();
    expect(document.title).toBe(DEFAULT_TITLE);
  });

  it('an API that does not answer holds up the page at most timeoutMs, then renders the graal branding', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(
      (_url, init) =>
        new Promise((_resolve, reject) => {
          init?.signal?.addEventListener('abort', () => reject(new DOMException('abort', 'AbortError')));
        }),
    );
    await expect(prefetchHostBrand('lent.client.com', 20)).resolves.toBeUndefined();
    expect(document.title).toBe(DEFAULT_TITLE);
  });

  it('applyPublicBrand(undefined) restores the graal branding', () => {
    applyPublicBrand({ brandName: 'X', primaryColor: TEAL });
    applyPublicBrand(undefined);
    expect(document.title).toBe(DEFAULT_TITLE);
    expect(document.documentElement.style.getPropertyValue(BRANDED_TOKEN)).toBe('');
  });

  it('the login page shows the tenant’s logo and name, not the graal mark', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(BRAND));
    // jsdom: the window's host is "localhost"; we load the cache under that host.
    const spy = vi.spyOn(window, 'location', 'get').mockReturnValue({
      ...window.location,
      hostname: 'data.client.com',
    } as Location);
    await prefetchHostBrand();
    render(<LoginPage />);
    const logo = screen.getByTestId('login-brand-logo');
    expect(logo.getAttribute('src')).toBe('/api/v1/brand/energie-demo/logo?v=0123456789abcdef');
    expect(logo.getAttribute('alt')).toBe('Énergie Démo');
    spy.mockRestore();
  });

  it('without branding, the login page keeps the graal mark', () => {
    render(<LoginPage />);
    expect(screen.queryByTestId('login-brand-logo')).toBeNull();
    expect(screen.queryByTestId('login-brand-name')).toBeNull();
  });
});
