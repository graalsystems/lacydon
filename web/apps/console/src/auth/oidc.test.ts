// SPDX-License-Identifier: Apache-2.0
import { User } from 'oidc-client-ts';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import { authProvider } from './auth-service';
import { oidcSettings, resetUserManagers, userManagerFor } from './oidc';

describe('session of a signed-in person', () => {
  beforeEach(() => {
    resetUserManagers();
    window.__GRAAL_ENV__ = { oidcBaseUrl: 'http://localhost:8089', oidcClientId: 'graal-ui' };
    resetRuntimeEnv();
  });

  it('takes their id from the `sub` of the token', async () => {
    const expiresAt = Math.floor(Date.now() / 1000) + 300;
    vi.spyOn(userManagerFor('energie-demo'), 'getUser').mockResolvedValue(
      new User({
        access_token: 'token',
        token_type: 'Bearer',
        profile: { sub: 'b7c1', iss: 'http://localhost:8089', aud: 'graal-ui', exp: expiresAt, iat: 0 },
        expires_at: expiresAt,
      }),
    );
    const session = await authProvider().restore('energie-demo', 'energie-demo');
    expect(session?.user.id).toBe('b7c1');
  });
});

describe('configuration OIDC', () => {
  beforeEach(() => {
    resetUserManagers();
    window.__GRAAL_ENV__ = { oidcBaseUrl: 'http://localhost:8089/', oidcClientId: 'graal-ui' };
    resetRuntimeEnv();
  });

  it('points to the tenant realm, with the public client graal-ui', () => {
    const settings = oidcSettings('energie-demo');
    expect(settings.authority).toBe('http://localhost:8089/realms/energie-demo');
    expect(settings.client_id).toBe('graal-ui');
    expect(settings.response_type).toBe('code');
  });

  it('separates redirect_uri and silent_redirect_uri', () => {
    // Without this separation, the silent renewal iframe consumes a second time
    // the PKCE code of the interactive sign-in ("Code already used").
    const settings = oidcSettings('energie-demo');
    expect(settings.redirect_uri).toMatch(/\/callback$/);
    expect(settings.silent_redirect_uri).toMatch(/\/silent-callback$/);
    expect(settings.redirect_uri).not.toBe(settings.silent_redirect_uri);
  });

  it('renews silently and persists nothing beyond the tab', () => {
    const settings = oidcSettings('energie-demo');
    expect(settings.automaticSilentRenew).toBe(true);
    // sessionStorage: tokens die with the tab.
    settings.userStore?.set('probe', 'value');
    expect(window.sessionStorage.getItem('oidc.probe')).toBe('value');
    expect(window.localStorage.length).toBe(0);
  });

  it('keeps one UserManager per realm, and only one', () => {
    const first = userManagerFor('energie-demo');
    expect(userManagerFor('energie-demo')).toBe(first);
    expect(userManagerFor('northern-council')).not.toBe(first);
  });

  it('does not open a prompt=none iframe without a refresh token', async () => {
    // The iframe to Keycloak is refused by the console CSP: attempting it cost two console errors
    // and ~10 s of waiting before /login, for a tenant without a session (dev, 2026-11-08).
    window.__GRAAL_ENV__ = { oidcBaseUrl: 'http://localhost:8089/', oidcClientId: 'graal-ui', auth: 'oidc' };
    resetRuntimeEnv();
    const manager = userManagerFor('operator');
    const silent = vi.spyOn(manager, 'signinSilent').mockResolvedValue(null);
    const getUser = vi.spyOn(manager, 'getUser').mockResolvedValue(null);
    await expect(authProvider().renew('operator', 'operator')).resolves.toBeNull();
    expect(silent).not.toHaveBeenCalled();

    getUser.mockResolvedValue({ refresh_token: 'r' } as Awaited<ReturnType<typeof manager.getUser>>);
    await authProvider().renew('operator', 'operator');
    expect(silent).toHaveBeenCalledOnce();
  });
});
