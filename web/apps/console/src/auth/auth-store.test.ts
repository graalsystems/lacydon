// SPDX-License-Identifier: Apache-2.0
import { getAccessToken } from '@graal/api';
import { User } from 'oidc-client-ts';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import { ensureSession, getSession, resetAuthStore, setSession, signOut } from './auth-store';
import { resetUserManagers, userManagerFor } from './oidc';
import { rememberTenant, type Session } from './session';

const TENANT = 'energie-demo';
const REALM = 'energie-demo-realm';
const now = () => Math.floor(Date.now() / 1000);

const session = (accessToken: string, expiresAt: number): Session => ({
  tenantId: TENANT,
  realm: REALM,
  user: { name: 'Claire', email: 'claire@example.org', initials: 'C' },
  accessToken,
  expiresAt,
});

const oidcUser = (accessToken: string, expiresAt: number) =>
  new User({
    access_token: accessToken,
    token_type: 'Bearer',
    profile: { sub: 'claire', iss: 'http://localhost:8089', aud: 'graal-ui', exp: expiresAt, iat: now() },
    expires_at: expiresAt,
  });

describe('current session and renewal', () => {
  beforeEach(() => {
    sessionStorage.clear();
    resetAuthStore();
    resetUserManagers();
    window.__GRAAL_ENV__ = { oidcBaseUrl: 'http://localhost:8089', oidcClientId: 'graal-ui' };
    resetRuntimeEnv();
    setSession(null);
  });

  it('republishes the token renewed in the background to the session AND to @graal/api', async () => {
    // Measured on dev on 2026-09-28: oidc-client-ts renewed, the console kept the copy
    // of the sign-in token, and everything turned into 401 after 5 minutes.
    setSession(session('login-token', now() + 300));
    expect(getAccessToken()).toBe('login-token');

    await userManagerFor(REALM).events.load(oidcUser('renewed-token', now() + 600));

    expect(getAccessToken()).toBe('renewed-token');
    expect(getSession()?.accessToken).toBe('renewed-token');
    expect(getSession()?.tenantId).toBe(TENANT);
  });

  it('unsubscribes on sign-out: a late renewal does not revive the session', async () => {
    // The REAL sign-out path, with a `signoutRedirect` that fails (Keycloak
    // unreachable): the page stays displayed, and nothing must publish a token again.
    const manager = userManagerFor(REALM);
    vi.spyOn(manager, 'signoutRedirect').mockRejectedValue(new Error('Keycloak unreachable'));
    const stop = vi.spyOn(manager, 'stopSilentRenew');
    setSession(session('login-token', now() + 300));

    await expect(signOut(TENANT, REALM)).rejects.toThrow('Keycloak unreachable');
    await manager.events.load(oidcUser('late-token', now() + 600));

    expect(stop).toHaveBeenCalled();
    expect(getSession()).toBeNull();
    expect(getAccessToken()).toBeNull();
  });

  it('cuts the subscription to the old realm when the session changes tenant', async () => {
    const other: Session = {
      ...session('token-b', now() + 300),
      tenantId: 'northern-council',
      realm: 'nord',
    };
    setSession(session('token-a', now() + 300));
    setSession(other);

    await userManagerFor(REALM).events.load(oidcUser('token-a-renewed', now() + 600));

    expect(getAccessToken()).toBe('token-b');
    expect(getSession()?.tenantId).toBe('northern-council');
  });

  it('treats a session less than 30 s from its end as expired', async () => {
    rememberTenant(TENANT, REALM);
    await userManagerFor(REALM).storeUser(oidcUser('store-token', now() + 600));
    setSession(session('almost-dead-token', now() + 10));

    expect((await ensureSession(TENANT))?.accessToken).toBe('store-token');
  });

  it('does not return an expired session: it is restored from the OIDC store', async () => {
    rememberTenant(TENANT, REALM);
    await userManagerFor(REALM).storeUser(oidcUser('store-token', now() + 600));
    setSession(session('dead-token', now() - 1));

    const restored = await ensureSession(TENANT);

    expect(restored?.accessToken).toBe('store-token');
    expect(getAccessToken()).toBe('store-token');
  });

  it('returns a still-valid session as is, without reading the store again', async () => {
    const valid = session('valid-token', now() + 300);
    setSession(valid);

    expect(await ensureSession(TENANT)).toBe(valid);
  });
});
