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
  accessToken: 'token',
  expiresAt: Math.floor(Date.now() / 1000) + 3_600,
});

describe('platform administrator (without a request)', () => {
  beforeEach(() => {
    sessionStorage.clear();
    resetAuthStore();
    setSession(null);
  });

  describe('OIDC: the session realm decides', () => {
    beforeEach(() => {
      window.__GRAAL_ENV__ = { auth: 'oidc', oidcBaseUrl: 'http://localhost:8089' };
      resetRuntimeEnv();
    });

    it('the `admin` realm (tenant graal-admin) is that of SharedConstants.ADMIN_REALM', () => {
      expect(PLATFORM_ADMIN_REALM).toBe('admin');
      expect(isPlatformAdmin(session('graal-admin', 'admin'))).toBe(true);
    });

    it('a user from another realm is not (claire on energie-demo, dev 2026-10-15)', () => {
      expect(isPlatformAdmin(session('energie-demo', 'energie-demo-8d432892'))).toBe(false);
      // A tenant named "admin" but served by another realm is not one either.
      expect(isPlatformAdmin(session('admin', 'admin-1234'))).toBe(false);
    });

    it('fails closed without a session', () => {
      expect(isPlatformAdmin(null)).toBe(false);
    });

    it('the mocks flag has no effect outside mocks', () => {
      sessionStorage.setItem(MOCK_NOT_PLATFORM_ADMIN_KEY, 'forbidden');
      expect(isPlatformAdmin(session('graal-admin', 'admin'))).toBe(true);
      sessionStorage.removeItem(MOCK_NOT_PLATFORM_ADMIN_KEY);
      expect(isPlatformAdmin(session('energie-demo', 'energie-demo'))).toBe(false);
    });

    it('usePlatformAdmin follows the current session', () => {
      const { result } = renderHook(() => usePlatformAdmin());
      expect(result.current.isPlatformAdmin).toBe(false);
      act(() => setSession(session('graal-admin', 'admin')));
      expect(result.current.isPlatformAdmin).toBe(true);
      act(() => setSession(session('energie-demo', 'energie-demo')));
      expect(result.current.isPlatformAdmin).toBe(false);
    });
  });

  describe('mocks: the fictitious user is one, unless `graal.mock.tenants = forbidden`', () => {
    beforeEach(() => {
      window.__GRAAL_ENV__ = { mocks: '1' };
      resetRuntimeEnv();
    });

    it('administrator by default — like the mock’s `GET /tenants`, which returns 200', () => {
      expect(isPlatformAdmin(session('energie-demo', 'energie-demo'))).toBe(true);
    });

    it('not an administrator with the flag — like the mock’s `GET /tenants`, which returns 403', () => {
      sessionStorage.setItem(MOCK_NOT_PLATFORM_ADMIN_KEY, 'forbidden');
      expect(isPlatformAdmin(session('energie-demo', 'energie-demo'))).toBe(false);
    });
  });
});
