// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { mfaHandlers, resetMfaDb } from '@/mocks/mfa-handlers';
import { mfaSchema, toMfaPayload } from './mfa-api';

describe('double facteur — formulaire', () => {
  it('OFF n’envoie pas de méthode ; ADMINS et ALL l’envoient', () => {
    expect(toMfaPayload({ policy: 'OFF', method: 'WEBAUTHN' })).toEqual({ policy: 'OFF' });
    expect(toMfaPayload({ policy: 'ADMINS', method: 'OTP' })).toEqual({ policy: 'ADMINS', method: 'OTP' });
    expect(toMfaPayload({ policy: 'ALL', method: 'WEBAUTHN' })).toEqual({
      policy: 'ALL',
      method: 'WEBAUTHN',
    });
  });

  it('valide avant le réseau : politique et méthode connues', () => {
    expect(mfaSchema.safeParse({ policy: 'ADMINS', method: 'OTP' }).success).toBe(true);
    expect(mfaSchema.safeParse({ policy: 'PARFOIS', method: 'OTP' }).success).toBe(false);
    expect(mfaSchema.safeParse({ policy: 'ALL', method: 'SMS' }).success).toBe(false);
  });
});

describe('double facteur — mock', () => {
  beforeEach(() => {
    resetMfaDb();
    sessionStorage.removeItem('graal.mock.sans-admin');
  });
  const request = async (method: 'GET' | 'PUT', body?: unknown) => {
    const response = await getResponse(
      mfaHandlers(),
      new Request('http://localhost:3000/api/v1/mfa-policy', {
        method,
        headers: {
          'X-Tenant': 'energie-demo',
          'Content-Type': 'application/vnd.graal.systems.v1.mfa-policy+json',
        },
        ...(body ? { body: JSON.stringify(body) } : {}),
      }),
    );
    return { status: response!.status, body: (await response!.json()) as Record<string, unknown> };
  };

  it('OFF par défaut ; ADMINS relu avec le nombre de comptes soumis ; refus nommé', async () => {
    expect((await request('GET')).body).toEqual({ policy: 'OFF' });
    expect((await request('PUT', { policy: 'ADMINS', method: 'OTP' })).status).toBe(200);
    expect((await request('GET')).body).toEqual({ policy: 'ADMINS', method: 'OTP', administrators: 2 });
    const refused = await request('PUT', { policy: 'PARFOIS' });
    expect(refused.status).toBe(400);
    expect(refused.body).toMatchObject({ code: 'MFA_POLICY_INVALID' });
  });

  it('sans /tenant/admin : 403, même en lecture', async () => {
    sessionStorage.setItem('graal.mock.sans-admin', '1');
    expect((await request('GET')).status).toBe(403);
    expect((await request('PUT', { policy: 'ALL' })).status).toBe(403);
  });
});
