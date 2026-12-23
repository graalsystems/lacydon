// SPDX-License-Identifier: Apache-2.0
import { beforeEach, describe, expect, it } from 'vitest';
import {
  forgetTenant,
  initialsOf,
  LAST_TENANT_KEY,
  lastTenant,
  rememberTenant,
  setPendingSignIn,
  takePendingSignIn,
} from './session';

describe('session', () => {
  beforeEach(() => {
    sessionStorage.clear();
    localStorage.clear();
  });

  it('computes initials over two words, accents included', () => {
    expect(initialsOf('Camille Martin', 'x')).toBe('CM');
    expect(initialsOf('Inès Moreau', 'x')).toBe('IM');
    expect(initialsOf('éric', 'x')).toBe('É');
    expect(initialsOf('Jean-Luc Picard', 'x')).toBe('JL');
    expect(initialsOf('   ', 'energie-demo')).toBe('EN');
  });

  it('returns the sign-in in progress only once', () => {
    setPendingSignIn({ tenantId: 't', realm: 'r', returnTo: '/t/jobs' });
    expect(takePendingSignIn()).toEqual({ tenantId: 't', realm: 'r', returnTo: '/t/jobs' });
    expect(takePendingSignIn()).toBeNull();
  });

  it('keeps the IdP hint of the sign-in in progress, and only it', () => {
    setPendingSignIn({ tenantId: 't', realm: 'r', returnTo: '/', idpHint: 'admin' });
    expect(takePendingSignIn()).toEqual({ tenantId: 't', realm: 'r', returnTo: '/', idpHint: 'admin' });
    sessionStorage.setItem('graal.auth.pending', JSON.stringify({ tenantId: 't', realm: 'r', idpHint: 42 }));
    expect(takePendingSignIn()).toEqual({ tenantId: 't', realm: 'r', returnTo: '/' });
  });

  it('ignores a corrupted sign-in in progress', () => {
    sessionStorage.setItem('graal.auth.pending', '{ not json');
    expect(takePendingSignIn()).toBeNull();
  });

  it('remembers then forgets the last tenant', () => {
    expect(lastTenant()).toBeNull();
    rememberTenant('energie-demo', 'energie-demo');
    expect(lastTenant()).toEqual({ tenantId: 'energie-demo', realm: 'energie-demo' });
    forgetTenant();
    expect(lastTenant()).toBeNull();
  });

  it('remembers the organization from one tab to another and after a restart (localStorage)', () => {
    rememberTenant('energie-demo', 'energie-demo');
    expect(JSON.parse(localStorage.getItem(LAST_TENANT_KEY) ?? 'null')).toEqual({
      tenantId: 'energie-demo',
      realm: 'energie-demo',
    });
    // A new tab, or the restarted browser: sessionStorage is empty.
    sessionStorage.clear();
    expect(lastTenant()).toEqual({ tenantId: 'energie-demo', realm: 'energie-demo' });
  });

  it('a tab keeps ITS last organization when another one remembers a different one', () => {
    rememberTenant('energie-demo', 'energie-demo');
    // Another tab signs in to another organization: only the shared localStorage changes.
    localStorage.setItem(LAST_TENANT_KEY, JSON.stringify({ tenantId: 'other', realm: 'other' }));
    expect(lastTenant()).toEqual({ tenantId: 'energie-demo', realm: 'energie-demo' });
  });

  it('sign-out forgets the organization everywhere', () => {
    rememberTenant('energie-demo', 'energie-demo');
    forgetTenant();
    expect(localStorage.getItem(LAST_TENANT_KEY)).toBeNull();
    expect(sessionStorage.getItem(LAST_TENANT_KEY)).toBeNull();
    expect(lastTenant()).toBeNull();
  });
});
