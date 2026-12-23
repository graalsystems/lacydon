// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { classifyError, problemDescription } from '@/components/patterns';

/**
 * The refusals and switched-off features of Kerberos realms and identities (ADR 0114, lots K2 and K3),
 * translated.
 *
 * A 501 `feature_disabled` carries its `reason` (`KerberosFeatures` of the backend): each is a NAMED STATE
 * of the screen
 * (translated title and description), never an outage nor a red toast (console rule 2).
 *
 * Lot K3 served (#954, 2026-11-25): `kerberos.identity.delegation-token` no longer exists in the backend
 * (removed: a 501 with
 * that reason would read `unknown`, generic); `kerberos.identity.cluster-secret` only remains a FALLBACK
 * (server without
 * the infrastructures port, `KerberosIdentityManager#placement`).
 */
export const K2_REASONS = {
  'kerberos.realms': 'realms',
  'kerberos.identities': 'identities',
  'kerberos.identity.cluster-secret': 'clusterSecret',
  'kerberos.kdc': 'kdc',
} as const;
export type K2ReasonKey = (typeof K2_REASONS)[keyof typeof K2_REASONS] | 'unknown';

/** The reason of a 501 (`realms`, `identities`, `clusterSecret`…), `unknown` for another; nothing outside a 501. */
export function k2Reason(error: unknown): K2ReasonKey | undefined {
  if (!(error instanceof ApiError) || error.status !== 501) return undefined;
  const body =
    typeof error.body === 'object' && error.body !== null ? (error.body as { reason?: unknown }) : {};
  const reason = typeof body.reason === 'string' ? body.reason : '';
  return reason in K2_REASONS ? K2_REASONS[reason as keyof typeof K2_REASONS] : 'unknown';
}

/** The named codes of the K2 contract (`StandardErrorCodes`), each translated (`kerberosK2.codes.*`). */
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
 * The text of a failure: the switched-off feature by its reason, the named refusal, the permission refusal
 * (never the
 * English text of a 403), otherwise that of the patterns.
 */
export function k2Failure(t: TFunction, error: unknown): string {
  const reason = k2Reason(error);
  if (reason) return t(`kerberosK2.reasons.${reason}.description`);
  if (error instanceof ApiError && isK2Code(error.code)) return t(`kerberosK2.codes.${error.code}`);
  if (error instanceof ApiError && error.status === 403) return t('kerberosK2.forbidden');
  return problemDescription(t, classifyError(error), error);
}

/**
 * A BUILT key (field by field, refusal by refusal): the strict typing of i18next does not follow a template
 * `${string}`; `i18n.test.ts` guards that fr and en carry the same keys.
 */
export const dynamicT = (t: TFunction) =>
  t as unknown as (key: string, options?: Record<string, unknown>) => string;

/** For `ResourceForm`: the translated message (the banner shows it instead of the server text). */
export const k2FormError = (t: TFunction) => (error: ApiError) => ({ message: k2Failure(t, error) });
