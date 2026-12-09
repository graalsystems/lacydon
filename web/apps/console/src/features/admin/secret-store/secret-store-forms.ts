// SPDX-License-Identifier: Apache-2.0
import type { ApiError } from '@graal/api';
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import type { secretStoreFr } from '@/i18n/locales/secret-store.fr';
import {
  isSecretStoreCode,
  SECRET_STORE_PROVIDERS,
  type ExternalProvider,
  type SecretStore,
  type SecretStoreInput,
} from './secret-store-api';

/**
 * Formulaire « Coffre des secrets » (ADR 0095) : des valeurs PLATES (`<préfixe>_<clé>`), une table
 * déclarative par fournisseur, et `toSecretStoreInput` qui reconstruit `SecretStoreInput`. Pur, testé
 * par `secret-store-forms.test.ts`. Mêmes règles que le serveur AVANT le réseau ; le serveur reste juge
 * (400 `SECRET_STORE_INVALID`, et sa vérification de connexion avant d'enregistrer).
 *
 * Les identifiants ne sont JAMAIS pré-remplis (le serveur ne rend que leurs noms) : un champ laissé vide
 * n'est pas envoyé, et le serveur garde la valeur précédente — sauf changement de fournisseur, où il les
 * exige tous.
 */
type StoreKey = keyof typeof secretStoreFr.keys;
type StoreAuth = keyof typeof secretStoreFr.auths;

type Field = {
  /** Clé du contrat (`parameters` ou `credentials`). */
  key: StoreKey;
  kind: 'parameter' | 'credential';
  /** Visible seulement pour ces méthodes d'authentification (absent = toujours). */
  auth?: StoreAuth[];
  /** Obligatoire (un identifiant ne l'est qu'à la première désignation de ce fournisseur). */
  required?: boolean;
  placeholder?: string;
};

type ProviderSpec = { prefix: string; auths: StoreAuth[]; ambientAuth: StoreAuth | ''; fields: Field[] };

/** Les paramètres et identifiants de chaque fournisseur, tels que les décrit `SecretStore.parameters`. */
export const PROVIDER_SPECS: Record<ExternalProvider, ProviderSpec> = {
  'azure-key-vault': {
    prefix: 'azure',
    auths: ['client-secret', 'managed-identity'],
    ambientAuth: 'managed-identity',
    fields: [
      { key: 'vault_url', kind: 'parameter', required: true, placeholder: 'https://<nom>.vault.azure.net' },
      { key: 'tenant_id', kind: 'parameter', auth: ['client-secret'], required: true },
      { key: 'client_id', kind: 'parameter' },
      { key: 'client_secret', kind: 'credential', auth: ['client-secret'], required: true },
      { key: 'name_prefix', kind: 'parameter', placeholder: 'graal' },
    ],
  },
  'hashicorp-vault': {
    prefix: 'hashicorp',
    auths: ['token', 'approle'],
    ambientAuth: '',
    fields: [
      { key: 'address', kind: 'parameter', required: true, placeholder: 'https://vault.example.com:8200' },
      { key: 'mount', kind: 'parameter', placeholder: 'secret' },
      { key: 'path_prefix', kind: 'parameter', placeholder: 'graal' },
      { key: 'namespace', kind: 'parameter' },
      { key: 'approle_mount', kind: 'parameter', auth: ['approle'], placeholder: 'approle' },
      { key: 'role_id', kind: 'parameter', auth: ['approle'], required: true },
      { key: 'token', kind: 'credential', auth: ['token'], required: true },
      { key: 'secret_id', kind: 'credential', auth: ['approle'], required: true },
    ],
  },
  'aws-secrets-manager': {
    prefix: 'aws',
    auths: ['access-key', 'default-chain'],
    ambientAuth: 'default-chain',
    fields: [
      { key: 'region', kind: 'parameter', required: true, placeholder: 'eu-west-3' },
      { key: 'access_key_id', kind: 'credential', auth: ['access-key'], required: true },
      { key: 'secret_access_key', kind: 'credential', auth: ['access-key'], required: true },
      { key: 'name_prefix', kind: 'parameter', placeholder: 'graal' },
    ],
  },
};

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const isExternal = (value: unknown): value is ExternalProvider =>
  SECRET_STORE_PROVIDERS.some((provider) => provider === value);

