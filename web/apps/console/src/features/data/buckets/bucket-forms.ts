// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import {
  labelsField,
  labelsPayload,
  labelsSchema,
  labelsValue,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';
import type { BucketInput, ContractBucket } from './bucket-api';

/**
 * Forms of a bucket (porting README #68 and #69, legacy `data/bucket/new` and
 * `data/bucket/details`): declaration, definition, new folder. Pure, tested by
 * `bucket-forms.test.ts`.
 *
 * Declaration: an **existing S3 bucket** (Ceph RGW, MinIO, AWS…) or, since 2026-10-27, an
 * **Azure Blob container** (backend `AzureBucketStorageAdapter`), by the storage account key or
 * by an Entra ID service principal. The legacy also offered GCP and "managed": a managed bucket
 * requires a bare-metal infrastructure (400 `MANAGED_BUCKET_ON_BAREMETAL` otherwise) and GCP still has no
 * reader (501 `bucket.gcp`); they are not offered here. The keys are entered in a `secret` field
 * (masked, never read back).
 */
export const bucketCreateGuard = (tenantId: string) => ({
  // `BucketManager#createBucket`: `/bucket/create` on the TENANT since ADR 0096 (before: `/bucket/edit`,
  // which opened writing in all buckets; migrated without loss).
  permission: '/bucket/create',
  resource: { type: 'tenant', id: tenantId },
});

/** Types one can DECLARE from the console (the contract knows others, `BUCKET_TYPES`). */
export const DECLARABLE_BUCKET_TYPES = ['s3', 'azure'] as const;
export type DeclarableBucketType = (typeof DECLARABLE_BUCKET_TYPES)[number];
/** Authentication of an Azure bucket: the account key, or a service principal. */
export const AZURE_AUTHS = ['accountKey', 'servicePrincipal'] as const;
export type AzureAuth = (typeof AZURE_AUTHS)[number];

const NAME_MAX = 128;
const DESCRIPTION_MAX = 2_000;
/** Same pattern as the legacy (`pathValidator`, `s3` case): `s3://` (or `s3a://`, `s3n://`) then a name. */
const S3_PATH = /^s3[an]?:\/\/[A-Za-z0-9][A-Za-z0-9._-]*(\/[A-Za-z0-9._\-/]*)?$/u;
/**
 * The forms read by `AzureBlobLocation` (backend): `https://<account>.blob.core.windows.net/<container>[/<base>]`
 * or `abfss://<container>@<account>.dfs.core.windows.net[/<base>]` (also `abfs`, `wasb`, `wasbs`). Account: 3 to
 * 24 lowercase letters or digits; container: 3 to 63 lowercase letters, digits and isolated hyphens. The server
 * checks again (and rejects `.` and `..`): this pattern serves to show the error under the field, before sending.
 */
const AZURE_HOST = String.raw`[A-Za-z0-9]{3,24}\.(?:blob|dfs)\.[A-Za-z0-9-]+(?:\.[A-Za-z0-9-]+)+`;
const AZURE_CONTAINER = String.raw`(?:\$root|[a-z0-9](?:[a-z0-9]|-(?=[a-z0-9])){2,62})`;
const AZURE_PATH = new RegExp(
  String.raw`^(?:https://${AZURE_HOST}/${AZURE_CONTAINER}|(?:abfss?|wasbs?)://${AZURE_CONTAINER}@${AZURE_HOST})(?:/[^?#\s]*)?$`,
  // Without `i`: a container name is lowercase (the server rejects `Graal-Proof`).
  'u',
);
const AZURE_TRAVERSAL = /(?:^|\/)\.{1,2}(?:\/|$)/u;
/** A GUID or a domain name (`AzureUri#isTenantId`). */
const TENANT_ID = /^[A-Za-z0-9][A-Za-z0-9-]{0,62}(?:\.[A-Za-z0-9-]{1,63}){0,8}$/u;
const ENDPOINT = /^https?:\/\/[^\s/]+(\/\S*)?$/u;

const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
const raw = (value: unknown) => (typeof value === 'string' ? value : '');
const nameSchema = z
  .custom<string>((value) => text(value) !== '', 'required')
  .refine((value) => text(value).length <= NAME_MAX, 'tooLong');
const descriptionSchema = z
  .unknown()
  .optional()
  .refine((value) => text(value).length <= DESCRIPTION_MAX, 'tooLong');
const endpointSchema = (t: TFunction) =>
  z
    .unknown()
    .optional()
    .refine((value) => text(value) === '' || ENDPOINT.test(text(value)), t('bucketManage.errors.endpoint'));

/** An Azure location readable by the backend, with no `.` or `..` segment after the host. */
export const isAzurePath = (value: unknown): boolean => {
  const path = text(value);
  if (!AZURE_PATH.test(path)) return false;
  return !AZURE_TRAVERSAL.test(path.replace(/^[a-z]+:\/\/[^/]+/iu, ''));
};

const typeOf = (values: Record<string, unknown>): DeclarableBucketType =>
  values['type'] === 'azure' ? 'azure' : 's3';
