// SPDX-License-Identifier: Apache-2.0
import type { User } from 'oidc-client-ts';
import { authMode } from '@/lib/env';
import { CALLBACK_PATH, userManagerFor } from './oidc';
import {
  forgetTenant,
  initialsOf,
  lastTenant,
  publishSession,
  rememberTenant,
  setPendingSignIn,
  takePendingSignIn,
  type PendingSignIn,
  type Session,
} from './session';

export type CompletedSignIn = { session: Session; returnTo: string };

/**
 * Two implementations behind the same interface:
 *
 * - `oidcProvider` — the real flow: one `UserManager` per realm, code flow + PKCE S256,
 *   silent renewal, tokens in sessionStorage;
 * - `mockProvider` — no network, used when `GRAAL_MOCKS=1`. There is **no** startable
 *   `graal-api` or Keycloak in this repository for now: without it, no application route
 *   would be reachable, neither in development nor in the Playwright smoke tests.
 *
 * The choice is made by the runtime configuration, never at build time.
 */
type AuthProvider = {
  beginSignIn: (pending: PendingSignIn) => Promise<void>;
  /**
   * New INTERACTIVE sign-in, even if a session is open (`prompt=login`, `max_age=0`):
   * the returned token carries a fresh `auth_time`. Required by gestures that need a person
   * re-authenticated recently (decision on an agent approval, ADR 0080: less than 5 minutes).
   */
  reauthenticate: (pending: PendingSignIn) => Promise<void>;
  completeSignIn: () => Promise<CompletedSignIn>;
  completeSilentRenew: () => Promise<void>;
  restore: (tenantId: string, realm: string) => Promise<Session | null>;
  renew: (tenantId: string, realm: string) => Promise<Session | null>;
  signOut: (tenantId: string, realm: string) => Promise<void>;
  /**
   * Each token renewed IN THE BACKGROUND (`automaticSilentRenew`) is handed to `listener`.
   * Without this, the session keeps the copy of the sign-in token, which expires after
   * `accessTokenLifespan` (5 min by default): all following calls get a 401, while
   * oidc-client-ts already holds a fresh token. Measured on dev on 2026-09-28.
   */
  watchRenewals: (tenantId: string, realm: string, listener: (session: Session) => void) => () => void;
  /** PLATFORM administrator? See `isPlatformAdmin` below. */
  isPlatformAdmin: (session: Session) => boolean;
};

/**
 * Realm of platform administration (tenant `graal-admin`): `SharedConstants.ADMIN_REALM`
 * on the backend side. Every USER token issued by this realm is a platform administrator there
 * (`TenantBasedReactiveAuthenticationManagerResolver#getInternalAuthenticationForAdmin` sets
 * `isAdmin = true`, which `RbacService#isPlatformAdministrator` reads); no token from another realm
 * is. The console only opens user sessions: the realm is enough, without a request.
 */
export const PLATFORM_ADMIN_REALM = 'admin';

/**
 * Mocks only: `sessionStorage['graal.mock.tenants'] = 'forbidden'` simulates a user who
 * is NOT platform administrator — the MSW handler of `GET /tenants` then returns 403, and the
 * local provider declares them non-administrator. Without this flag, the fake user is one.
 */
export const MOCK_NOT_PLATFORM_ADMIN_KEY = 'graal.mock.tenants';

function sessionFromUser(tenantId: string, realm: string, user: User): Session {
  const profile = user.profile;
  const email = typeof profile.email === 'string' ? profile.email : '';
  const name =
    (typeof profile.name === 'string' && profile.name) ||
    (typeof profile.preferred_username === 'string' && profile.preferred_username) ||
    email ||
    tenantId;
  return {
    tenantId,
    realm,
    user: { id: profile.sub, name, email, initials: initialsOf(name, tenantId) },
    accessToken: user.access_token,
    expiresAt: user.expires_at ?? 0,
  };
}

