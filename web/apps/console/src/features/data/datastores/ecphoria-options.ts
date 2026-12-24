// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldSpec, FormValues } from '@/components/patterns';
import {
  ECPHORIA_EMBEDDING_PROVIDERS,
  ECPHORIA_KEY_ROLES,
  ECPHORIA_LEXICAL_PROFILES,
  type ContractDataStore,
  type DataStoreInput,
  type EcphoriaClientKey,
  type EcphoriaEmbedding,
  type EcphoriaExternalClient,
  type EcphoriaKeyRole,
} from './datastore-api';

/**
 * The options of an Ecphoria store (ADR 0126): index (embeddings provider, lexical profile — fixed at
 * creation) and access (client keys declared by their SHA-256 FINGERPRINT, external clients by namespace and
 * pod labels — modifiable afterwards, `PATCH` of `/options/client_keys` and `/options/external_clients`).
 * The rules copy the server's `EcphoriaDataStoreOptions.validate()`, which remains the judge (400
 * `DATASTORE_INVALID` naming the field); the form values are flat (`ec…`), the rows of `rows` fields
 * are strings (`pod_labels` is written `key=value,key=value`).
 */

export const MAX_CLIENT_KEYS = 20;
export const MAX_EXTERNAL_CLIENTS = 20;
export const MAX_POD_LABELS = 10;
export const MAX_DIMENSION = 8192;

const NAME = /^[a-z0-9]([a-z0-9_-]{0,61}[a-z0-9])?$/u;
const SHA256 = /^[0-9a-f]{64}$/u;
const DNS_LABEL = /^[a-z0-9]([-a-z0-9]{0,61}[a-z0-9])?$/u;
const LABEL_NAME = /^[A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?$/u;
const LABEL_VALUE = /^([A-Za-z0-9]([-A-Za-z0-9_.]{0,61}[A-Za-z0-9])?)?$/u;
const PROVIDER_URL = /^https?:\/\/[^\s"'\\]{1,2040}$/u;

/** The names of an Ecphoria store's secrets, as the server sets them (never their value). */
export const ECPHORIA_SECRETS = [
  { name: 'read-only-api-key', mode: 'read' },
  { name: 'write-api-key', mode: 'write' },
  { name: 'admin-api-key', mode: 'admin' },
] as const;

/** The fingerprint to enter, for the command given as help: `printf %s "$KEY" | sha256sum`. */
export const FINGERPRINT_COMMAND = 'printf %s "$KEY" | sha256sum';

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');

type Row = Record<string, string>;
export const asRows = (value: unknown): Row[] =>
  Array.isArray(value)
    ? value.map((row) =>
        Object.fromEntries(
          Object.entries((row ?? {}) as Record<string, unknown>).map(([key, cell]) => [
            key,
            String(cell ?? ''),
          ]),
        ),
      )
    : [];
const blank = (row: Row) => Object.values(row).every((cell) => cell.trim() === '');

/** `app=corpus,tier=job` → `{app: 'corpus', tier: 'job'}`; `undefined` when a pair is malformed. */
export function parsePodLabels(value: string): Record<string, string> | undefined {
  const labels: Record<string, string> = {};
  for (const part of value.split(',')) {
    const pair = part.trim();
    if (pair === '') continue;
    const at = pair.indexOf('=');
    if (at < 1) return undefined;
    const key = pair.slice(0, at).trim();
    const val = pair.slice(at + 1).trim();
    if (!LABEL_NAME.test(key) || !LABEL_VALUE.test(val) || key in labels) return undefined;
    labels[key] = val;
  }
  return labels;
}

export const formatPodLabels = (labels: Record<string, string> | undefined): string =>
  Object.entries(labels ?? {})
    .map(([key, value]) => `${key}=${value}`)
    .join(',');

// ── Fields ────────────────────────────────────────────────────────────────────

/** The index: embeddings provider and lexical profile — fixed at creation. */
export function ecphoriaIndexFields(t: TFunction): FieldSpec[] {
  const embedded = (values: FormValues) =>
    ['ollama', 'openai_compatible', 'local'].includes(String(values['ecEmbeddingProvider'] ?? 'none'));
  return [
    {
      name: 'ecEmbeddingProvider',
      kind: 'select',
      label: t('datastores.ecphoria.fields.provider'),
      description: t('datastores.ecphoria.fields.providerHelp'),
      options: ECPHORIA_EMBEDDING_PROVIDERS.map((value) => ({
        value,
        label: t(`datastores.ecphoria.providers.${value}`),
      })),
    },
    {
      name: 'ecLexicalProfile',
      kind: 'select',
      label: t('datastores.ecphoria.fields.lexical'),
      description: t('datastores.ecphoria.fields.lexicalHelp'),
      options: ECPHORIA_LEXICAL_PROFILES.map((value) => ({
        value,
        label: t(`datastores.ecphoria.lexicalProfiles.${value}`),
      })),
    },
    {
      name: 'ecEmbeddingModel',
      kind: 'text',
      label: t('datastores.ecphoria.fields.model'),
      description: t('datastores.ecphoria.fields.modelHelp'),
      visibleWhen: embedded,
    },
    {
      name: 'ecEmbeddingDimension',
      kind: 'text',
      label: t('datastores.ecphoria.fields.dimension'),
      description: t('datastores.ecphoria.fields.dimensionHelp', { max: MAX_DIMENSION }),
      visibleWhen: embedded,
    },
    {
      name: 'ecEmbeddingUrl',
      kind: 'text',
      label: t('datastores.ecphoria.fields.providerUrl'),
      description: t('datastores.ecphoria.fields.providerUrlHelp'),
      placeholder: 'http://ollama.example.svc:11434',
      wide: true,
      visibleWhen: embedded,
    },
  ];
}

/** The two lists modifiable after creation: keys (by fingerprint) and external clients. */
export function ecphoriaAccessFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'ecClientKeys',
      kind: 'rows',
      label: t('datastores.ecphoria.fields.clientKeys'),
      description: t('datastores.ecphoria.fields.clientKeysHelp', { command: FINGERPRINT_COMMAND }),
      max: MAX_CLIENT_KEYS,
      columns: [
        {
          name: 'name',
          label: t('datastores.ecphoria.columns.keyName'),
          kind: 'text',
          mono: true,
          placeholder: 'search-engine-of',
        },
        {
          name: 'role',
          label: t('datastores.ecphoria.columns.keyRole'),
          kind: 'select',
          initial: 'reader',
          options: ECPHORIA_KEY_ROLES.map((role) => ({
            value: role,
            label: t(`datastores.ecphoria.roles.${role}`),
          })),
        },
        {
          name: 'sha256',
          label: t('datastores.ecphoria.columns.fingerprint'),
          kind: 'text',
          mono: true,
          placeholder: '64 hex',
        },
      ],
    },
    {
      name: 'ecExternalClients',
      kind: 'rows',
      label: t('datastores.ecphoria.fields.externalClients'),
      description: t('datastores.ecphoria.fields.externalClientsHelp'),
      max: MAX_EXTERNAL_CLIENTS,
      columns: [
        {
          name: 'namespace',
          label: t('datastores.ecphoria.columns.namespace'),
          kind: 'text',
          mono: true,
          placeholder: 'search-engine',
        },
        {
          name: 'labels',
          label: t('datastores.ecphoria.columns.podLabels'),
          kind: 'text',
          mono: true,
          placeholder: 'app=api,tier=web',
        },
      ],
    },
  ];
}

