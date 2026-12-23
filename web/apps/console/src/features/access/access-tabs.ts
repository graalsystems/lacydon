// SPDX-License-Identifier: Apache-2.0
/**
 * Tabs of the detail screens of the Access area (lot L4). The active tab lives in the URL (`?tab=`),
 * like the detail of a role: a capture or a link points at the wanted tab.
 */
function tabs<const T extends readonly string[]>(ids: T) {
  return {
    ids,
    is: (value: unknown): value is T[number] => typeof value === 'string' && ids.includes(value),
    parse: (value: unknown): T[number] =>
      typeof value === 'string' && ids.includes(value) ? (value as T[number]) : ids[0]!,
  };
}

export const TOKEN_TABS = tabs(['summary', 'rights', 'definition'] as const);
export type TokenTab = (typeof TOKEN_TABS.ids)[number];

export const SECRET_TABS = tabs(['summary', 'definition', 'value', 'access'] as const);
export type SecretTab = (typeof SECRET_TABS.ids)[number];

export const MEMBER_TABS = tabs(['summary', 'definition', 'rights', 'activity'] as const);
export type MemberTab = (typeof MEMBER_TABS.ids)[number];

export const GROUP_TABS = tabs(['summary', 'rights'] as const);
export type GroupTab = (typeof GROUP_TABS.ids)[number];

export const IDENTITY_PROVIDER_TABS = tabs(['summary', 'definition'] as const);
export type IdentityProviderTab = (typeof IDENTITY_PROVIDER_TABS.ids)[number];