const oidcProvider: AuthProvider = {
  beginSignIn: async (pending) => {
    setPendingSignIn(pending);
    await userManagerFor(pending.realm).signinRedirect({
      // `state` survives the Keycloak round trip: it is the authoritative source on return,
      // sessionStorage being only a safety net when the provider does not return the state.
      state: pending,
      // Platform administrator: Keycloak skips its screen and goes to the `admin` IdP of the
      // tenant realm (hidden from the login page, but reachable with the hint).
      ...(pending.idpHint ? { extraQueryParams: { kc_idp_hint: pending.idpHint } } : {}),
    });
  },

  reauthenticate: async (pending) => {
    setPendingSignIn(pending);
    // `prompt=login` forces the Keycloak login screen (the SSO session is not enough);
    // `max_age=0` requires an authentication later than the request: `auth_time` is therefore fresh.
    await userManagerFor(pending.realm).signinRedirect({ state: pending, prompt: 'login', max_age: 0 });
  },

  completeSignIn: async () => {
    const pending = takePendingSignIn();
    if (!pending) throw new Error('No sign-in in progress: /callback called outside the flow.');
    const user = await userManagerFor(pending.realm).signinRedirectCallback();
    const state = (user.state ?? pending) as PendingSignIn;
    const session = sessionFromUser(state.tenantId, state.realm, user);
    return { session, returnTo: state.returnTo };
  },

  completeSilentRenew: async () => {
    // Run in the hidden iframe: oidc-client-ts posts the result to the parent window,
    // there is nothing to render. The iframe shares the origin — hence the storage — of the
    // parent window: the current realm is already there, no need to put it back in the URL.
    const last = lastTenant();
    if (!last) throw new Error('Silent renewal without a session: no known realm.');
    await userManagerFor(last.realm).signinSilentCallback();
  },

  restore: async (tenantId, realm) => {
    const user = await userManagerFor(realm).getUser();
    if (!user || user.expired) return null;
    return sessionFromUser(tenantId, realm, user);
  },

  renew: async (tenantId, realm) => {
    const manager = userManagerFor(realm);
    // Without a refresh token, `signinSilent` would open a `prompt=none` iframe to Keycloak: the CSP
    // (`frame-src`) blocks it and `/silent-callback` refuses to be framed (`frame-ancestors 'none'`), hence two
    // console errors and ~10 s of waiting before /login (dev, 2026-11-08), without ever succeeding.
    // No renewable session → no session: /login.
    if (!(await manager.getUser())?.refresh_token) return null;
    const user = await manager.signinSilent();
    return user ? sessionFromUser(tenantId, realm, user) : null;
  },

  signOut: async (_tenantId, realm) => {
    const manager = userManagerFor(realm);
    // No more background renewal: if `signoutRedirect` fails (Keycloak
    // unreachable), the page stays displayed and must not start publishing tokens again.
    manager.stopSilentRenew();
    await manager.signoutRedirect();
  },

  watchRenewals: (tenantId, realm, listener) => {
    const events = userManagerFor(realm).events;
    const onLoaded = (user: User) => listener(sessionFromUser(tenantId, realm, user));
    events.addUserLoaded(onLoaded);
    return () => events.removeUserLoaded(onLoaded);
  },

  isPlatformAdmin: (session) => session.realm === PLATFORM_ADMIN_REALM,
};

// ---------------------------------------------------------------------------
// Local provider (GRAAL_MOCKS=1) — no network, same route journey.
// ---------------------------------------------------------------------------

const MOCK_KEY = 'graal.auth.mock';
const MOCK_TTL_SECONDS = 3_600;

function mockSession(tenantId: string, realm: string): Session {
  const name = 'Camille Martin';
  return {
    tenantId,
    realm,
    user: { name, email: `camille.martin@${tenantId}.example`, initials: initialsOf(name, tenantId) },
    accessToken: `mock.${tenantId}.${Math.floor(Date.now() / 1000)}`,
    expiresAt: Math.floor(Date.now() / 1000) + MOCK_TTL_SECONDS,
  };
}

function readMock(tenantId: string, ignoreExpiry = false): Session | null {
  try {
    const raw = window.sessionStorage.getItem(`${MOCK_KEY}.${tenantId}`);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as Session;
    return ignoreExpiry || parsed.expiresAt * 1000 > Date.now() ? parsed : null;
  } catch {
    return null;
  }
}

function writeMock(session: Session): void {
  try {
    window.sessionStorage.setItem(`${MOCK_KEY}.${session.tenantId}`, JSON.stringify(session));
  } catch {
    // storage unavailable: the session will not survive a reload
  }
}