export const fieldName = (provider: ExternalProvider, key: string) =>
  `${PROVIDER_SPECS[provider].prefix}_${key}`;
export const authFieldName = (provider: ExternalProvider) => `${PROVIDER_SPECS[provider].prefix}_auth`;

/** Les fournisseurs que propose le formulaire : ceux qu'admet la plateforme (`providers`). */
export function offeredProviders(store: SecretStore | undefined): ExternalProvider[] {
  const allowed = store?.providers ?? [];
  return SECRET_STORE_PROVIDERS.filter((provider) => allowed.includes(provider));
}

/** Les méthodes d'authentification proposées : l'identité ambiante seulement si la plateforme l'ouvre. */
export function offeredAuths(provider: ExternalProvider, store: SecretStore | undefined): StoreAuth[] {
  const spec = PROVIDER_SPECS[provider];
  return spec.auths.filter((auth) => auth !== spec.ambientAuth || store?.ambient_identity === true);
}

function visible(field: Field, values: FormValues, provider: ExternalProvider): boolean {
  if (values['provider'] !== provider) return false;
  if (!field.auth) return true;
  const auth = text(values[authFieldName(provider)]) || PROVIDER_SPECS[provider].auths[0]!;
  return field.auth.some((allowed) => allowed === auth);
}

/**
 * Un identifiant manque s'il est requis par la méthode choisie ET que le serveur ne l'a pas déjà
 * (même fournisseur, nom dans `credentials_set`).
 */
function credentialKept(store: SecretStore | undefined, provider: ExternalProvider, key: string): boolean {
  return store?.provider === provider && (store.credentials_set ?? []).includes(key);
}

export function secretStoreSchema(store: SecretStore | undefined) {
  return z.record(z.string(), z.unknown()).superRefine((values, context) => {
    const provider = values['provider'];
    if (!isExternal(provider)) {
      context.addIssue({ code: 'custom', path: ['provider'], message: 'required' });
      return;
    }
    for (const field of PROVIDER_SPECS[provider].fields) {
      if (!visible(field, values, provider) || !field.required) continue;
      const name = fieldName(provider, field.key);
      if (text(values[name]) !== '') continue;
      if (field.kind === 'credential' && credentialKept(store, provider, field.key)) continue;
      context.addIssue({ code: 'custom', path: [name], message: 'required' });
    }
    const url = text(values[fieldName('azure-key-vault', 'vault_url')]);
    if (provider === 'azure-key-vault' && url && !url.startsWith('https://'))
      context.addIssue({ code: 'custom', path: [fieldName(provider, 'vault_url')], message: 'invalid' });
    const address = text(values[fieldName('hashicorp-vault', 'address')]);
    if (provider === 'hashicorp-vault' && address && !address.startsWith('https://'))
      context.addIssue({ code: 'custom', path: [fieldName(provider, 'address')], message: 'invalid' });
  });
}

/** Les valeurs de départ : celles du coffre désigné (paramètres seulement, jamais d'identifiant). */
export function secretStoreValues(store: SecretStore | undefined): FormValues {
  const offered = offeredProviders(store);
  const current = isExternal(store?.provider) ? store.provider : offered[0];
  // Une première désignation écrit dans le coffre externe ; ensuite, le réglage du coffre désigné.
  const writes = isExternal(store?.provider) && store.writes === 'database' ? 'database' : 'external';
  const values: FormValues = { provider: current ?? '', writes };
  for (const provider of SECRET_STORE_PROVIDERS) {
    const spec = PROVIDER_SPECS[provider];
    const own = store?.provider === provider ? (store.parameters ?? {}) : {};
    values[authFieldName(provider)] = own['auth'] ?? spec.auths[0];
    for (const field of spec.fields)
      values[fieldName(provider, field.key)] = field.kind === 'parameter' ? (own[field.key] ?? '') : '';
  }
  return values;
}

