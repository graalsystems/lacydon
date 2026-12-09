// SPDX-License-Identifier: Apache-2.0
import { act, renderHook } from '@testing-library/react';
import { beforeEach, describe, expect, it } from 'vitest';
import { resetRuntimeEnv } from '@/lib/env';
import { isPlatformAdmin, MOCK_NOT_PLATFORM_ADMIN_KEY, PLATFORM_ADMIN_REALM } from './auth-service';
import { resetAuthStore, setSession } from './auth-store';
import type { Session } from './session';
import { usePlatformAdmin } from './use-platform-admin';

const session = (tenantId: string, realm: string): Session => ({
  tenantId,
  realm,
  user: { name: 'Claire', email: 'claire@example.org', initials: 'C' },
  accessToken: 'jeton',
  expiresAt: Math.floor(Date.now() / 1000) + 3_600,
});

describe('administrateur de la plateforme (sans requête)', () => {
  beforeEach(() => {
    sessionStorage.clear();
    resetAuthStore();
    setSession(null);
  });

  describe('OIDC : le realm de la session décide', () => {
    beforeEach(() => {
      window.__GRAAL_ENV__ = { auth: 'oidc', oidcBaseUrl: 'http://localhost:8089' };
      resetRuntimeEnv();
    });

    it('le realm `admin` (locataire graal-admin) est celui de SharedConstants.ADMIN_REALM', () => {
      expect(PLATFORM_ADMIN_REALM).toBe('admin');
      expect(isPlatformAdmin(session('graal-admin', 'admin'))).toBe(true);
    });

    it('un utilisateur d’un autre realm ne l’est pas (claire sur energie-demo, dev 2026-10-15)', () => {
      expect(isPlatformAdmin(session('energie-demo', 'energie-demo-8d432892'))).toBe(false);
      // Un locataire nommé « admin » mais servi par un autre realm ne l'est pas non plus.
      expect(isPlatformAdmin(session('admin', 'admin-1234'))).toBe(false);
    });

    it('échoue fermé sans session', () => {
      expect(isPlatformAdmin(null)).toBe(false);
    });

    it('le drapeau des mocks n’a aucun effet hors mocks', () => {
      sessionStorage.setItem(MOCK_NOT_PLATFORM_ADMIN_KEY, 'forbidden');
      expect(isPlatformAdmin(session('graal-admin', 'admin'))).toBe(true);
      sessionStorage.removeItem(MOCK_NOT_PLATFORM_ADMIN_KEY);
      expect(isPlatformAdmin(session('energie-demo', 'energie-demo'))).toBe(false);
    });

    it('usePlatformAdmin suit la session courante', () => {
      const { result } = renderHook(() => usePlatformAdmin());
      expect(result.current.isPlatformAdmin).toBe(false);
      act(() => setSession(session('graal-admin', 'admin')));
      expect(result.current.isPlatformAdmin).toBe(true);
      act(() => setSession(session('energie-demo', 'energie-demo')));
      expect(result.current.isPlatformAdmin).toBe(false);
    });
  });

  describe('mocks : l’utilisateur fictif l’est, sauf `graal.mock.tenants = forbidden`', () => {
    beforeEach(() => {
      window.__GRAAL_ENV__ = { mocks: '1' };
      resetRuntimeEnv();
    });

    it('administrateur par défaut — comme `GET /tenants` du mock, qui rend 200', () => {
      expect(isPlatformAdmin(session('energie-demo', 'energie-demo'))).toBe(true);
    });

    it('non administrateur avec le drapeau — comme `GET /tenants` du mock, qui rend 403', () => {
      sessionStorage.setItem(MOCK_NOT_PLATFORM_ADMIN_KEY, 'forbidden');
      expect(isPlatformAdmin(session('energie-demo', 'energie-demo'))).toBe(false);
    });
  });
});