const mockProvider: AuthProvider = {
  beginSignIn: async (pending) => {
    setPendingSignIn(pending);
    writeMock(mockSession(pending.tenantId, pending.realm));
    // Same journey as the real flow: we go back through /callback, which therefore remains tested.
    window.location.assign(CALLBACK_PATH);
    return Promise.resolve();
  },

  // Same journey as a sign-in: a NEW fake token (its timestamp stands in for `auth_time`
  // for the MSW approval handlers), then /callback, which reopens `returnTo`.
  reauthenticate: (pending) => {
    setPendingSignIn(pending);
    writeMock(mockSession(pending.tenantId, pending.realm));
    window.location.assign(CALLBACK_PATH);
    return Promise.resolve();
  },

  completeSignIn: async () => {
    const pending = takePendingSignIn();
    if (!pending) throw new Error('No sign-in in progress: /callback called outside the flow.');
    const session = readMock(pending.tenantId) ?? mockSession(pending.tenantId, pending.realm);
    writeMock(session);
    return Promise.resolve({ session, returnTo: pending.returnTo });
  },

  completeSilentRenew: () => Promise.resolve(),

  restore: (tenantId) => Promise.resolve(readMock(tenantId)),

  renew: (tenantId, realm) => {
    // Renewing is not signing in: without a trace of a previous sign-in, we return null
    // and the route guard redirects to /login — exactly what `signinSilent` does in OIDC.
    if (!readMock(tenantId, true)) return Promise.resolve(null);
    const session = mockSession(tenantId, realm);
    writeMock(session);
    return Promise.resolve(session);
  },

  signOut: (tenantId) => {
    try {
      window.sessionStorage.removeItem(`${MOCK_KEY}.${tenantId}`);
    } catch {
      // nothing to clean up
    }
    window.location.assign('/login');
    return Promise.resolve();
  },

  // Fake tokens live MOCK_TTL_SECONDS: nothing is renewed in the background.
  watchRenewals: () => () => undefined,

  isPlatformAdmin: () => {
    try {
      return window.sessionStorage.getItem(MOCK_NOT_PLATFORM_ADMIN_KEY) !== 'forbidden';
    } catch {
      return false;
    }
  },
};

export function authProvider(): AuthProvider {
  return authMode() === 'mock' ? mockProvider : oidcProvider;
}

// ---------------------------------------------------------------------------
// API public
// ---------------------------------------------------------------------------

/**
 * Is the session user a PLATFORM administrator? `GET /permissions` does not
 * carry it (it is `RbacService#isPlatformAdministrator`, outside the tenant RBAC), and asking
 * `GET /tenants` cost a 403 — hence a "Failed to load resource" error in the browser
 * console — on every screen of an ordinary user (observed on dev on 2026-10-15). So we
 * deduce it from the session, without a request. It is not a security boundary: the backend
 * refuses anyway (403); we fail closed (no session → no).
 */
export function isPlatformAdmin(session: Session | null): boolean {
  return session !== null && authProvider().isPlatformAdmin(session);
}

export async function beginSignIn(pending: PendingSignIn): Promise<void> {
  rememberTenant(pending.tenantId, pending.realm);
  await authProvider().beginSignIn(pending);
}

/** Sign in again EXPLICITLY (see `AuthProvider.reauthenticate`), then return to `returnTo`. */
export async function reauthenticate(pending: PendingSignIn): Promise<void> {
  rememberTenant(pending.tenantId, pending.realm);
  await authProvider().reauthenticate(pending);
}

/**
 * Memoized for the whole lifetime of the document: the authorization code can only be exchanged
 * ONCE (Keycloak refuses the second with "Code already used"). Yet React in strict mode
 * mounts, unmounts then remounts the effect of the /callback component — without this memoization, the
 * second execution would fail and the screen would show "connection interrompue" while the
 * sign-in succeeded. Same protection for a double render or a back navigation.
 */
let signInCompletion: Promise<CompletedSignIn> | null = null;

export function completeSignIn(): Promise<CompletedSignIn> {
  signInCompletion ??= authProvider()
    .completeSignIn()
    .then((completed) => {
      rememberTenant(completed.session.tenantId, completed.session.realm);
      publishSession(completed.session);
      return completed;
    })
    .catch((error: unknown) => {
      signInCompletion = null; // a failure must be replayable from /login
      throw error;
    });
  return signInCompletion;
}

export async function completeSilentRenew(): Promise<void> {
  await authProvider().completeSilentRenew();
}

export async function restoreSession(tenantId: string, realm: string): Promise<Session | null> {
  const session = await authProvider().restore(tenantId, realm);
  publishSession(session);
  return session;
}

/**
 * Shared renewal: several requests that get a 401 at the same time trigger only
 * one `signinSilent` (mutex taken from another OIDC application).
 */
let renewal: Promise<Session | null> | null = null;

export function renewSession(tenantId: string, realm: string): Promise<Session | null> {
  renewal ??= authProvider()
    .renew(tenantId, realm)
    .then((session) => {
      publishSession(session);
      return session;
    })
    .catch(() => null)
    .finally(() => {
      renewal = null;
    });
  return renewal;
}

export function watchRenewals(
  tenantId: string,
  realm: string,
  listener: (session: Session) => void,
): () => void {
  return authProvider().watchRenewals(tenantId, realm, listener);
}

export async function signOut(tenantId: string, realm: string): Promise<void> {
  publishSession(null);
  forgetTenant();
  await authProvider().signOut(tenantId, realm);
}