const azureAuthOf = (values: Record<string, unknown>): AzureAuth =>
  values['azureAuth'] === 'servicePrincipal' ? 'servicePrincipal' : 'accountKey';

/**
 * Declaration schema. The rules that depend on the type (and, for Azure, on the authentication) are
 * set by `superRefine`, each on ITS field: a hidden field is never required.
 */
export function bucketSchema(t: TFunction) {
  return z
    .looseObject({
      name: nameSchema,
      description: descriptionSchema,
      type: z.custom<string>(
        (value) =>
          typeof value === 'string' && (DECLARABLE_BUCKET_TYPES as readonly string[]).includes(value),
        'required',
      ),
      endpoint: endpointSchema(t),
      region: z.unknown().optional(),
      labels: labelsSchema,
    })
    .superRefine((values, context) => {
      const issue = (path: string, message: string) =>
        context.addIssue({ code: 'custom', path: [path], message });
      if (typeOf(values) === 's3') {
        if (!text(values['path'])) issue('path', 'required');
        else if (!S3_PATH.test(text(values['path']))) issue('path', t('bucketManage.errors.path'));
        if (!text(values['accessKey'])) issue('accessKey', 'required');
        if (raw(values['secretKey']) === '') issue('secretKey', 'required');
        return;
      }
      if (!text(values['azurePath'])) issue('azurePath', 'required');
      else if (!isAzurePath(values['azurePath'])) issue('azurePath', t('bucketManage.errors.azurePath'));
      if (azureAuthOf(values) === 'accountKey') {
        if (text(values['accountKey']) === '') issue('accountKey', 'required');
        return;
      }
      if (!text(values['tenantId'])) issue('tenantId', 'required');
      else if (!TENANT_ID.test(text(values['tenantId'])))
        issue('tenantId', t('bucketManage.errors.tenantId'));
      if (!text(values['clientId'])) issue('clientId', 'required');
      if (raw(values['clientSecret']) === '') issue('clientSecret', 'required');
    });
}

export const bucketDefaults = (): FormValues => ({
  name: '',
  description: '',
  type: 's3',
  path: '',
  endpoint: '',
  region: '',
  accessKey: '',
  secretKey: '',
  azurePath: '',
  azureAuth: 'accountKey',
  accountKey: '',
  tenantId: '',
  clientId: '',
  clientSecret: '',
  labels: {},
});

const bucketLabelsField = (t: TFunction): FieldSpec => labelsField(t, t('bucketManage.fields.labels'));
const descriptionField = (t: TFunction): FieldSpec => ({
  name: 'description',
  kind: 'textarea',
  label: t('bucketManage.fields.description'),
  rows: 2,
  wide: true,
});
const endpointField = (t: TFunction): FieldSpec => ({
  name: 'endpoint',
  kind: 'text',
  label: t('bucketManage.fields.endpoint'),
  description: t('bucketManage.fields.endpointHelp'),
  placeholder: 'https://s3.fr-par.example.com',
});
const regionField = (t: TFunction): FieldSpec => ({
  name: 'region',
  kind: 'text',
  label: t('bucketManage.fields.region'),
  placeholder: 'fr-par',
});

export function bucketFields(t: TFunction): FieldSpec[] {
  const s3 = (values: Record<string, unknown>) => typeOf(values) === 's3';
  const azure = (values: Record<string, unknown>) => typeOf(values) === 'azure';
  const withKey = (values: Record<string, unknown>) => azure(values) && azureAuthOf(values) === 'accountKey';
  const withPrincipal = (values: Record<string, unknown>) =>
    azure(values) && azureAuthOf(values) === 'servicePrincipal';
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('bucketManage.fields.name'),
      description: t('bucketManage.fields.nameHelp'),
      required: true,
      placeholder: 'raw-measurements',
    },
    {
      name: 'type',
      kind: 'select',
      label: t('bucketManage.fields.type'),
      required: true,
      options: DECLARABLE_BUCKET_TYPES.map((value) => ({
        value,
        label: t(`bucketManage.typeOptions.${value}`),
      })),
    },
    {
      name: 'path',
      kind: 'text',
      label: t('bucketManage.fields.path'),
      description: t('bucketManage.fields.pathHelp'),
      required: true,
      placeholder: 's3://raw-measurements',
      visibleWhen: s3,
    },
    { ...endpointField(t), visibleWhen: s3 },
    { ...regionField(t), visibleWhen: s3 },
    {
      name: 'accessKey',
      kind: 'secret',
      label: t('bucketManage.fields.accessKey'),
      required: true,
      visibleWhen: s3,
    },
    {
      name: 'secretKey',
      kind: 'secret',
      label: t('bucketManage.fields.secretKey'),
      required: true,
      visibleWhen: s3,
    },
    {
      name: 'azurePath',
      kind: 'text',
      label: t('bucketManage.fields.azurePath'),
      description: t('bucketManage.fields.azurePathHelp'),
      required: true,
      placeholder: 'https://myaccount.blob.core.windows.net/measurements',
      visibleWhen: azure,
      wide: true,
    },
    {
      name: 'azureAuth',
      kind: 'select',
      label: t('bucketManage.fields.azureAuth'),
      description: t('bucketManage.fields.azureAuthHelp'),
      required: true,
      options: AZURE_AUTHS.map((value) => ({ value, label: t(`bucketManage.azureAuthOptions.${value}`) })),
      visibleWhen: azure,
    },
    {
      name: 'accountKey',
      kind: 'secret',
      label: t('bucketManage.fields.accountKey'),
      required: true,
      visibleWhen: withKey,
    },
    {
      name: 'tenantId',
      kind: 'text',
      label: t('bucketManage.fields.tenantId'),
      required: true,
      placeholder: '00000000-0000-0000-0000-000000000000',
      visibleWhen: withPrincipal,
    },
    {
      name: 'clientId',
      kind: 'text',
      label: t('bucketManage.fields.clientId'),
      required: true,
      placeholder: '00000000-0000-0000-0000-000000000000',
      visibleWhen: withPrincipal,
    },
    {
      name: 'clientSecret',
      kind: 'secret',
      label: t('bucketManage.fields.clientSecret'),
      required: true,
      visibleWhen: withPrincipal,
    },
    descriptionField(t),
    bucketLabelsField(t),
  ];
}

