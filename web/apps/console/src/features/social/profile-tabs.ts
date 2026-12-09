// SPDX-License-Identifier: Apache-2.0
/**
 * Onglets du profil (`/$tenant/me?tab=`) : « Mon fil », « Abonnements », puis « Kerberos » (ADR 0114, KG2e : la carte
 * du poste — realm, principal, autorité, `krb5.conf`, commandes de la CLI `graal`).
 */
export const PROFILE_TABS = ['feed', 'following', 'kerberos'] as const;
export type ProfileTab = (typeof PROFILE_TABS)[number];
export const isProfileTab = (value: unknown): value is ProfileTab =>
  PROFILE_TABS.some((tab) => tab === value);
