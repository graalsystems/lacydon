// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { forbiddenFor, sansAdmin } from './sans-admin';

/**
 * Double facteur (F8.8) : `GET /mfa-policy` et `PUT /mfa-policy`, `/tenant/admin` pour les deux
 * (`MfaPolicyManager`). Mêmes règles que le backend : `policy` requis (OFF, ADMINS, ALL), `method`
 * OTP par défaut ; sous ADMINS, le nombre de comptes soumis (le mock en compte deux).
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
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
      return HttpResponse.json(policies.get(tenantOf(request)) ?? { policy: 'OFF' }, {
        headers: MEDIA('mfa-policy'),
      });
    }),

    http.put(route('/mfa-policy'), async ({ request }) => {
      if (sansAdmin()) return forbiddenFor('/tenant/admin');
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
