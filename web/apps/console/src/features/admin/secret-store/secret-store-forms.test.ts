// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import type { SecretStore } from './secret-store-api';
import {
  offeredAuths,
  offeredProviders,
  secretStoreFields,
  secretStoreSchema,
  secretStoreServerError,
  secretStoreValues,
  toSecretStoreInput,
} from './secret-store-forms';

const t = ((key: string) => key) as unknown as TFunction;

const DATABASE: SecretStore = {
  provider: 'database',
  writes: 'database',
  values: { database: 4, external: 0 },
  providers: ['azure-key-vault', 'hashicorp-vault', 'aws-secrets-manager'],
  ambient_identity: false,
};

const AZURE: SecretStore = {
  provider: 'azure-key-vault',
  writes: 'external',
  parameters: {
    auth: 'client-secret',
    vault_url: 'https://kv.vault.azure.net',
    tenant_id: 'tid',
    client_id: 'cid',
  },
  credentials_set: ['client_secret'],
  values: { database: 0, external: 4 },
  providers: ['azure-key-vault', 'hashicorp-vault', 'aws-secrets-manager'],
  ambient_identity: false,
};

const errorsOf = (store: SecretStore, values: Record<string, unknown>) => {
  const result = secretStoreSchema(store).safeParse(values);
  return result.success
    ? {}
    : Object.fromEntries(result.error.issues.map((issue) => [String(issue.path[0]), issue.message]));
};

describe('secret-store-forms (ADR 0095)', () => {
  it('ne propose que les fournisseurs admis, et l’identité ambiante seulement si la plateforme l’ouvre', () => {
    expect(offeredProviders({ ...DATABASE, providers: ['hashicorp-vault'] })).toEqual(['hashicorp-vault']);
    expect(offeredAuths('azure-key-vault', DATABASE)).toEqual(['client-secret']);
    expect(offeredAuths('azure-key-vault', { ...DATABASE, ambient_identity: true })).toEqual([
      'client-secret',
      'managed-identity',
    ]);
    expect(offeredAuths('aws-secrets-manager', DATABASE)).toEqual(['access-key']);
  });

  it('ne pré-remplit jamais un identifiant, seulement les paramètres du coffre désigné', () => {
    const values = secretStoreValues(AZURE);
    expect(values['provider']).toBe('azure-key-vault');
    expect(values['azure_vault_url']).toBe('https://kv.vault.azure.net');
    expect(values['azure_client_secret']).toBe('');
  });

  it('un identifiant déjà posé n’est plus obligatoire ; à la première désignation, si', () => {
    const azure = { ...secretStoreValues(AZURE) };
    expect(errorsOf(AZURE, azure)).toEqual({});
    const fresh = {
      ...secretStoreValues(DATABASE),
      provider: 'azure-key-vault',
      azure_vault_url: 'https://kv.vault.azure.net',
      azure_tenant_id: 'tid',
    };
    expect(errorsOf(DATABASE, fresh)).toEqual({ azure_client_secret: 'required' });
    const fields = secretStoreFields(t, AZURE).filter((field) => field.name === 'azure_client_secret');
    expect(fields[0]?.description).toBe('secretStore.fields.credentialKept');
  });

  it('refuse une adresse Vault ou une URL de coffre qui n’est pas en https', () => {
    const vault = {
      ...secretStoreValues(DATABASE),
      provider: 'hashicorp-vault',
      hashicorp_address: 'http://vault:8200',
      hashicorp_token: 'x',
    };
    expect(errorsOf(DATABASE, vault)).toEqual({ hashicorp_address: 'invalid' });
  });

  it('n’envoie que les champs de la méthode choisie, et les seuls identifiants saisis', () => {
    const input = toSecretStoreInput({
      ...secretStoreValues(DATABASE),
      provider: 'hashicorp-vault',
      hashicorp_auth: 'approle',
      hashicorp_address: 'https://vault.example.com',
      hashicorp_role_id: 'role',
      hashicorp_secret_id: 'sid',
      hashicorp_token: 'jeton-d-une-autre-methode',
    });
    expect(input).toEqual({
      provider: 'hashicorp-vault',
      writes: 'external',
      parameters: { auth: 'approle', address: 'https://vault.example.com', role_id: 'role' },
      credentials: { secret_id: 'sid' },
    });
    expect(toSecretStoreInput(secretStoreValues(AZURE)).credentials).toBeUndefined();
  });

  it('traduit les refus nommés et place SECRET_STORE_INVALID sur le champ qu’il nomme', () => {
    const map = secretStoreServerError(t, 'hashicorp-vault');
    const invalid = new ApiError(400, {
      code: 'SECRET_STORE_INVALID',
      message: 'Secret store invalid: approle_mount is malformed',
    });
    expect(map(invalid)).toEqual({
      message: 'secretStore.codes.SECRET_STORE_INVALID',
      fields: { hashicorp_approle_mount: 'invalid' },
    });
    const down = new ApiError(502, { code: 'SECRET_STORE_UNAVAILABLE', message: 'timeout' });
    expect(map(down)).toEqual({ message: 'secretStore.codes.SECRET_STORE_UNAVAILABLE' });
    expect(map(new ApiError(501, { code: 'feature_disabled', message: 'x' }))).toEqual({
      message: 'secretStore.codes.feature_disabled',
    });
  });
});
