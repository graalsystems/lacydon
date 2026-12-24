// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { forbiddenFor, withoutAdmin } from './no-admin';

/**
 * Two-factor authentication (F8.8): `GET /mfa-policy` and `PUT /mfa-policy`, `/tenant/admin` for both
 * (`MfaPolicyManager`). Same rules as the backend: `policy` required (OFF, ADMINS, ALL), `method`
 * OTP by default; under ADMINS, the number of accounts subject to it (the mock counts two).
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const tenantOf = (request: Request) => request.headers.get('X-Tenant') ?? '';

type MockMfaPolicy = { policy: string; method?: string; administrators?: number };
let policies = new Map<string, MockMfaPolicy>();

export function resetMfaDb(): void {
  policies = new Map();
}

const POLICIES = ['OFF', 'ADMINS', 'ALL'];
const METHODS = ['OTP', 'WEBAUTHN'];
const MOCK_ADMINISTRATORS = 2;

export function mfaHandlers() {
  return [
    http.get(route('/mfa-policy'), ({ request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      return HttpResponse.json(policies.get(tenantOf(request)) ?? { policy: 'OFF' }, {
        headers: MEDIA('mfa-policy'),
      });
    }),

    http.put(route('/mfa-policy'), async ({ request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      const body = (await request.json()) as { policy?: unknown; method?: unknown };
      const policy = typeof body.policy === 'string' ? body.policy.toUpperCase() : '';
      const method = typeof body.method === 'string' ? body.method.toUpperCase() : 'OTP';
      if (!POLICIES.includes(policy) || !METHODS.includes(method))
        return HttpResponse.json(
          { code: 'MFA_POLICY_INVALID', message: 'MFA policy invalid: policy must be OFF, ADMINS or ALL' },
          { status: 400, headers: MEDIA('error') },
        );
      const saved: MockMfaPolicy =
        policy === 'OFF'
          ? { policy }
          : policy === 'ADMINS'
            ? { policy, method, administrators: MOCK_ADMINISTRATORS }
            : { policy, method };
      policies.set(tenantOf(request), saved);
      return HttpResponse.json(saved, { headers: MEDIA('mfa-policy') });
    }),
  ];
}
