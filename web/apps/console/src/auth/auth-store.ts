// SPDX-License-Identifier: Apache-2.0
import { useSyncExternalStore } from 'react';
import { restoreSession, renewSession, signOut as providerSignOut, watchRenewals } from './auth-service';
import { cachedRealm, lookupRealm, rememberRealm } from './realm';
import { lastTenant, publishSession, type Session } from './session';

/**
 * Current session, outside React: the TanStack route guards (`beforeLoad`) run before
 * any render and cannot read a context. `useSession()` is only a view of this store.
 */
let current: Session | null = null;
const listeners = new Set<() => void>();

function emit(): void {
  for (const listener of listeners) listener();
}

export function getSession(): Session | null {
  return current;
}

/** Subscription to the background renewals of the current session, and its key. */
let unwatch: (() => void) | null = null;
let watchedKey = '';

function watch(session: Session | null): void {
  const key = session ? `${session.tenantId}/${session.realm}` : '';
  if (key === watchedKey) return;
  unwatch?.();
  // Key guard: a renewal only publishes if it STILL belongs to the current subscription,
  // whatever the order in which oidc-client-ts emits and we unsubscribe.
  unwatch = session
    ? watchRenewals(session.tenantId, session.realm, (renewed) => {
        if (watchedKey === key) setSession(renewed);
      })
    : null;
  watchedKey = key;
}

export function setSession(session: Session | null): void {
  if (current === session) return;
  current = session;
  publishSession(session);
  watch(session);
  emit();
}

/** Margin before `exp`: a token 2 s from its end would pass the guard then get a 401. */
const EXPIRY_MARGIN_SECONDS = 30;

/** `expiresAt` is in seconds (`exp` claim); 0 = unknown, treated as expired. */
const isExpired = (session: Session): boolean =>
  (session.expiresAt - EXPIRY_MARGIN_SECONDS) * 1000 <= Date.now();

function subscribe(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function useSession(): Session | null {
  return useSyncExternalStore(subscribe, getSession, getSession);
}

/** A single restore in flight per tenant: the layout and its children share it. */
const inflight = new Map<string, Promise<Session | null>>();

/**
 * Resolves `tenant → realm` (public lookup, cached) then tries to restore the session
 * stored for this realm. Returns `null` when we must go through /login — this is the only
 * verdict the route guards rely on.
 */
export async function ensureSession(tenantId: string): Promise<Session | null> {
  // An expired session is no longer "the current session": without this test, the route guards
  // let a dead token through, and every screen opened after 5 minutes returned 401s.
  if (current?.tenantId === tenantId && !isExpired(current)) return current;

  const pending = inflight.get(tenantId);
  if (pending) return pending;

  const promise = (async () => {
    const known = cachedRealm(tenantId) ?? (lastTenant()?.tenantId === tenantId ? lastTenant() : null);
    let realm = known?.realm;
    if (!realm) {
      try {
        realm = (await lookupRealm(tenantId)).realm;
      } catch {
        return null; // unknown tenant (404) or unreachable API: /login will say it again properly
      }
    } else {
      rememberRealm({ tenantId, realm, name: tenantId });
    }
    const session = (await restoreSession(tenantId, realm)) ?? (await renewSession(tenantId, realm));
    setSession(session);
    return session;
  })().finally(() => inflight.delete(tenantId));

  inflight.set(tenantId, promise);
  return promise;
}

/**
 * Sign-out: THROUGH the store, to cut the renewal subscription before leaving the
 * page. Without this, a renewal in flight republished `Authorization` after sign-out.
 */
export async function signOut(tenantId: string, realm: string): Promise<void> {
  setSession(null);
  await providerSignOut(tenantId, realm);
}

/** Tests only. */
export function resetAuthStore(): void {
  unwatch?.();
  unwatch = null;
  watchedKey = '';
  current = null;
  inflight.clear();
  listeners.clear();
}
