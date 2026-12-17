// SPDX-License-Identifier: Apache-2.0
import type { ResolvedTheme } from '@graalsystems/theme';
import acmeRaw from '@graalsystems/themes/example/folder/theme.resolved.json?raw';
import { render, screen } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { clearDomainCache, clearRealmCache } from '@/auth/realm';
import { rememberTenant } from '@/auth/session';
import { prefetchDeploymentTheme, resetDeploymentTheme } from '@/features/branding/deployment-theme';
import { prefetchHostBrand } from '@/features/branding/host-brand';
import { resetRuntimeEnv } from '@/lib/env';
import { LoginPage } from './login-page';

const json = (body: unknown) =>
  new Response(JSON.stringify(body), { status: 200, headers: { 'Content-Type': 'application/json' } });

function reset() {
  clearDomainCache();
  clearRealmCache();
  resetDeploymentTheme();
  localStorage.clear();
  sessionStorage.clear();
  // Pas d'organisation par défaut dans env.js : ce qui est pré-rempli vient de la page.
  window.__GRAAL_ENV__ = { apiUrl: '/api', themeUrl: '/theme' };
  resetRuntimeEnv();
}

/** jsdom ne charge pas les feuilles de style : la feuille du thème « charge » aussitôt ajoutée. */
function stylesheetsLoad() {
  const observer = new MutationObserver((records) => {
    for (const record of records)
      for (const node of Array.from(record.addedNodes))
        if (node instanceof HTMLLinkElement && node.rel === 'stylesheet')
          queueMicrotask(() => node.dispatchEvent(new Event('load')));
  });
  observer.observe(document.head, { childList: true });
  return () => observer.disconnect();
}

// Le champ par son id : les tests ne chargent pas les traductions (le libellé y est la clé).
const tenantField = () => document.getElementById('tenant') as HTMLInputElement;

describe('page de connexion : organisation pré-remplie', () => {
  beforeEach(reset);
  afterEach(() => vi.restoreAllMocks());

  it('reprend l’organisation retenue par ce navigateur, même dans un nouvel onglet', () => {
    rememberTenant('energie-demo', 'energie-demo');
    sessionStorage.clear(); // un nouvel onglet : seule la mémoire du navigateur (localStorage) reste
    render(<LoginPage />);
    expect(tenantField().value).toBe('energie-demo');
  });

  it('l’organisation de l’URL (`?tenant=`) passe avant celle qui est retenue', () => {
    rememberTenant('energie-demo', 'energie-demo');
    render(<LoginPage defaultTenant="autre" />);
    expect(tenantField().value).toBe('autre');
  });

  it('sur le domaine personnalisé d’un locataire, c’est son organisation', async () => {
    rememberTenant('energie-demo', 'energie-demo');
    vi.spyOn(globalThis, 'fetch').mockResolvedValue(
      json({ id: 'client-a', realm: 'client-a', domain: 'data.client-a.com' }),
    );
    const location = vi.spyOn(window, 'location', 'get').mockReturnValue({
      ...window.location,
      hostname: 'data.client-a.com',
    } as Location);
    await prefetchHostBrand();
    render(<LoginPage />);
    expect(tenantField().value).toBe('client-a');
    location.mockRestore();
  });

  it('rien de retenu, pas de domaine, pas de défaut : le champ est vide', () => {
    render(<LoginPage />);
    expect(tenantField().value).toBe('');
  });
});

describe('page de connexion : marque du thème de déploiement', () => {
  let stop = () => undefined as void;
  beforeEach(reset);
  afterEach(() => {
    stop();
    vi.restoreAllMocks();
  });

  const acme = (): ResolvedTheme => JSON.parse(acmeRaw) as ResolvedTheme;

  it('un logo-symbole : le nom du produit s’écrit à côté, le logo devient décoratif', async () => {
    stop = stylesheetsLoad();
    vi.spyOn(globalThis, 'fetch').mockImplementation(() => Promise.resolve(json(acme())));
    await prefetchDeploymentTheme('/theme', 2500, () => Promise.resolve('symbol'));
    render(<LoginPage />);
    expect(screen.getByTestId('login-brand-name').textContent).toBe('Acme Data');
    expect(screen.getByTestId('login-brand-logo').getAttribute('alt')).toBe('');
  });

  it('un logotype : le logo seul, sans nom à côté (comme avant)', async () => {
    stop = stylesheetsLoad();
    vi.spyOn(globalThis, 'fetch').mockImplementation(() => Promise.resolve(json(acme())));
    await prefetchDeploymentTheme('/theme', 2500, () => Promise.resolve('logotype'));
    render(<LoginPage />);
    expect(screen.queryByTestId('login-brand-name')).toBeNull();
    expect(screen.getByTestId('login-brand-logo')).toBeTruthy();
  });
});
