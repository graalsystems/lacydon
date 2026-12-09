// SPDX-License-Identifier: Apache-2.0
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import { authProvider } from './auth-service';
import { oidcSettings, resetUserManagers, userManagerFor } from './oidc';

describe('configuration OIDC', () => {
  beforeEach(() => {
    resetUserManagers();
    window.__GRAAL_ENV__ = { oidcBaseUrl: 'http://localhost:8089/', oidcClientId: 'graal-ui' };
    resetRuntimeEnv();
  });

  it('pointe sur le realm du tenant, avec le client public graal-ui', () => {
    const settings = oidcSettings('energie-demo');
    expect(settings.authority).toBe('http://localhost:8089/realms/energie-demo');
    expect(settings.client_id).toBe('graal-ui');
    expect(settings.response_type).toBe('code');
  });

  it('sépare redirect_uri et silent_redirect_uri', () => {
    // Sans cette séparation, l'iframe de renouvellement silencieux consomme une seconde fois
    // le code PKCE de la connexion interactive (« Code already used »).
    const settings = oidcSettings('energie-demo');
    expect(settings.redirect_uri).toMatch(/\/callback$/);
    expect(settings.silent_redirect_uri).toMatch(/\/silent-callback$/);
    expect(settings.redirect_uri).not.toBe(settings.silent_redirect_uri);
  });

  it('renouvelle en silence et ne persiste rien au-delà de l’onglet', () => {
    const settings = oidcSettings('energie-demo');
    expect(settings.automaticSilentRenew).toBe(true);
    // sessionStorage : les jetons meurent avec l'onglet.
    settings.userStore?.set('sonde', 'valeur');
    expect(window.sessionStorage.getItem('oidc.sonde')).toBe('valeur');
    expect(window.localStorage.length).toBe(0);
  });

  it('garde un UserManager par realm, et un seul', () => {
    const first = userManagerFor('energie-demo');
    expect(userManagerFor('energie-demo')).toBe(first);
    expect(userManagerFor('collectivite-nord')).not.toBe(first);
  });

  it('n’ouvre pas d’iframe prompt=none sans jeton de rafraîchissement', async () => {
    // L'iframe vers Keycloak est refusée par la CSP de la console : la tenter coûtait deux erreurs en
    // console et ~10 s d'attente avant /login, pour un tenant sans session (dev, 2026-11-08).
    window.__GRAAL_ENV__ = { oidcBaseUrl: 'http://localhost:8089/', oidcClientId: 'graal-ui', auth: 'oidc' };
    resetRuntimeEnv();
    const manager = userManagerFor('operateur');
    const silent = vi.spyOn(manager, 'signinSilent').mockResolvedValue(null);
    const getUser = vi.spyOn(manager, 'getUser').mockResolvedValue(null);
    await expect(authProvider().renew('operateur', 'operateur')).resolves.toBeNull();
    expect(silent).not.toHaveBeenCalled();

    getUser.mockResolvedValue({ refresh_token: 'r' } as Awaited<ReturnType<typeof manager.getUser>>);
    await authProvider().renew('operateur', 'operateur');
    expect(silent).toHaveBeenCalledOnce();
  });
});
