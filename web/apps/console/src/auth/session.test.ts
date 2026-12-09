// SPDX-License-Identifier: Apache-2.0
import { beforeEach, describe, expect, it } from 'vitest';
import {
  forgetTenant,
  initialsOf,
  lastTenant,
  rememberTenant,
  setPendingSignIn,
  takePendingSignIn,
} from './session';

describe('session', () => {
  beforeEach(() => sessionStorage.clear());

  it('calcule des initiales sur deux mots, accents compris', () => {
    expect(initialsOf('Camille Martin', 'x')).toBe('CM');
    expect(initialsOf('Inès Moreau', 'x')).toBe('IM');
    expect(initialsOf('éric', 'x')).toBe('É');
    expect(initialsOf('Jean-Luc Picard', 'x')).toBe('JL');
    expect(initialsOf('   ', 'energie-demo')).toBe('EN');
  });

  it('ne rend la connexion en cours qu’une fois', () => {
    setPendingSignIn({ tenantId: 't', realm: 'r', returnTo: '/t/jobs' });
    expect(takePendingSignIn()).toEqual({ tenantId: 't', realm: 'r', returnTo: '/t/jobs' });
    expect(takePendingSignIn()).toBeNull();
  });

  it('garde l’indice d’IdP de la connexion en cours, et lui seul', () => {
    setPendingSignIn({ tenantId: 't', realm: 'r', returnTo: '/', idpHint: 'admin' });
    expect(takePendingSignIn()).toEqual({ tenantId: 't', realm: 'r', returnTo: '/', idpHint: 'admin' });
    sessionStorage.setItem('graal.auth.pending', JSON.stringify({ tenantId: 't', realm: 'r', idpHint: 42 }));
    expect(takePendingSignIn()).toEqual({ tenantId: 't', realm: 'r', returnTo: '/' });
  });

  it('ignore une connexion en cours corrompue', () => {
    sessionStorage.setItem('graal.auth.pending', '{ pas du json');
    expect(takePendingSignIn()).toBeNull();
  });

  it('mémorise puis oublie le dernier tenant', () => {
    expect(lastTenant()).toBeNull();
    rememberTenant('energie-demo', 'energie-demo');
    expect(lastTenant()).toEqual({ tenantId: 'energie-demo', realm: 'energie-demo' });
    forgetTenant();
    expect(lastTenant()).toBeNull();
  });
});
