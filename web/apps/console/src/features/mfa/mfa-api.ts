// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';
import { z } from 'zod';

/**
 * Double facteur imposable par locataire (F8.8, 2026-10-11) — `GET /mfa-policy` (`getMfaPolicy`) et
 * `PUT /mfa-policy` (`updateMfaPolicy`), réservés à `/tenant/admin`. La politique vit dans le realm
 * Keycloak du locataire (un flux de navigateur posé par graal) et se RELIT là-bas : aucune copie en
 * base. `PUT` et non JSON Patch : c'est ce que déclare le contrat (un document de trois champs,
 * remplacé en entier), comme pour les commentaires du volet social.
 */
export const MFA_POLICIES = ['OFF', 'ADMINS', 'ALL'] as const;
export const MFA_METHODS = ['OTP', 'WEBAUTHN'] as const;
export type MfaPolicyKind = (typeof MFA_POLICIES)[number];
export type MfaMethod = (typeof MFA_METHODS)[number];

export type ContractMfaPolicy = {
  policy: MfaPolicyKind;
  method?: MfaMethod;
  /** Sous ADMINS : le nombre de comptes soumis (lecture seule). */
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

/** Valeurs du formulaire → corps de `PUT` : OFF n'envoie pas de méthode (le backend l'ignorerait). */
export function toMfaPayload(values: Record<string, unknown>): ContractMfaPolicy {
  const policy = MFA_POLICIES.find((value) => value === values['policy']) ?? 'OFF';
  const method = MFA_METHODS.find((value) => value === values['method']) ?? 'OTP';
  return policy === 'OFF' ? { policy } : { policy, method };
}

export const mfaSchema = z.object({
  policy: z.enum(MFA_POLICIES),
  method: z.enum(MFA_METHODS),
});
