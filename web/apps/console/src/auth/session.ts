// SPDX-License-Identifier: Apache-2.0
import { setAccessToken, setCurrentTenant } from '@graal/api';

/** Signed-in user, as displayed by the top bar and the user menu. */
export type SessionUser = {
  name: string;
  email: string;
  initials: string;
  /** `sub` of the token; absent from the local provider. */
  id?: string;
};

export type Session = {
  tenantId: string;
  realm: string;
  user: SessionUser;
  accessToken: string;
  /** Epoch in seconds, as given by oidc-client-ts `expires_at`. */
  expiresAt: number;
};

/** Sign-in in progress: set before the redirect, read back by /callback (a single tab). */
export type PendingSignIn = {
  tenantId: string;
  realm: string;
  returnTo: string;
  /**
   * Imposed Keycloak identity provider (`kc_idp_hint`). Only use: `admin`, the sign-in of a
   * platform administrator to a tenant with their account of the `admin` realm. A hint, not
   * a permission: the server checks through the broker's token exchange.
   */
  idpHint?: string;
};

const PENDING_KEY = 'graal.auth.pending';
export const LAST_TENANT_KEY = 'graal.auth.tenant';

function safeSession(): Storage | null {
  try {
    return window.sessionStorage;
  } catch {
    return null; // locked-down private browsing: the session will not survive a reload
  }
}

function safeLocal(): Storage | null {
  try {
    return window.localStorage;
  } catch {
    return null; // storage refused: the organization will simply not be remembered
  }
}

export function setPendingSignIn(pending: PendingSignIn): void {
  safeSession()?.setItem(PENDING_KEY, JSON.stringify(pending));
}

export function takePendingSignIn(): PendingSignIn | null {
  const store = safeSession();
  const raw = store?.getItem(PENDING_KEY);
  if (!raw) return null;
  store?.removeItem(PENDING_KEY);
  try {
    const parsed = JSON.parse(raw) as Partial<PendingSignIn>;
    if (typeof parsed.tenantId !== 'string' || typeof parsed.realm !== 'string') return null;
    const idpHint = typeof parsed.idpHint === 'string' && parsed.idpHint ? parsed.idpHint : undefined;
    return {
      tenantId: parsed.tenantId,
      realm: parsed.realm,
      returnTo: parsed.returnTo ?? '/',
      ...(idpHint ? { idpHint } : {}),
    };
  } catch {
    return null;
  }
}

/**
 * Last tenant used: used to resume the session on reload, and to prefill /login. In
 * `localStorage` (2026-12-17, owner's decision): the organization is remembered from one tab to another and
 * after a browser restart. It is only a public identifier (the tenant → realm lookup is
 * public); the TOKENS stay in `sessionStorage` (oidc.ts) and die with the tab. Sign-out
 * forgets it (`forgetTenant`).
 *
 * The tab also keeps ITS copy in `sessionStorage`, read first: two tabs signed in to two
 * organizations do not steal each other's tenant on reload; a new tab, which has no copy,
 * takes the last remembered organization.
 */
export function rememberTenant(tenantId: string, realm: string): void {
  const value = JSON.stringify({ tenantId, realm });
  safeLocal()?.setItem(LAST_TENANT_KEY, value);
  safeSession()?.setItem(LAST_TENANT_KEY, value);
}

export function lastTenant(): { tenantId: string; realm: string } | null {
  try {
    const raw = safeSession()?.getItem(LAST_TENANT_KEY) ?? safeLocal()?.getItem(LAST_TENANT_KEY);
    if (!raw) return null;
    const parsed = JSON.parse(raw) as { tenantId?: unknown; realm?: unknown };
    return typeof parsed.tenantId === 'string' && typeof parsed.realm === 'string'
      ? { tenantId: parsed.tenantId, realm: parsed.realm }
      : null;
  } catch {
    return null;
  }
}

export function forgetTenant(): void {
  safeLocal()?.removeItem(LAST_TENANT_KEY);
  safeSession()?.removeItem(LAST_TENANT_KEY);
  safeSession()?.removeItem(PENDING_KEY);
}

/** Two initials at most, regardless of case and accents. */
export function initialsOf(name: string, fallback: string): string {
  const parts = name
    .trim()
    .split(/[\s.'-]+/u)
    .filter(Boolean);
  const letters = parts.slice(0, 2).map((part) => [...part][0] ?? '');
  const result = letters.join('').toLocaleUpperCase();
  return result || [...fallback.toLocaleUpperCase()].slice(0, 2).join('');
}

/**
 * Publishes the session to @graal/api: the mutator then sets `X-Tenant` and `Authorization`
 * on every request. No caller touches these two headers.
 */
export function publishSession(session: Session | null): void {
  setCurrentTenant(session?.tenantId ?? '');
  setAccessToken(session?.accessToken ?? null);
}
