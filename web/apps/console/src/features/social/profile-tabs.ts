// SPDX-License-Identifier: Apache-2.0
/**
 * Profile tabs (`/$tenant/me?tab=`): "My feed", "Following", then "Kerberos" (ADR 0114, KG2e: the
 * workstation card — realm, principal, authority, `krb5.conf`, commands of the `graal` CLI).
 */
export const PROFILE_TABS = ['feed', 'following', 'kerberos'] as const;
export type ProfileTab = (typeof PROFILE_TABS)[number];
export const isProfileTab = (value: unknown): value is ProfileTab =>
  PROFILE_TABS.some((tab) => tab === value);
