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
 * "Secret store" form (ADR 0095): FLAT values (`<prefix>_<key>`), a declarative
 * table per provider, and `toSecretStoreInput` which rebuilds `SecretStoreInput`. Pure, tested
 * by `secret-store-forms.test.ts`. Same rules as the server BEFORE the network; the server remains the judge
 * (400 `SECRET_STORE_INVALID`, and its connection check before saving).
 *
 * Credentials are NEVER pre-filled (the server only returns their names): a field left empty
 * is not sent, and the server keeps the previous value — except on a change of provider, where it
 * requires them all.
 */
type StoreKey = keyof typeof secretStoreFr.keys;
type StoreAuth = keyof typeof secretStoreFr.auths;

type Field = {
  /** Contract key (`parameters` or `credentials`). */
  key: StoreKey;
  kind: 'parameter' | 'credential';
  /** Visible only for these authentication methods (absent = always). */
  auth?: StoreAuth[];
  /** Mandatory (a credential is only so at the first designation of this provider). */
  required?: boolean;
  placeholder?: string;
};

type ProviderSpec = { prefix: string; auths: StoreAuth[]; ambientAuth: StoreAuth | ''; fields: Field[] };

/** The parameters and credentials of each provider, as `SecretStore.parameters` describes them. */
export const PROVIDER_SPECS: Record<ExternalProvider, ProviderSpec> = {
  'azure-key-vault': {
    prefix: 'azure',
    auths: ['client-secret', 'managed-identity'],
    ambientAuth: 'managed-identity',
    fields: [
      { key: 'vault_url', kind: 'parameter', required: true, placeholder: 'https://<name>.vault.azure.net' },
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

/** The providers the form offers: those the platform allows (`providers`). */
export function offeredProviders(store: SecretStore | undefined): ExternalProvider[] {
  const allowed = store?.providers ?? [];
  return SECRET_STORE_PROVIDERS.filter((provider) => allowed.includes(provider));
}

/** The offered authentication methods: the ambient identity only if the platform opens it. */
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
 * A credential is missing if it is required by the chosen method AND the server does not already have it
 * (same provider, name in `credentials_set`).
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

/** The starting values: those of the designated vault (parameters only, never a credential). */
export function secretStoreValues(store: SecretStore | undefined): FormValues {
  const offered = offeredProviders(store);
  const current = isExternal(store?.provider) ? store.provider : offered[0];
  // A first designation writes into the external vault; after that, the setting of the designated vault.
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
 * `SecretStoreInput`: the non-empty parameters of the chosen provider and its method, and only the
 * TYPED credentials (an empty field keeps the previous value on the server side).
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

/** The parameters of a vault as they can be displayed (none is secret, ADR 0095 §3). */
export function displayedParameters(store: SecretStore): [string, string][] {
  return Object.entries(store.parameters ?? {}).sort(([a], [b]) => a.localeCompare(b));
}

/**
 * A named refusal of the vault → its translated text (form banner), and, for
 * `SECRET_STORE_INVALID`, the field it names (`vault_url`, `address`…) when it is recognized.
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
    // The longest key first: "approle_mount" must not be taken for "mount".
    const field = [...PROVIDER_SPECS[provider].fields]
      .sort((a, b) => b.key.length - a.key.length)
      .find((candidate) => raw.includes(candidate.key));
    return field ? { message, fields: { [fieldName(provider, field.key)]: 'invalid' } } : { message };
  };
}
