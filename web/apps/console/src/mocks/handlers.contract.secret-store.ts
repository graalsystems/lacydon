// SPDX-License-Identifier: Apache-2.0
import { toSecretStoreInput } from '@/features/admin/secret-store/secret-store-forms';
import { seedSecretStore } from './secret-store-handlers';

/**
 * Cas du test de contrat du coffre des secrets (ADR 0095), ajoutés à `CASES` par
 * `handlers.contract.test.ts`. Les corps de `PUT` sortent du MÊME encodeur que l'écran
 * (`toSecretStoreInput`) : ce que la console envoie est validé contre le contrat du backend.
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
  azure_client_secret: 'valeur-factice',
  azure_name_prefix: '',
});

const VAULT = toSecretStoreInput({
  provider: 'hashicorp-vault',
  writes: 'external',
  hashicorp_auth: 'approle',
  hashicorp_address: 'https://vault.example.com:8200',
  hashicorp_mount: 'secret',
  hashicorp_role_id: 'role-factice',
  hashicorp_secret_id: 'secret-id-factice',
});

/** Un locataire déjà adossé à Azure, deux valeurs dans le coffre externe. */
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
    { name: 'COFFRE état (base)', method: 'GET', path: '/secret-store', status: 200 },
    { name: 'COFFRE état (Azure)', method: 'GET', path: '/secret-store', setup: onAzure(2), status: 200 },
    {
      name: 'COFFRE désigner Azure Key Vault',
      method: 'PUT',
      path: '/secret-store',
      body: AZURE,
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'COFFRE désigner HashiCorp Vault (AppRole)',
      method: 'PUT',
      path: '/secret-store',
      body: VAULT,
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'COFFRE paramètres invalides (400)',
      method: 'PUT',
      path: '/secret-store',
      body: { provider: 'aws-secrets-manager', parameters: { auth: 'access-key' } },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'COFFRE identité ambiante fermée (501)',
      method: 'PUT',
      path: '/secret-store',
      body: { provider: 'aws-secrets-manager', parameters: { auth: 'default-chain', region: 'eu-west-3' } },
      contentType: JSON_TYPE,
      status: 501,
    },
    {
      name: 'COFFRE injoignable (502)',
      method: 'PUT',
      path: '/secret-store',
      body: {
        ...AZURE,
        parameters: { ...AZURE.parameters, vault_url: 'https://injoignable.vault.azure.net' },
      },
      contentType: JSON_TYPE,
      status: 502,
    },
    {
      name: 'COFFRE changer de coffre avec des valeurs (409)',
      method: 'PUT',
      path: '/secret-store',
      body: VAULT,
      contentType: JSON_TYPE,
      setup: onAzure(2),
      status: 409,
    },
    { name: 'COFFRE vérifier', method: 'POST', path: '/secret-store/check', setup: onAzure(0), status: 200 },
    {
      name: 'COFFRE migrer vers le coffre externe',
      method: 'POST',
      path: '/secret-store/migrate',
      body: { to: 'external' },
      contentType: JSON_TYPE,
      setup: onAzure(0),
      status: 200,
    },
    {
      name: 'COFFRE migrer sans coffre externe (409)',
      method: 'POST',
      path: '/secret-store/migrate',
      body: { to: 'database' },
      contentType: JSON_TYPE,
      status: 409,
    },
    {
      name: 'COFFRE retirer (valeurs présentes, 409)',
      method: 'DELETE',
      path: '/secret-store',
      setup: onAzure(2),
      status: 409,
    },
    { name: 'COFFRE retirer', method: 'DELETE', path: '/secret-store', setup: onAzure(0), status: 204 },
    { name: 'COFFRE retirer sans coffre (404)', method: 'DELETE', path: '/secret-store', status: 404 },
  ];
}
