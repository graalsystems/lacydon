// SPDX-License-Identifier: Apache-2.0
import { UserManager, WebStorageStateStore, type UserManagerSettings } from 'oidc-client-ts';
import { runtimeEnv } from '@/lib/env';

/** Dedicated routes of the flow: they must exist in the router AND in the client's redirectUris. */
export const CALLBACK_PATH = '/callback';
export const SILENT_CALLBACK_PATH = '/silent-callback';
export const LOGIN_PATH = '/login';

/**
 * One `UserManager` per realm (one Keycloak realm per tenant, see dev/keycloak/README.md §1).
 * The realm is only known after the public tenant → realm lookup, so managers are created on
 * demand and memoized: two tabs on two tenants keep two distinct sessions.
 */
const managers = new Map<string, UserManager>();

function origin(): string {
  return typeof window === 'undefined' ? 'http://localhost:5173' : window.location.origin;
}

export function oidcSettings(realm: string): UserManagerSettings {
  const env = runtimeEnv();
  return {
    authority: `${env.oidcBaseUrl.replace(/\/+$/, '')}/realms/${realm}`,
    client_id: env.oidcClientId,
    // `graal-ui` is PUBLIC: no client_secret. PKCE S256 is enforced on the realm side
    // (`pkce.code.challenge.method: S256`) and oidc-client-ts only emits S256 in code flow.
    redirect_uri: `${origin()}${CALLBACK_PATH}`,
    // Pitfall already met on another application: without a distinct silent_redirect_uri, the silent
    // renewal iframe reuses /callback, short-circuits the interactive signinRedirectCallback and
    // consumes the same PKCE code twice ("Code already used" on the Keycloak side, double login).
    silent_redirect_uri: `${origin()}${SILENT_CALLBACK_PATH}`,
    post_logout_redirect_uri: `${origin()}${LOGIN_PATH}`,
    response_type: 'code',
    scope: 'openid profile email',
    automaticSilentRenew: true,
    // Tokens in sessionStorage: they die with the tab, and are not shared between tabs.
    userStore: new WebStorageStateStore({ store: window.sessionStorage }),
    stateStore: new WebStorageStateStore({ store: window.sessionStorage }),
    // No check-session iframe: Keycloak 26 no longer serves it by default and it adds noise to the console.
    monitorSession: false,
    loadUserInfo: false,
  };
}

export function userManagerFor(realm: string): UserManager {
  const existing = managers.get(realm);
  if (existing) return existing;
  const manager = new UserManager(oidcSettings(realm));
  managers.set(realm, manager);
  return manager;
}

export function knownRealms(): string[] {
  return [...managers.keys()];
}

/** Tests only. */
export function resetUserManagers(): void {
  for (const manager of managers.values()) manager.stopSilentRenew();
  managers.clear();
}
