// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { classifyError, problemDescription } from '@/components/patterns';

/**
 * Les refus et les fonctions coupées des realms et des identités Kerberos (ADR 0114, lots K2 et K3), traduits.
 *
 * Un 501 `feature_disabled` porte sa `reason` (`KerberosFeatures` du backend) : chacune est un ÉTAT NOMMÉ de l'écran
 * (titre et description traduits), jamais une panne ni un toast rouge (règle 2 de la console).
 *
 * Lot K3 servi (#954, 2026-11-25) : `kerberos.identity.delegation-token` n'existe plus au backend (retirée : un 501 de
 * cette raison se lirait `unknown`, générique) ; `kerberos.identity.cluster-secret` ne reste qu'un REPLI (serveur sans
 * port des infrastructures, `KerberosIdentityManager#placement`).
 */
export const K2_REASONS = {
  'kerberos.realms': 'realms',
  'kerberos.identities': 'identities',
  'kerberos.identity.cluster-secret': 'clusterSecret',
  'kerberos.kdc': 'kdc',
} as const;
export type K2ReasonKey = (typeof K2_REASONS)[keyof typeof K2_REASONS] | 'unknown';

/** La raison d'un 501 (`realms`, `identities`, `clusterSecret`…), `unknown` pour une autre ; rien hors d'un 501. */
export function k2Reason(error: unknown): K2ReasonKey | undefined {
  if (!(error instanceof ApiError) || error.status !== 501) return undefined;
  const body =
    typeof error.body === 'object' && error.body !== null ? (error.body as { reason?: unknown }) : {};
  const reason = typeof body.reason === 'string' ? body.reason : '';
  return reason in K2_REASONS ? K2_REASONS[reason as keyof typeof K2_REASONS] : 'unknown';
}

/** Les codes nommés du contrat K2 (`StandardErrorCodes`), chacun traduit (`kerberosK2.codes.*`). */
export const K2_CODES = [
  'KERBEROS_REALM_NOT_FOUND',
  'KERBEROS_REALM_ALREADY_EXISTS',
  'KERBEROS_REALM_INVALID',
  'KERBEROS_REALM_IN_USE',
  'KERBEROS_IDENTITY_NOT_FOUND',
  'KERBEROS_IDENTITY_ALREADY_EXISTS',
  'KERBEROS_IDENTITY_INVALID',
  'KERBEROS_IDENTITY_IN_USE',
] as const;
export type K2Code = (typeof K2_CODES)[number];

export const isK2Code = (code: unknown): code is K2Code => K2_CODES.some((known) => known === code);

/**
 * Le texte d'un échec : la fonction coupée par sa raison, le refus nommé, le refus de droit (jamais le texte anglais
 * d'un 403), sinon celui des patterns.
 */
export function k2Failure(t: TFunction, error: unknown): string {
  const reason = k2Reason(error);
  if (reason) return t(`kerberosK2.reasons.${reason}.description`);
  if (error instanceof ApiError && isK2Code(error.code)) return t(`kerberosK2.codes.${error.code}`);
  if (error instanceof ApiError && error.status === 403) return t('kerberosK2.forbidden');
  return problemDescription(t, classifyError(error), error);
}

/**
 * Une clé CONSTRUITE (champ par champ, refus par refus) : le typage strict d'i18next ne suit pas un gabarit
 * `${string}` ; `i18n.test.ts` garde que fr et en portent les mêmes clés.
 */
export const dynamicT = (t: TFunction) =>
  t as unknown as (key: string, options?: Record<string, unknown>) => string;

/** Pour `ResourceForm` : le message traduit (le bandeau le montre à la place du texte du serveur). */
export const k2FormError = (t: TFunction) => (error: ApiError) => ({ message: k2Failure(t, error) });
