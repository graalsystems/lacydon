// SPDX-License-Identifier: Apache-2.0
/**
 * Onglets du détail d'un magasin géré (ADR 0120). L'onglet actif vit dans l'URL (`?tab=`) : une capture ou
 * un lien pointe sur un onglet précis. `clients` (clés et clients externes déclarés) n'existe que pour Ecphoria.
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
