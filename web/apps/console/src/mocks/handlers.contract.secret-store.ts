// SPDX-License-Identifier: Apache-2.0
import { toSecretStoreInput } from '@/features/admin/secret-store/secret-store-forms';
import { seedSecretStore } from './secret-store-handlers';

/**
 * Contract test cases of the secret vault (ADR 0095), added to `CASES` by
 * `handlers.contract.test.ts`. The `PUT` bodies come from the SAME encoder as the screen
 * (`toSecretStoreInput`): what the console sends is validated against the backend contract.
 */
export type SecretStoreCase = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  body?: unknown;
  contentType?: string;
  accept?: string;
  tenant?: string;
  setup?: () => void;
  status: number;
};

const JSON_TYPE = 'application/json';
const TENANT = 'energie-demo';

const AZURE = toSecretStoreInput({
  provider: 'azure-key-vault',
  writes: 'external',
  azure_auth: 'client-secret',
  azure_vault_url: 'https://graal-energie.vault.azure.net',
  azure_tenant_id: '00000000-0000-0000-0000-000000000000',
  azure_client_id: '11111111-1111-1111-1111-111111111111',
  azure_client_secret: 'dummy-value',
  azure_name_prefix: '',
});

const VAULT = toSecretStoreInput({
  provider: 'hashicorp-vault',
  writes: 'external',
  hashicorp_auth: 'approle',
  hashicorp_address: 'https://vault.example.com:8200',
  hashicorp_mount: 'secret',
  hashicorp_role_id: 'role-dummy',
  hashicorp_secret_id: 'secret-id-dummy',
});

/** A tenant already backed by Azure, two values in the external vault. */
const onAzure = (external: number) => () =>
  seedSecretStore(TENANT, {
    database: 3,
    externalValues: external,
    external: {
      provider: 'azure-key-vault',
      writes: 'external',
      parameters: {
        auth: 'client-secret',
        vault_url: 'https://graal-energie.vault.azure.net',
        tenant_id: 't',
      },
      credentials: ['client_secret'],
      created: '2026-10-27T08:00:00Z',
      updated: '2026-10-27T08:00:00Z',
    },
  });

export function secretStoreCases(): SecretStoreCase[] {
  return [
    { name: 'VAULT state (database)', method: 'GET', path: '/secret-store', status: 200 },
    { name: 'VAULT state (Azure)', method: 'GET', path: '/secret-store', setup: onAzure(2), status: 200 },
    {
      name: 'VAULT designate Azure Key Vault',
      method: 'PUT',
      path: '/secret-store',
      body: AZURE,
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'VAULT designate HashiCorp Vault (AppRole)',
      method: 'PUT',
      path: '/secret-store',
      body: VAULT,
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'VAULT invalid parameters (400)',
      method: 'PUT',
      path: '/secret-store',
      body: { provider: 'aws-secrets-manager', parameters: { auth: 'access-key' } },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'VAULT ambient identity closed (501)',
      method: 'PUT',
      path: '/secret-store',
      body: { provider: 'aws-secrets-manager', parameters: { auth: 'default-chain', region: 'eu-west-3' } },
      contentType: JSON_TYPE,
      status: 501,
    },
    {
      name: 'VAULT unreachable (502)',
      method: 'PUT',
      path: '/secret-store',
      body: {
        ...AZURE,
        parameters: { ...AZURE.parameters, vault_url: 'https://unreachable.vault.azure.net' },
      },
      contentType: JSON_TYPE,
      status: 502,
    },
    {
      name: 'VAULT change vault while it holds values (409)',
      method: 'PUT',
      path: '/secret-store',
      body: VAULT,
      contentType: JSON_TYPE,
      setup: onAzure(2),
      status: 409,
    },
    { name: 'VAULT verify', method: 'POST', path: '/secret-store/check', setup: onAzure(0), status: 200 },
    {
      name: 'VAULT migrate to the external vault',
      method: 'POST',
      path: '/secret-store/migrate',
      body: { to: 'external' },
      contentType: JSON_TYPE,
      setup: onAzure(0),
      status: 200,
    },
    {
      name: 'VAULT migrate without an external vault (409)',
      method: 'POST',
      path: '/secret-store/migrate',
      body: { to: 'database' },
      contentType: JSON_TYPE,
      status: 409,
    },
    {
      name: 'VAULT remove (values present, 409)',
      method: 'DELETE',
      path: '/secret-store',
      setup: onAzure(2),
      status: 409,
    },
    { name: 'VAULT remove', method: 'DELETE', path: '/secret-store', setup: onAzure(0), status: 204 },
    { name: 'VAULT remove without a vault (404)', method: 'DELETE', path: '/secret-store', status: 404 },
  ];
}