export function secretStoreFields(t: TFunction, store: SecretStore | undefined): FieldSpec[] {
  const providers = offeredProviders(store);
  const fields: FieldSpec[] = [
    {
      name: 'provider',
      kind: 'select',
      label: t('secretStore.fields.provider'),
      description: t('secretStore.fields.providerHelp'),
      required: true,
      options: providers.map((provider) => ({
        value: provider,
        label: t(`secretStore.providers.${provider}`),
      })),
    },
    {
      name: 'writes',
      kind: 'select',
      label: t('secretStore.fields.writes'),
      description: t('secretStore.fields.writesHelp'),
      options: [
        { value: 'external', label: t('secretStore.writes.external') },
        { value: 'database', label: t('secretStore.writes.database') },
      ],
    },
  ];
  for (const provider of providers) {
    const spec = PROVIDER_SPECS[provider];
    fields.push({
      name: authFieldName(provider),
      kind: 'select',
      label: t('secretStore.fields.auth'),
      options: offeredAuths(provider, store).map((auth) => ({
        value: auth,
        label: t(`secretStore.auths.${auth}`),
      })),
      visibleWhen: (values) => values['provider'] === provider,
    });
    for (const field of spec.fields) {
      const kept = field.kind === 'credential' && credentialKept(store, provider, field.key);
      fields.push({
        name: fieldName(provider, field.key),
        kind: field.kind === 'credential' ? 'secret' : 'text',
        label: t(`secretStore.keys.${field.key}`),
        description: kept
          ? t('secretStore.fields.credentialKept')
          : field.kind === 'credential'
            ? t('secretStore.fields.credentialHelp')
            : undefined,
        ...(field.placeholder ? { placeholder: field.placeholder } : {}),
        required: field.required === true && !kept,
        ...(field.key === 'vault_url' || field.key === 'address' ? { wide: true } : {}),
        visibleWhen: (values) => visible(field, values, provider),
      });
    }
  }
  return fields.map(({ description, ...rest }) => (description ? { ...rest, description } : rest));
}

/**
 * `SecretStoreInput` : les paramètres non vides du fournisseur choisi et de sa méthode, et les seuls
 * identifiants SAISIS (un champ vide garde la valeur précédente côté serveur).
 */
export function toSecretStoreInput(values: FormValues): SecretStoreInput {
  const provider = values['provider'];
  if (!isExternal(provider)) throw new Error('provider');
  const spec = PROVIDER_SPECS[provider];
  const parameters: Record<string, string> = {
    auth: text(values[authFieldName(provider)]) || spec.auths[0]!,
  };
  const credentials: Record<string, string> = {};
  for (const field of spec.fields) {
    if (!visible(field, values, provider)) continue;
    const value = text(values[fieldName(provider, field.key)]);
    if (!value) continue;
    if (field.kind === 'credential') credentials[field.key] = value;
    else parameters[field.key] = value;
  }
  const input: SecretStoreInput = {
    provider,
    writes: values['writes'] === 'database' ? 'database' : 'external',
    parameters,
  };
  if (Object.keys(credentials).length > 0) input.credentials = credentials;
  return input;
}

/** Les paramètres d'un coffre tels qu'on peut les afficher (aucun n'est secret, ADR 0095 §3). */
export function displayedParameters(store: SecretStore): [string, string][] {
  return Object.entries(store.parameters ?? {}).sort(([a], [b]) => a.localeCompare(b));
}

/**
 * Un refus nommé du coffre → son texte traduit (bandeau du formulaire), et, pour
 * `SECRET_STORE_INVALID`, le champ qu'il nomme (`vault_url`, `address`…) quand on le reconnaît.
 */
export function secretStoreServerError(
  t: TFunction,
  provider: unknown,
): (error: ApiError) => { fields?: Record<string, string>; message?: string } {
  return (error) => {
    if (error.status === 501) return { message: t('secretStore.codes.feature_disabled') };
    if (!isSecretStoreCode(error.code)) return {};
    const message = t(`secretStore.codes.${error.code}`);
    if (error.code !== 'SECRET_STORE_INVALID' || !isExternal(provider)) return { message };
    const body = (typeof error.body === 'object' && error.body !== null ? error.body : {}) as {
      message?: unknown;
    };
    const raw = typeof body.message === 'string' ? body.message : '';
    // La clé la plus longue d'abord : « approle_mount » ne doit pas être prise pour « mount ».
    const field = [...PROVIDER_SPECS[provider].fields]
      .sort((a, b) => b.key.length - a.key.length)
      .find((candidate) => raw.includes(candidate.key));
    return field ? { message, fields: { [fieldName(provider, field.key)]: 'invalid' } } : { message };
  };
}
