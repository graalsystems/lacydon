// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Le coffre des secrets du locataire (ADR 0095) — tag `secret` de `merged.yaml`, opérations
 * `getSecretStore`, `updateSecretStore`, `deleteSecretStore`, `checkSecretStore`, `migrateSecretStore`.
 * Appels typés locaux sur le contrat, comme le reste de la console (le client orval régénéré est
 * gitignoré et n'est pas exporté par `@graal/api`).
 *
 * Tout passe en `application/json` (aucune `resource`) et exige `/tenant/admin` sur le locataire.
 * Les identifiants de connexion au coffre externe partent une fois, dans le `PUT` : le serveur les
 * scelle en base et ne rend que leurs NOMS (`credentials_set`) — un champ laissé vide garde la valeur
 * précédente.
 */
export const SECRET_STORE_PROVIDERS = ['azure-key-vault', 'hashicorp-vault', 'aws-secrets-manager'] as const;
export type ExternalProvider = (typeof SECRET_STORE_PROVIDERS)[number];
export type SecretStoreProvider = 'database' | ExternalProvider;
export type SecretStoreWrites = 'database' | 'external';

export type SecretStoreValues = { database: number; external: number };

/** Schéma `SecretStore` : jamais une valeur d'identifiant, seulement `credentials_set`. */
export type SecretStore = {
  provider: SecretStoreProvider;
  writes: SecretStoreWrites;
  parameters?: Record<string, string>;
  credentials_set?: string[];
  values: SecretStoreValues;
  providers: string[];
  ambient_identity?: boolean;
  created?: string;
  updated?: string;
};

/** Schéma `SecretStoreInput` : `credentials` en écriture seule. */
export type SecretStoreInput = {
  provider: ExternalProvider;
  writes?: SecretStoreWrites;
  parameters?: Record<string, string>;
  credentials?: Record<string, string>;
};

export type SecretStoreCheck = {
  ok: boolean;
  provider: SecretStoreProvider;
  duration_ms?: number;
  code?: string;
  message?: string;
};

export type MigrationTarget = 'external' | 'database';
export type SecretStoreMigration = {
  to: MigrationTarget;
  moved: number;
  skipped: number;
  failed: number;
  failures?: { secret_id: string; code: string }[];
  values: SecretStoreValues;
};

/** Les refus nommés du coffre (ADR 0095 §5) — chacun a son texte traduit (`secretStore.codes.*`). */
export const SECRET_STORE_CODES = [
  'SECRET_STORE_INVALID',
  'SECRET_STORE_IN_USE',
  'SECRET_STORE_NOT_CONFIGURED',
  'SECRET_STORE_NOT_FOUND',
  'SECRET_STORE_UNAVAILABLE',
  'SECRET_STORE_DENIED',
  'SECRET_STORE_VALUE_MISSING',
] as const;
export type SecretStoreCode = (typeof SECRET_STORE_CODES)[number];

export const isSecretStoreCode = (code: unknown): code is SecretStoreCode =>
  SECRET_STORE_CODES.some((known) => known === code);

export const getSecretStore = (signal?: AbortSignal) =>
  apiFetch<SecretStore>({ url: '/secret-store', method: 'GET', signal });
export const updateSecretStore = (input: SecretStoreInput) =>
  apiFetch<SecretStore>({ url: '/secret-store', method: 'PUT', data: input });
export const deleteSecretStore = () => apiFetch<void>({ url: '/secret-store', method: 'DELETE' });
export const checkSecretStore = () =>
  apiFetch<SecretStoreCheck>({ url: '/secret-store/check', method: 'POST' });
export const migrateSecretStore = (to: MigrationTarget) =>
  apiFetch<SecretStoreMigration>({ url: '/secret-store/migrate', method: 'POST', data: { to } });

export const secretStoreKeys = { store: (tenant: string) => [tenant, 'secret-store'] as const };

export const secretStoreQuery = (tenant: string) =>
  queryOptions({
    queryKey: secretStoreKeys.store(tenant),
    queryFn: ({ signal }) => getSecretStore(signal),
    retry: false,
  });
