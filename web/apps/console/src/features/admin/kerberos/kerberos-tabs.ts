// SPDX-License-Identifier: Apache-2.0
/** The tabs of `/$tenant/kerberos` (ADR 0114): the managed KDC (KG2e) and the realms (lot K2). */
export const KERBEROS_TABS = ['kdc', 'realms'] as const;
export type KerberosTab = (typeof KERBEROS_TABS)[number];
export const isKerberosTab = (value: unknown): value is KerberosTab =>
  KERBEROS_TABS.some((tab) => tab === value);
