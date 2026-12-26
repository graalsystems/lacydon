// SPDX-License-Identifier: Apache-2.0
/**
 * MSW state of the **Access** area (lot L4): secrets, libraries, identity providers. The
 * principals (users, groups, identities, Applications) live in `db.ts`, because the
 * `GET /assignments` rows must resolve them.
 *
 * The shapes follow the BACKEND where it returns values the console must never show —
 * that is what proves the redaction of `src/api/redact.ts`:
 *   - `GET /secrets` returns the SEALED value (`enc:v1:…`), `GET /secrets/{id}` and `PATCH` the CLEAR one;
 *   - `GET /identity-providers[/{id}]` returns `client_secret` unsealed (review RT-17).
 * All values are fake and without entropy.
 *
 * A single shape follows the backend AGAINST the contract, declared in `handlers.contract.test.ts`:
 * `BlobMetadata.size` is a number (`Long size`), a string in the contract.
 */
import { NOW } from '@/features/design-lab/fixtures';
import { k2DemoSecrets, k2Seeded } from './kerberos-k2-mode';
import { applyPatch } from './db';

export type MockSecret = {
  id: string;
  name: string;
  description?: string;
  /** CLEAR-TEXT value: never returned as is in a list (sealed), returned open in detail. */
  data: string;
  created: string;
  updated: string;
  labels?: Record<string, string>;
};

export type MockLibrary = {
  key: string;
  filename: string;
  /** Number: backend shape (`BlobMetadata.java`), declared deviation. */
  size: number;
  content_type: string;
  last_modified: string;
};

export type MockIdentityProvider = {
  id: string;
  type: string;
  name: string;
  description?: string;
  client_id?: string;
  client_secret?: string;
  /** F8.8: the type-specific configuration (keys of `IdentityProviderTypes`). */
  metadata?: Record<string, string>;
  created: string;
  updated: string;
};

type PatchOperation = { op: string; path: string; value?: unknown };

const DAY = 86_400_000;
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();

function seedSecrets(): MockSecret[] {
  // ADR 0114, K2: the secrets of Kerberos identities, only under `graal.mock.kerberos-k2 = demo`.
  return [
    ...(k2Seeded() ? k2DemoSecrets(at) : []),
    {
      id: 'sec_pg_conso',
      name: 'PG_CONSO_PASSWORD',
      description: 'Read password of the PostgreSQL consumption database.',
      data: 'dummy-value-pg-conso',
      created: at(-40 * DAY),
      updated: at(-6 * DAY),
      labels: { domain: 'energie' },
    },
    {
      // Key of a MANAGED bucket (label `bucket`): its value cannot be replaced — 400 SECRET_MANAGED.
      id: 'sec_models_key',
      name: 'MODELS_S3_SECRET_KEY',
      description: 'Key of the managed bucket "models", set by the platform.',
      data: 'dummy-value-models',
      created: at(-30 * DAY),
      updated: at(-30 * DAY),
      labels: { bucket: 'bkt_models' },
    },
    {
      id: 'sec_export_s3',
      name: 'EXPORT_S3_SECRET_KEY',
      description: 'Key of the export bucket to the region’s information system.',
      data: 'dummy-value-export',
      created: at(-15 * DAY),
      updated: at(-15 * DAY),
    },
    // Lot L07: CONNECTION secrets, bound to the project and the destination (`DataConnectionManager#bound`).
    // Ids in the pattern of the engine and backend `${secret:<id>}` references (`[a-z0-9-]`):
    // a low-code box prefilled from the connection exports as is.
    {
      id: 'pg-conso-reader',
      name: 'PG_CONSO_READER',
      description: 'Password of the read account of the consumption database (connection pg-conso).',
      data: btoa('dummy-value-pg-reader'),
      created: at(-20 * DAY),
      updated: at(-4 * DAY),
      labels: { 'graal.systems/project': 'prj_conso', 'lowcode-host': 'pg-conso.energie-demo.internal:5432' },
    },
    {
      id: 'sftp-meteo',
      name: 'SFTP_METEO_PASSWORD',
      description: 'Password of the Météo-France SFTP drop (seasonal normals).',
      data: btoa('dummy-value-sftp-meteo'),
      created: at(-12 * DAY),
      updated: at(-12 * DAY),
      labels: { 'graal.systems/project': 'prj_conso', 'lowcode-host': 'sftp.meteo.example.fr:22' },
    },
    {
      id: 'api-oauth-entra',
      name: 'API_ENTRA_SECRET',
      description: 'OAuth client secret of the internal API (token obtained from Entra).',
      data: btoa('dummy-value-entra'),
      created: at(-3 * DAY),
      updated: at(-3 * DAY),
      labels: {
        'graal.systems/project': 'prj_conso',
        'lowcode-host': 'login.microsoftonline.com:443',
        'lowcode-api-host': 'api.internal.example.fr:443',
      },
    },
  ];
}

function seedLibraries(): MockLibrary[] {
  return [
    {
      key: '5b0c7d2e-conso-tools',
      filename: 'conso_tools-0.3.0-py3-none-any.whl',
      size: 48_213,
      content_type: 'application/octet-stream',
      last_modified: at(-5 * DAY),
    },
    {
      key: '9e41a3f8-requirements',
      filename: 'requirements.txt',
      size: 214,
      content_type: 'text/plain',
      last_modified: at(-5 * DAY),
    },
  ];
}