export function toBucketPayload(values: FormValues): BucketInput {
  const description = text(values['description']);
  const labels = labelsPayload(values['labels']);
  const common = {
    name: text(values['name']),
    ...(description ? { description } : {}),
    ...(labels ? { labels } : {}),
  };
  if (typeOf(values) === 'azure') {
    const path = text(values['azurePath']);
    return {
      ...common,
      uri:
        azureAuthOf(values) === 'accountKey'
          ? { type: 'azure', path, account_key: text(values['accountKey']) }
          : {
              type: 'azure',
              path,
              tenant_id: text(values['tenantId']),
              client_id: text(values['clientId']),
              client_secret: raw(values['clientSecret']),
            },
    };
  }
  const endpoint = text(values['endpoint']);
  const region = text(values['region']);
  return {
    ...common,
    uri: {
      type: 's3',
      path: text(values['path']),
      ...(endpoint ? { endpoint } : {}),
      ...(region ? { region } : {}),
      access_key: text(values['accessKey']),
      secret_key: raw(values['secretKey']),
    },
  };
}

// --- definition ---------------------------------------------------------------------------

/** Endpoint and region: the only modifiable access fields (`checkImmutableUri`), and for S3 only. */
const editsAccess = (bucket: ContractBucket) => bucket.uri?.type === 's3';

export function bucketEditSchema(t: TFunction) {
  return z.object({
    name: nameSchema,
    description: descriptionSchema,
    endpoint: endpointSchema(t),
    region: z.unknown().optional(),
    labels: labelsSchema,
  });
}

export function bucketEditFields(t: TFunction, bucket: ContractBucket): FieldSpec[] {
  return [
    { name: 'name', kind: 'text', label: t('bucketManage.fields.name'), required: true },
    ...(editsAccess(bucket) ? [endpointField(t), regionField(t)] : []),
    descriptionField(t),
    bucketLabelsField(t),
  ];
}

export const bucketEditValues = (bucket: ContractBucket): FormValues => ({
  name: bucket.name ?? '',
  description: bucket.description ?? '',
  endpoint: bucket.uri?.endpoint ?? '',
  region: bucket.uri?.region ?? '',
  labels: labelsValue(bucket.labels),
});

const setOrDelete = <T extends object>(target: T, key: keyof T & string, value: string) => {
  if (value) (target as Record<string, unknown>)[key] = value;
  else delete (target as Record<string, unknown>)[key];
};

/** COMPLETE edited object: cleared fields removed; `uri.path`, `type` and the keys are never touched. */
export function toBucketEditPayload(bucket: ContractBucket, values: FormValues): ContractBucket {
  const next: ContractBucket = { ...bucket, name: text(values['name']) };
  setOrDelete(next, 'description', text(values['description']));
  const labels = labelsPayload(values['labels']);
  if (labels) next.labels = labels;
  else delete next.labels;
  if (editsAccess(bucket) && bucket.uri) {
    const uri = { ...bucket.uri };
    setOrDelete(uri, 'endpoint', text(values['endpoint']));
    setOrDelete(uri, 'region', text(values['region']));
    next.uri = uri;
  }
  return next;
}

// --- new folder ----------------------------------------------------------------------

/** A single level: no `/`, no leading or trailing space, no `.`/`..`; at most 255 characters. */
export const isFolderName = (value: unknown): value is string =>
  typeof value === 'string' &&
  value.length > 0 &&
  value.length <= 255 &&
  value === value.trim() &&
  !value.includes('/') &&
  value !== '.' &&
  value !== '..';

export const folderSchema = (t: TFunction) =>
  z.object({ name: z.custom<string>(isFolderName, t('bucketManage.folder.invalid')) });

export const folderFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'name',
    kind: 'text',
    label: t('bucketManage.folder.name'),
    description: t('bucketManage.folder.nameHelp'),
    required: true,
    placeholder: 'archives',
  },
];
