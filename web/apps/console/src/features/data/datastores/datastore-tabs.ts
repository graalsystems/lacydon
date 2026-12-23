// SPDX-License-Identifier: Apache-2.0
/**
 * Tabs of a managed store's detail (ADR 0120). The active tab lives in the URL (`?tab=`): a screenshot or
 * a link points to a precise tab. `clients` (declared keys and external clients) only exists for Ecphoria.
 */
export const DATASTORE_TABS = [
  'summary',
  'access',
  'clients',
  'scale',
  'logs',
  'inspect',
  'definition',
] as const;
export type DataStoreTab = (typeof DATASTORE_TABS)[number];

export const isDataStoreTab = (value: unknown): value is DataStoreTab =>
  typeof value === 'string' && (DATASTORE_TABS as readonly string[]).includes(value);
