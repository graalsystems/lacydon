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

describe('session courante et renouvellement', () => {
  beforeEach(() => {
    sessionStorage.clear();
    resetAuthStore();
    resetUserManagers();
    window.__GRAAL_ENV__ = { oidcBaseUrl: 'http://localhost:8089', oidcClientId: 'graal-ui' };
    resetRuntimeEnv();
    setSession(null);
  });

  it('republie le jeton renouvelé en arrière-plan vers la session ET vers @graal/api', async () => {
    // Mesuré sur dev le 2026-09-28 : oidc-client-ts renouvelait, la console gardait la copie
    // du jeton de la connexion, et tout passait en 401 au bout de 5 minutes.
    setSession(session('jeton-de-connexion', now() + 300));
    expect(getAccessToken()).toBe('jeton-de-connexion');

    await userManagerFor(REALM).events.load(oidcUser('jeton-renouvele', now() + 600));

    expect(getAccessToken()).toBe('jeton-renouvele');
    expect(getSession()?.accessToken).toBe('jeton-renouvele');
    expect(getSession()?.tenantId).toBe(TENANT);
  });

  it('se désabonne à la déconnexion : un renouvellement tardif ne ressuscite pas la session', async () => {
    // Le VRAI chemin de la déconnexion, avec un `signoutRedirect` qui échoue (Keycloak
    // injoignable) : la page reste affichée, et rien ne doit republier de jeton.
    const manager = userManagerFor(REALM);
    vi.spyOn(manager, 'signoutRedirect').mockRejectedValue(new Error('Keycloak injoignable'));
    const stop = vi.spyOn(manager, 'stopSilentRenew');
    setSession(session('jeton-de-connexion', now() + 300));

    await expect(signOut(TENANT, REALM)).rejects.toThrow('Keycloak injoignable');
    await manager.events.load(oidcUser('jeton-tardif', now() + 600));

    expect(stop).toHaveBeenCalled();
    expect(getSession()).toBeNull();
    expect(getAccessToken()).toBeNull();
  });

  it('coupe l’abonnement de l’ancien realm quand la session change de locataire', async () => {
    const other: Session = {
      ...session('jeton-b', now() + 300),
      tenantId: 'collectivite-nord',
      realm: 'nord',
    };
    setSession(session('jeton-a', now() + 300));
    setSession(other);

    await userManagerFor(REALM).events.load(oidcUser('jeton-a-renouvele', now() + 600));

    expect(getAccessToken()).toBe('jeton-b');
    expect(getSession()?.tenantId).toBe('collectivite-nord');
  });

  it('traite comme expirée une session à moins de 30 s de sa fin', async () => {
    rememberTenant(TENANT, REALM);
    await userManagerFor(REALM).storeUser(oidcUser('jeton-du-magasin', now() + 600));
    setSession(session('jeton-presque-mort', now() + 10));

    expect((await ensureSession(TENANT))?.accessToken).toBe('jeton-du-magasin');
  });

  it('ne rend pas une session expirée : elle est restaurée depuis le magasin OIDC', async () => {
    rememberTenant(TENANT, REALM);
    await userManagerFor(REALM).storeUser(oidcUser('jeton-du-magasin', now() + 600));
    setSession(session('jeton-mort', now() - 1));

    const restored = await ensureSession(TENANT);

    expect(restored?.accessToken).toBe('jeton-du-magasin');
    expect(getAccessToken()).toBe('jeton-du-magasin');
  });

  it('rend telle quelle une session encore valide, sans relire le magasin', async () => {
    const valid = session('jeton-valide', now() + 300);
    setSession(valid);

    expect(await ensureSession(TENANT)).toBe(valid);
  });
});