// ── Values, schemas, payloads ─────────────────────────────────────────────────

export const ecphoriaDefaults = (): FormValues => ({
  ecEmbeddingProvider: 'none',
  ecLexicalProfile: 'default',
  ecEmbeddingModel: '',
  ecEmbeddingDimension: '',
  ecEmbeddingUrl: '',
  ecClientKeys: [],
  ecExternalClients: [],
});

/** The values of the access form of an existing store. */
export const accessValues = (store: ContractDataStore): FormValues => ({
  ecClientKeys: (store.options?.client_keys ?? []).map((key) => ({
    name: key.name,
    role: key.role,
    sha256: key.sha256,
  })),
  ecExternalClients: (store.options?.external_clients ?? []).map((client) => ({
    namespace: client.namespace,
    labels: formatPodLabels(client.pod_labels),
  })),
});

type Issue = { path: string; message: string };

function accessIssues(t: TFunction, values: FormValues): Issue[] {
  const issues: Issue[] = [];
  const keys = asRows(values['ecClientKeys']).filter((row) => !blank(row));
  if (keys.length > MAX_CLIENT_KEYS)
    issues.push({
      path: 'ecClientKeys',
      message: t('datastores.ecphoria.errors.tooManyKeys', { max: MAX_CLIENT_KEYS }),
    });
  const seen = new Set<string>();
  keys.forEach((row, index) => {
    const at = { row: index + 1 };
    const name = text(row['name']);
    const sha = text(row['sha256']);
    let message: string | undefined;
    if (!NAME.test(name)) message = t('datastores.ecphoria.errors.keyName', at);
    else if (seen.has(name)) message = t('datastores.ecphoria.errors.keyDuplicate', { ...at, name });
    else if (!(ECPHORIA_KEY_ROLES as readonly string[]).includes(text(row['role'])))
      message = t('datastores.ecphoria.errors.keyRole', at);
    else if (!SHA256.test(sha)) message = t('datastores.ecphoria.errors.fingerprint', at);
    seen.add(name);
    if (message && !issues.some((issue) => issue.path === 'ecClientKeys'))
      issues.push({ path: 'ecClientKeys', message });
  });
  const clients = asRows(values['ecExternalClients']).filter((row) => !blank(row));
  if (clients.length > MAX_EXTERNAL_CLIENTS)
    issues.push({
      path: 'ecExternalClients',
      message: t('datastores.ecphoria.errors.tooManyClients', { max: MAX_EXTERNAL_CLIENTS }),
    });
  clients.forEach((row, index) => {
    const at = { row: index + 1 };
    const labels = parsePodLabels(text(row['labels']));
    let message: string | undefined;
    if (!DNS_LABEL.test(text(row['namespace']))) message = t('datastores.ecphoria.errors.namespace', at);
    else if (!labels || Object.keys(labels).length === 0)
      message = t('datastores.ecphoria.errors.podLabels', at);
    else if (Object.keys(labels).length > MAX_POD_LABELS)
      message = t('datastores.ecphoria.errors.podLabelsMax', { ...at, max: MAX_POD_LABELS });
    if (message && !issues.some((issue) => issue.path === 'ecExternalClients'))
      issues.push({ path: 'ecExternalClients', message });
  });
  return issues;
}

