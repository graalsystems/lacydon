// SPDX-License-Identifier: Apache-2.0
/** Les onglets de `/$tenant/kerberos` (ADR 0114) : le KDC géré (KG2e) et les realms (lot K2). */
export const KERBEROS_TABS = ['kdc', 'realms'] as const;
export type KerberosTab = (typeof KERBEROS_TABS)[number];
export const isKerberosTab = (value: unknown): value is KerberosTab =>
  KERBEROS_TABS.some((tab) => tab === value);
