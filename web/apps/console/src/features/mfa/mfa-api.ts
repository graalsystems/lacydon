// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import { z } from 'zod';

/**
 * Two-factor enforceable per tenant (F8.8, 2026-10-11) — `GET /mfa-policy` (`getMfaPolicy`) and
 * `PUT /mfa-policy` (`updateMfaPolicy`), reserved to `/tenant/admin`. The policy lives in the tenant's
 * Keycloak realm (a browser flow set by graal) and is READ back there: no copy in
 * the database. `PUT` and not JSON Patch: this is what the contract declares (a three-field document,
 * replaced whole), as for the comments of the social panel.
 */
export const MFA_POLICIES = ['OFF', 'ADMINS', 'ALL'] as const;
export const MFA_METHODS = ['OTP', 'WEBAUTHN'] as const;
export type MfaPolicyKind = (typeof MFA_POLICIES)[number];
export type MfaMethod = (typeof MFA_METHODS)[number];

export type ContractMfaPolicy = {
  policy: MfaPolicyKind;
  method?: MfaMethod;
  /** Under ADMINS: the number of accounts subject to it (read-only). */
  administrators?: number;
};

export const getMfaPolicy = (signal?: AbortSignal) =>
  apiFetch<ContractMfaPolicy>({ url: '/mfa-policy', method: 'GET', resource: 'mfa-policy', signal });

export const putMfaPolicy = (policy: ContractMfaPolicy) =>
  apiFetch<ContractMfaPolicy>({ url: '/mfa-policy', method: 'PUT', data: policy, resource: 'mfa-policy' });

export const mfaKeys = { policy: (tenant: string) => [tenant, 'mfa-policy'] as const };

export const mfaPolicyQuery = (tenant: string) =>
  queryOptions({
    queryKey: mfaKeys.policy(tenant),
    queryFn: ({ signal }) => getMfaPolicy(signal),
    retry: false,
  });

/** Form values → `PUT` body: OFF sends no method (the backend would ignore it). */
export function toMfaPayload(values: Record<string, unknown>): ContractMfaPolicy {
  const policy = MFA_POLICIES.find((value) => value === values['policy']) ?? 'OFF';
  const method = MFA_METHODS.find((value) => value === values['method']) ?? 'OTP';
  return policy === 'OFF' ? { policy } : { policy, method };
}

export const mfaSchema = z.object({
  policy: z.enum(MFA_POLICIES),
  method: z.enum(MFA_METHODS),
});
