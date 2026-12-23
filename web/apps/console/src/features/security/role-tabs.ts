// SPDX-License-Identifier: Apache-2.0
/** Tabs of the detail view of a role: summary (permissions) and holders (assignments). */
export const ROLE_TABS = ['summary', 'holders'] as const;
export type RoleTab = (typeof ROLE_TABS)[number];

export const isRoleTab = (value: unknown): value is RoleTab =>
  typeof value === 'string' && (ROLE_TABS as readonly string[]).includes(value);