/** The schema of the access form alone (keys and clients), on the record's tab. */
export const accessSchema = (t: TFunction) =>
  z.custom<FormValues>().superRefine((values, context) => {
    for (const issue of accessIssues(t, values))
      context.addIssue({ code: 'custom', path: [issue.path], message: issue.message });
  });

/** The refusals of the creation's "Ecphoria options" step: index + access. */
export function ecphoriaIssues(t: TFunction, values: FormValues): Issue[] {
  const issues: Issue[] = [];
  const add = (path: string, message: string) => issues.push({ path, message });
  const provider = text(values['ecEmbeddingProvider']) || 'none';
  if (!(ECPHORIA_EMBEDDING_PROVIDERS as readonly string[]).includes(provider))
    add('ecEmbeddingProvider', t('datastores.ecphoria.errors.provider'));
  if (
    !(ECPHORIA_LEXICAL_PROFILES as readonly string[]).includes(text(values['ecLexicalProfile']) || 'default')
  )
    add('ecLexicalProfile', t('datastores.ecphoria.errors.lexical'));
  const dimension = text(values['ecEmbeddingDimension']);
  if (provider !== 'none') {
    if (
      dimension !== '' &&
      !(/^\d+$/u.test(dimension) && Number(dimension) >= 1 && Number(dimension) <= MAX_DIMENSION)
    )
      add('ecEmbeddingDimension', t('datastores.ecphoria.errors.dimension', { max: MAX_DIMENSION }));
    const url = text(values['ecEmbeddingUrl']);
    if (url !== '' && !PROVIDER_URL.test(url))
      add('ecEmbeddingUrl', t('datastores.ecphoria.errors.providerUrl'));
    if ((provider === 'ollama' || provider === 'openai_compatible') && url === '')
      add('ecEmbeddingUrl', t('datastores.ecphoria.errors.providerUrlRequired'));
  }
  return [...issues, ...accessIssues(t, values)];
}

export function toEmbedding(values: FormValues): EcphoriaEmbedding {
  const provider = (text(values['ecEmbeddingProvider']) || 'none') as EcphoriaEmbedding['provider'];
  if (provider === 'none') return { provider };
  const model = text(values['ecEmbeddingModel']);
  const dimension = text(values['ecEmbeddingDimension']);
  const url = text(values['ecEmbeddingUrl']);
  return {
    provider,
    ...(model ? { model } : {}),
    ...(dimension ? { dimension: Number(dimension) } : {}),
    ...(url ? { url } : {}),
  };
}

export const toClientKeys = (values: FormValues): EcphoriaClientKey[] =>
  asRows(values['ecClientKeys'])
    .filter((row) => !blank(row))
    .map((row) => ({
      name: text(row['name']),
      role: text(row['role']) as EcphoriaKeyRole,
      sha256: text(row['sha256']).toLowerCase(),
    }));

export const toExternalClients = (values: FormValues): EcphoriaExternalClient[] =>
  asRows(values['ecExternalClients'])
    .filter((row) => !blank(row))
    .map((row) => ({
      namespace: text(row['namespace']),
      pod_labels: parsePodLabels(text(row['labels'])) ?? {},
    }));

/** The `options` of an Ecphoria `POST /datastores`. */
export function toEcphoriaOptions(values: FormValues): DataStoreInput['options'] {
  const keys = toClientKeys(values);
  const clients = toExternalClients(values);
  return {
    engine: 'ecphoria',
    embedding: toEmbedding(values),
    lexical_profile: text(values['ecLexicalProfile']) === 'multilingual' ? 'multilingual' : 'default',
    ...(keys.length > 0 ? { client_keys: keys } : {}),
    ...(clients.length > 0 ? { external_clients: clients } : {}),
  };
}

/**
 * The COMPLETE store with its edited keys and clients: `toJsonPatch` only emits `/options/client_keys` and
 * `/options/external_clients`. An emptied list is removed, unless it did not exist (nothing to emit).
 */
export function toAccessPayload(store: ContractDataStore, values: FormValues): ContractDataStore {
  const options = { ...(store.options ?? { engine: 'ecphoria' }) };
  const keys = toClientKeys(values);
  const clients = toExternalClients(values);
  if (keys.length > 0) options.client_keys = keys;
  else delete options.client_keys;
  if (clients.length > 0) options.external_clients = clients;
  else delete options.external_clients;
  return { ...store, options };
}
