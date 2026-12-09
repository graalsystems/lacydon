// SPDX-License-Identifier: Apache-2.0
/**
 * État MSW de l'aire **Accès** (lot L4) : secrets, librairies, fournisseurs d'identité. Les
 * principaux (utilisateurs, groupes, identités, Applications) vivent dans `db.ts`, parce que les
 * lignes de `GET /assignments` doivent les résoudre.
 *
 * Les formes suivent le BACKEND là où il rend des valeurs que la console ne doit jamais montrer —
 * c'est ce qui prouve le caviardage de `src/api/redact.ts` :
 *   - `GET /secrets` rend la valeur SCELLÉE (`enc:v1:…`), `GET /secrets/{id}` et `PATCH` le CLAIR ;
 *   - `GET /identity-providers[/{id}]` rend `client_secret` non scellé (revue RT-17).
 * Toutes les valeurs sont factices et sans entropie.
 *
 * Une seule forme suit le backend CONTRE le contrat, déclarée dans `handlers.contract.test.ts` :
 * `BlobMetadata.size` est un nombre (`Long size`), une chaîne au contrat.
 */
import { NOW } from '@/features/design-lab/fixtures';
import { k2DemoSecrets, k2Seeded } from './kerberos-k2-mode';
import { applyPatch } from './db';

export type MockSecret = {
  id: string;
  name: string;
  description?: string;
  /** Valeur EN CLAIR : jamais rendue telle quelle en liste (scellée), rendue ouverte en détail. */
  data: string;
  created: string;
  updated: string;
  labels?: Record<string, string>;
};

export type MockLibrary = {
  key: string;
  filename: string;
  /** Nombre : forme du backend (`BlobMetadata.java`), écart déclaré. */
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
  /** F8.8 : la configuration propre au type (clés de `IdentityProviderTypes`). */
  metadata?: Record<string, string>;
  created: string;
  updated: string;
};

type PatchOperation = { op: string; path: string; value?: unknown };

const DAY = 86_400_000;
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();

function seedSecrets(): MockSecret[] {
  // ADR 0114, K2 : les secrets des identités Kerberos, seulement sous `graal.mock.kerberos-k2 = demo`.
  return [
    ...(k2Seeded() ? k2DemoSecrets(at) : []),
    {
      id: 'sec_pg_conso',
      name: 'PG_CONSO_PASSWORD',
      description: 'Mot de passe de lecture de la base PostgreSQL de consommation.',
      data: 'valeur-factice-pg-conso',
      created: at(-40 * DAY),
      updated: at(-6 * DAY),
      labels: { domaine: 'energie' },
    },
    {
      // Clé d'un bucket GÉRÉ (label `bucket`) : sa valeur ne se remplace pas — 400 SECRET_MANAGED.
      id: 'sec_modeles_cle',
      name: 'MODELES_S3_SECRET_KEY',
      description: 'Clé du bucket géré « modeles », posée par la plateforme.',
      data: 'valeur-factice-modeles',
      created: at(-30 * DAY),
      updated: at(-30 * DAY),
      labels: { bucket: 'bkt_modeles' },
    },
    {
      id: 'sec_export_s3',
      name: 'EXPORT_S3_SECRET_KEY',
      description: 'Clé du bucket d’export vers le SI de la région.',
      data: 'valeur-factice-export',
      created: at(-15 * DAY),
      updated: at(-15 * DAY),
    },
    // Lot L07 : secrets de CONNEXION, liés au projet et à la destination (`DataConnectionManager#bound`).
    // Identifiants au motif des références `${secret:<id>}` du moteur et du backend (`[a-z0-9-]`) :
    // une boîte low-code pré-remplie depuis la connexion s'exporte telle quelle.
    {
      id: 'pg-conso-lecteur',
      name: 'PG_CONSO_LECTEUR',
      description: 'Mot de passe du compte de lecture de la base de consommation (connexion pg-conso).',
      data: 'valeur-factice-pg-lecteur',
      created: at(-20 * DAY),
      updated: at(-4 * DAY),
      labels: { 'graal.systems/project': 'prj_conso', 'lowcode-host': 'pg-conso.energie-demo.internal:5432' },
    },
    {
      id: 'sftp-meteo',
      name: 'SFTP_METEO_PASSWORD',
      description: 'Mot de passe du dépôt SFTP de Météo-France (normales saisonnières).',
      data: 'valeur-factice-sftp-meteo',
      created: at(-12 * DAY),
      updated: at(-12 * DAY),
      labels: { 'graal.systems/project': 'prj_conso', 'lowcode-host': 'sftp.meteo.example.fr:22' },
    },
    {
      id: 'api-oauth-entra',
      name: 'API_ENTRA_SECRET',
      description: 'Secret client OAuth de l’API interne (jeton obtenu auprès d’Entra).',
      data: 'valeur-factice-entra',
      created: at(-3 * DAY),
      updated: at(-3 * DAY),
      labels: {
        'graal.systems/project': 'prj_conso',
        'lowcode-host': 'login.microsoftonline.com:443',
        'lowcode-api-host': 'api.interne.example.fr:443',
      },
    },
  ];
}

function seedLibraries(): MockLibrary[] {
  return [
    {
      key: '5b0c7d2e-conso-outils',
      filename: 'conso_outils-0.3.0-py3-none-any.whl',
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
      description: 'Annuaire de l’organisation : connexion des agents de la direction.',
      client_id: '3f1d2c7a-entra-app-energie-demo',
      client_secret: 'valeur-factice-entra',
      created: at(-30 * DAY),
      updated: at(-30 * DAY),
    },
    {
      // F8.8 : la fédération en lecture seule de l'annuaire interne (bind DN + mot de passe).
      id: 'idp_annuaire_ad',
      type: 'active-directory',
      name: 'Annuaire interne (AD)',
      description: 'Comptes du domaine CORP, en lecture seule.',
      client_id: 'CN=svc-graal,OU=Services,DC=corp,DC=energie-demo,DC=test',
      client_secret: 'valeur-factice-liaison-ad',
      metadata: {
        connection_url: 'ldaps://ad.corp.energie-demo.test:636',
        users_dn: 'OU=Utilisateurs,DC=corp,DC=energie-demo,DC=test',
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
/** Clés des librairies déposées : un compteur, pas l'horloge (captures reproductibles). */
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

/** Scellement factice : la forme (`enc:v1:`) de `EncryptedMetadataTenantSecretStore`, pas son chiffrement. */
const sealed = (value: string) => `enc:v1:${btoa(value).replace(/=+$/u, '')}`;

export const accessDb = {
  // --- secrets ---------------------------------------------------------------
  /** `GET /secrets` : la valeur telle qu'en base, SCELLÉE (`SecretManager#findSecrets` n'ouvre pas). */
  secrets: () => state.secrets.map((secret) => ({ ...secret, data: sealed(secret.data) })),
  /** `GET /secrets/{id}` : la valeur OUVERTE (`SecretManager#findSecretById` → `open`). */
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
  /** `PATCH` : appliqué à l'objet OUVERT, rendu ouvert (`SecretManager#updateSecret`). */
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

  // --- librairies ------------------------------------------------------------
  libraries: () => state.libraries,
  library: (key: string) => state.libraries.find((library) => library.key === key),
  /** `POST /libraries` : une clé UUID par fichier (`S3LibraryBlobStorageAdapter#uploadLibrary`). */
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

  // --- fournisseurs d'identité ----------------------------------------------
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