function seedIdentityProviders(): MockIdentityProvider[] {
  return [
    {
      id: 'idp_entra',
      type: 'microsoft',
      name: 'Entra ID — energie-demo',
      description: 'Organization directory: sign-in for the management staff.',
      client_id: '3f1d2c7a-entra-app-energie-demo',
      client_secret: 'dummy-value-entra',
      created: at(-30 * DAY),
      updated: at(-30 * DAY),
    },
    {
      // F8.8: read-only federation of the internal directory (bind DN + password).
      id: 'idp_directory_ad',
      type: 'active-directory',
      name: 'Internal directory (AD)',
      description: 'CORP domain accounts, read-only.',
      client_id: 'CN=svc-graal,OU=Services,DC=corp,DC=energie-demo,DC=test',
      client_secret: 'dummy-value-binding-ad',
      metadata: {
        connection_url: 'ldaps://ad.corp.energie-demo.test:636',
        users_dn: 'OU=Users,DC=corp,DC=energie-demo,DC=test',
        username_attribute: 'sAMAccountName',
        search_scope: 'subtree',
      },
      created: at(-12 * DAY),
      updated: at(-12 * DAY),
    },
  ];
}

type State = { secrets: MockSecret[]; libraries: MockLibrary[]; identityProviders: MockIdentityProvider[] };
const fresh = (): State => ({
  secrets: seedSecrets(),
  libraries: seedLibraries(),
  identityProviders: seedIdentityProviders(),
});
let state = fresh();
/** Keys of the uploaded libraries: a counter, not the clock (reproducible screenshots). */
let sequence = 0;

export function resetAccessDb(): void {
  state = fresh();
  sequence = 0;
}

const slug = (value: string) =>
  value
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, '_')
    .replace(/^_+|_+$/gu, '');

/** Fake sealing: the shape (`enc:v1:`) of `EncryptedMetadataTenantSecretStore`, not its encryption. */
const sealed = (value: string) => `enc:v1:${btoa(value).replace(/=+$/u, '')}`;

export const accessDb = {
  // --- secrets ---------------------------------------------------------------
  /** `GET /secrets`: the value as in the database, SEALED (`SecretManager#findSecrets` does not open). */
  secrets: () => state.secrets.map((secret) => ({ ...secret, data: sealed(secret.data) })),
  /** `GET /secrets/{id}`: the OPENED value (`SecretManager#findSecretById` → `open`). */
  secret: (id: string) => state.secrets.find((secret) => secret.id === id),
  createSecret: (input: {
    name: string;
    data: string;
    description?: string;
    labels?: Record<string, string>;
  }): MockSecret => {
    const now = new Date().toISOString();
    const secret: MockSecret = {
      id: `sec_${slug(input.name)}`,
      name: input.name,
      data: input.data,
      ...(input.description ? { description: input.description } : {}),
      ...(input.labels ? { labels: input.labels } : {}),
      created: now,
      updated: now,
    };
    state.secrets.push(secret);
    return secret;
  },
  /** `PATCH`: applied to the OPENED object, returned open (`SecretManager#updateSecret`). */
  patchSecret: (secret: MockSecret, operations: PatchOperation[]): MockSecret => {
    for (const operation of operations) applyPatch(secret as Record<string, unknown>, operation);
    secret.updated = new Date().toISOString();
    return secret;
  },
  deleteSecret: (id: string): boolean => {
    const before = state.secrets.length;
    state.secrets = state.secrets.filter((secret) => secret.id !== id);
    return state.secrets.length < before;
  },

  // --- libraries ------------------------------------------------------------
  libraries: () => state.libraries,
  library: (key: string) => state.libraries.find((library) => library.key === key),
  /** `POST /libraries`: one UUID key per file (`S3LibraryBlobStorageAdapter#uploadLibrary`). */
  addLibrary: (file: { filename: string; size: number; content_type: string }): MockLibrary => {
    const library: MockLibrary = {
      key: `${(++sequence).toString(16).padStart(8, '0')}-${slug(file.filename).slice(0, 24)}`,
      filename: file.filename,
      size: file.size,
      content_type: file.content_type || 'application/octet-stream',
      last_modified: new Date().toISOString(),
    };
    state.libraries.push(library);
    return library;
  },
  deleteLibrary: (key: string): boolean => {
    const before = state.libraries.length;
    state.libraries = state.libraries.filter((library) => library.key !== key);
    return state.libraries.length < before;
  },

  // --- identity providers ---------------------------------------------------
  identityProviders: () => state.identityProviders,
  identityProvider: (id: string) => state.identityProviders.find((provider) => provider.id === id),
  createIdentityProvider: (input: {
    name: string;
    type: string;
    client_id?: string;
    client_secret?: string;
    description?: string;
    metadata?: Record<string, string>;
  }): MockIdentityProvider => {
    const now = new Date().toISOString();
    const provider: MockIdentityProvider = {
      id: `idp_${slug(input.name)}`,
      type: input.type,
      name: input.name,
      ...(input.description ? { description: input.description } : {}),
      ...(input.client_id ? { client_id: input.client_id } : {}),
      ...(input.client_secret ? { client_secret: input.client_secret } : {}),
      ...(input.metadata && Object.keys(input.metadata).length > 0 ? { metadata: input.metadata } : {}),
      created: now,
      updated: now,
    };
    state.identityProviders.push(provider);
    return provider;
  },
  patchIdentityProvider: (provider: MockIdentityProvider, operations: PatchOperation[]) => {
    for (const operation of operations) applyPatch(provider as Record<string, unknown>, operation);
    provider.updated = new Date().toISOString();
    return provider;
  },
  deleteIdentityProvider: (id: string): boolean => {
    const before = state.identityProviders.length;
    state.identityProviders = state.identityProviders.filter((provider) => provider.id !== id);
    return state.identityProviders.length < before;
  },
};
