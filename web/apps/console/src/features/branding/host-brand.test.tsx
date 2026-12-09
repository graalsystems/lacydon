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

describe('marque avant la connexion (domaine personnalisé)', () => {
  beforeEach(reset);
  afterEach(() => vi.restoreAllMocks());

  it('applique couleur, titre et favicon dès le préchargement, avant tout rendu', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(BRAND));
    await prefetchHostBrand('data.client.com');
    expect(document.documentElement.style.getPropertyValue(BRANDED_TOKEN)).toBe(TEAL);
    expect(document.title).toBe('Énergie Démo');
    const icon = document.querySelector<HTMLLinkElement>('link[rel="icon"]');
    expect(icon?.getAttribute('href')).toBe('/api/v1/brand/energie-demo/logo?v=0123456789abcdef');
    expect(icon?.hasAttribute(BRAND_ICON_ATTRIBUTE)).toBe(true);
  });

  it('ne fait aucun appel sur un hôte ordinaire (localhost, IP) et garde la marque graal', async () => {
    const fetchMock = vi.spyOn(globalThis, 'fetch');
    await prefetchHostBrand('localhost');
    await prefetchHostBrand('192.168.1.10');
    expect(fetchMock).not.toHaveBeenCalled();
    expect(document.title).toBe(DEFAULT_TITLE);
  });

  it('une API qui ne répond pas retient la page au plus timeoutMs, puis rend la marque graal', async () => {
    vi.spyOn(globalThis, 'fetch').mockImplementation(
      (_url, init) =>
        new Promise((_resolve, reject) => {
          init?.signal?.addEventListener('abort', () => reject(new DOMException('abort', 'AbortError')));
        }),
    );
    await expect(prefetchHostBrand('lent.client.com', 20)).resolves.toBeUndefined();
    expect(document.title).toBe(DEFAULT_TITLE);
  });

  it('applyPublicBrand(undefined) remet la marque graal', () => {
    applyPublicBrand({ brandName: 'X', primaryColor: TEAL });
    applyPublicBrand(undefined);
    expect(document.title).toBe(DEFAULT_TITLE);
    expect(document.documentElement.style.getPropertyValue(BRANDED_TOKEN)).toBe('');
  });

  it('la page de connexion montre le logo et le nom du locataire, pas le sigle graal', async () => {
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(json(BRAND));
    // jsdom : l'hôte de la fenêtre est « localhost » ; on charge le cache sous cet hôte.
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

  it('sans marque, la page de connexion garde le sigle graal', () => {
    render(<LoginPage />);
    expect(screen.queryByTestId('login-brand-logo')).toBeNull();
    expect(screen.queryByTestId('login-brand-name')).toBeNull();
  });
});
