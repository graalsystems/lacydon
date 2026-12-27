// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { ContractIdentity, ContractInstanceType, ContractProject } from '@/api/contract';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import type { ContractBucket } from '@/features/data/buckets/bucket-api';
import type { UsableInfrastructure } from '@/features/runs/infrastructure-choice';
import { descriptionField, edited, oneOf, optionalText, text, withText } from '../shared/form-helpers';
import { BRIDGE_TYPES, YARN_METADATA, type BridgeInput, type ContractBridge } from './bridge-api';

/**
 * Form of a bridge (lot L5, YARN bridge of ADR 0054). Pure, tested by `bridge-forms.test.ts`.
 *
 * A `yarn` bridge is described by its `metadata`, not by a typed `configuration`: the
 * server returns the Hadoop client files (`YarnClientConfig`). Four keys are required
 * (`BridgeManager#checkYarnBridge`, 400 `INVALID_DEFINITION` otherwise): the project, the identity,
 * the infrastructure and the bucket. Three are optional: `mode` (`local` or `distributed`, platform
 * default otherwise), `instance_type` (the smallest type without GPU otherwise) and `s3_endpoint`.
 *
 * `bucket` is the S3 NAME of the bucket (the host of `s3://<name>/…` of its `uri.path`), not its id:
 * this is what `LowCodeS3Credentials#resolveNamed` compares (`s3BucketName`).
 *
 * Selectors (Radix) have no empty value: "platform default" and "automatic"
 * are sentinel values, never sent.
 */
export const MODE_DEFAULT = 'default';
export const YARN_MODES = ['distributed', 'local'] as const;
export const INSTANCE_TYPE_AUTO = 'auto';

/** The four mandatory fields of a `yarn` bridge, by form field name. */
export const YARN_REQUIRED_FIELDS = ['projectId', 'identityId', 'infrastructureId', 'bucket'] as const;

const isYarn = (values: Record<string, unknown>) => values['type'] === 'yarn';
const HTTP_URL = /^https?:\/\/[^\s/?#]+\S*$/u;

/**
 * S3 name of a graal bucket, like `LowCodeS3Credentials#s3BucketName`: `s3` or `managed` URI
 * only, host of its `path` (`s3://energie-demo/raw` → `energie-demo`); `undefined` otherwise.
 */
export function s3BucketName(bucket: ContractBucket): string | undefined {
  const uri = bucket.uri;
  if (!uri || (uri.type !== 's3' && uri.type !== 'managed')) return undefined;
  const match = /^[A-Za-z][A-Za-z0-9+.-]*:\/\/([^/?#:@\s]+)/u.exec(text(uri.path));
  return match?.[1];
}

export type BridgeCatalogs = {
  projects: FieldOption[];
  identities: FieldOption[];
  infrastructures: FieldOption[];
  buckets: FieldOption[];
  instanceTypes: FieldOption[];
};

export const EMPTY_CATALOGS: BridgeCatalogs = {
  projects: [],
  identities: [],
  infrastructures: [],
  buckets: [],
  instanceTypes: [],
};

const withId = <T extends { id?: string }>(item: T): item is T & { id: string } =>
  typeof item.id === 'string' && item.id !== '';

export const projectOptions = (projects: ContractProject[] | undefined): FieldOption[] =>
  (projects ?? [])
    .filter(withId)
    .map((project) => ({ value: project.id, label: project.name || project.id }));

/** A locked identity cannot be used: it is not offered (like the job wizard). */
export const identityOptions = (identities: ContractIdentity[] | undefined): FieldOption[] =>
  (identities ?? [])
    .filter(withId)
    .filter((identity) => identity.locked !== true)
    .map((identity) => ({ value: identity.id, label: identity.name || identity.id }));

export const infrastructureOptions = (infrastructures: UsableInfrastructure[]): FieldOption[] =>
  infrastructures.map((item) => ({
    value: item.id,
    label: item.detail ? `${item.name} · ${item.detail}` : item.name,
  }));

/** One choice per S3 NAME (two graal buckets with the same name make only one: the backend refuses ambiguity). */
export function bucketOptions(buckets: ContractBucket[] | undefined): FieldOption[] {
  const options = new Map<string, FieldOption>();
  for (const bucket of buckets ?? []) {
    const name = s3BucketName(bucket);
    if (!name || options.has(name)) continue;
    const label = bucket.name && bucket.name !== name ? `${bucket.name} · s3://${name}` : `s3://${name}`;
    options.set(name, { value: name, label });
  }
  return [...options.values()];
}

export const instanceTypeOptions = (
  t: TFunction,
  types: ContractInstanceType[] | undefined,
): FieldOption[] => [
  { value: INSTANCE_TYPE_AUTO, label: t('admin.bridges.instanceTypes.auto') },
  ...(types ?? []).filter(withId).map((type) => ({
    value: type.id,
    label: [type.id, type.cpus ? `${type.cpus} vCPU` : '', type.memory ?? ''].filter(Boolean).join(' · '),
  })),
];

/**
 * An already saved value that the catalog does not list (identity one cannot read, deleted
 * bucket) stays selected: without it, the selector would show empty.
 */
export function withCurrent(options: FieldOption[], value: unknown): FieldOption[] {
  const current = text(value);
  return current === '' || options.some((option) => option.value === current)
    ? options
    : [...options, { value: current, label: current }];
}

export function bridgeSchema(t: TFunction) {
  return z
    .object({
      type: oneOf(BRIDGE_TYPES),
      description: optionalText(),
      projectId: z.unknown().optional(),
      identityId: z.unknown().optional(),
      infrastructureId: z.unknown().optional(),
      bucket: z.unknown().optional(),
      mode: z.unknown().optional(),
      instanceType: z.unknown().optional(),
      s3Endpoint: z.unknown().optional(),
    })
    .superRefine((values, context) => {
      if (!isYarn(values)) return;
      for (const field of YARN_REQUIRED_FIELDS)
        if (text(values[field]) === '')
          context.addIssue({ code: 'custom', path: [field], message: 'required' });
      const mode = text(values.mode);
      if (mode !== '' && mode !== MODE_DEFAULT && !(YARN_MODES as readonly string[]).includes(mode))
        context.addIssue({ code: 'custom', path: ['mode'], message: 'invalid' });
      const endpoint = text(values.s3Endpoint);
      if (endpoint !== '' && !HTTP_URL.test(endpoint))
        context.addIssue({
          code: 'custom',
          path: ['s3Endpoint'],
          message: t('admin.bridges.errors.endpoint'),
        });
    });
}

export const bridgeDefaults = (): FormValues => ({
  type: 'yarn',
  description: '',
  projectId: '',
  identityId: '',
  infrastructureId: '',
  bucket: '',
  mode: MODE_DEFAULT,
  instanceType: INSTANCE_TYPE_AUTO,
  s3Endpoint: '',
});

const metadataText = (bridge: ContractBridge, key: string) => {
  const value = bridge.metadata?.[key];
  if (typeof value === 'string') return value.trim();
  return typeof value === 'number' || typeof value === 'boolean' ? String(value) : '';
};

/** Values of the form of an existing bridge (Definition tab). */
export function bridgeValuesOf(bridge: ContractBridge): FormValues {
  return {
    type: bridge.type ?? 'yarn',
    description: bridge.description ?? '',
    projectId: metadataText(bridge, YARN_METADATA.project),
    identityId: metadataText(bridge, YARN_METADATA.identity),
    infrastructureId: metadataText(bridge, YARN_METADATA.infrastructure),
    bucket: metadataText(bridge, YARN_METADATA.bucket),
    mode: metadataText(bridge, YARN_METADATA.mode) || MODE_DEFAULT,
    instanceType: metadataText(bridge, YARN_METADATA.instanceType) || INSTANCE_TYPE_AUTO,
    s3Endpoint: metadataText(bridge, YARN_METADATA.s3Endpoint),
  };
}

export function bridgeFields(
  t: TFunction,
  catalogs: BridgeCatalogs = EMPTY_CATALOGS,
  { mode = 'create', current = {} }: { mode?: 'create' | 'edit'; current?: FormValues } = {},
): FieldSpec[] {
  const fields: FieldSpec[] = [
    {
      name: 'type',
      kind: 'select',
      label: t('admin.bridges.fields.type'),
      required: true,
      options: BRIDGE_TYPES.map((type) => ({ value: type, label: t(`admin.bridges.types.${type}`) })),
    },
    {
      name: 'projectId',
      kind: 'select',
      label: t('admin.bridges.fields.project'),
      description: t('admin.bridges.fields.projectHelp'),
      required: true,
      options: withCurrent(catalogs.projects, current['projectId']),
      visibleWhen: isYarn,
    },
    {
      name: 'identityId',
      kind: 'select',
      label: t('admin.bridges.fields.identity'),
      description: t('admin.bridges.fields.identityHelp'),
      required: true,
      options: withCurrent(catalogs.identities, current['identityId']),
      visibleWhen: isYarn,
    },
    {
      name: 'infrastructureId',
      kind: 'select',
      label: t('admin.bridges.fields.infrastructure'),
      description: t('admin.bridges.fields.infrastructureHelp'),
      required: true,
      options: withCurrent(catalogs.infrastructures, current['infrastructureId']),
      visibleWhen: isYarn,
    },
    {
      name: 'bucket',
      kind: 'select',
      label: t('admin.bridges.fields.bucket'),
      description: t('admin.bridges.fields.bucketHelp'),
      required: true,
      options: withCurrent(catalogs.buckets, current['bucket']),
      visibleWhen: isYarn,
    },
    {
      name: 'mode',
      kind: 'select',
      label: t('admin.bridges.fields.mode'),
      description: t('admin.bridges.fields.modeHelp'),
      options: ([MODE_DEFAULT, ...YARN_MODES] as const).map((value) => ({
        value,
        label: t(`admin.bridges.modes.${value}`),
      })),
      visibleWhen: isYarn,
    },
    {
      name: 'instanceType',
      kind: 'select',
      label: t('admin.bridges.fields.instanceType'),
      description: t('admin.bridges.fields.instanceTypeHelp'),
      options: withCurrent(catalogs.instanceTypes, current['instanceType']),
      visibleWhen: isYarn,
    },
    {
      name: 's3Endpoint',
      kind: 'text',
      label: t('admin.bridges.fields.s3Endpoint'),
      description: t('admin.bridges.fields.s3EndpointHelp'),
      placeholder: 'https://s3.example.org',
      visibleWhen: isYarn,
      wide: true,
    },
    descriptionField(t('admin.bridges.fields.description')),
  ];
  // The type of a bridge does not change after its creation (its job and tokens depend on it).
  return mode === 'edit' ? fields.filter((field) => field.name !== 'type') : fields;
}

/** The metadata of a `yarn` bridge: the four mandatory ones, then the optional ones filled in. */
export function yarnMetadata(values: FormValues): Record<string, string> {
  const metadata: Record<string, string> = {
    [YARN_METADATA.project]: text(values['projectId']),
    [YARN_METADATA.identity]: text(values['identityId']),
    [YARN_METADATA.infrastructure]: text(values['infrastructureId']),
    [YARN_METADATA.bucket]: text(values['bucket']),
  };
  const mode = text(values['mode']);
  if (mode !== '' && mode !== MODE_DEFAULT) metadata[YARN_METADATA.mode] = mode;
  const instanceType = text(values['instanceType']);
  if (instanceType !== '' && instanceType !== INSTANCE_TYPE_AUTO)
    metadata[YARN_METADATA.instanceType] = instanceType;
  const endpoint = text(values['s3Endpoint']);
  if (endpoint !== '') metadata[YARN_METADATA.s3Endpoint] = endpoint;
  return metadata;
}

export function toBridgePayload(values: FormValues): BridgeInput {
  const type = BRIDGE_TYPES.find((candidate) => candidate === values['type']) ?? 'yarn';
  return {
    type,
    ...withText(values, 'description'),
    metadata: type === 'yarn' ? yarnMetadata(values) : {},
  };
}

/**
 * COMPLETE edited object, which `toJsonPatch` compares with the bridge read: only `description` and the keys of
 * the YARN bridge change. The other metadata stay; an optional one emptied (or reset to default)
 * is removed. `configuration` (rendered on read) is never touched.
 */
export function toBridgeEditPayload(bridge: ContractBridge, values: FormValues): Record<string, unknown> {
  const next = edited(bridge as Record<string, unknown>, values, ['description']);
  if (bridge.type !== 'yarn') return next;
  const metadata: Record<string, unknown> = { ...bridge.metadata };
  for (const key of Object.values(YARN_METADATA)) delete metadata[key];
  return { ...next, metadata: { ...metadata, ...yarnMetadata(values) } };
}

/**
 * To add to any NON-empty JSON Patch of a `yarn` bridge. `BridgeHandler#updateBridge` applies the patch
 * to the bridge as `findBridgeById` returns it — `configuration` filled with the client files, token
 * included for whoever can modify the bridge — then `updateBridge` saves this `configuration` in the
 * database (`s_system.bridge`, read on 2026-10-19); `findBridges` would then return it as is to any
 * reader. Emptying `configuration` in the same patch prevents saving the token: the server
 * renders the files on every read anyway (`YarnClientConfig`). To remove when the backend
 * no longer patches the enriched bridge.
 */
export const CLEAR_RENDERED_CONFIGURATION: JsonPatchOperation = {
  op: 'replace',
  path: '/configuration',
  value: {},
};

export const bridgePatch = (
  bridge: ContractBridge,
  operations: JsonPatchOperation[],
): JsonPatchOperation[] =>
  operations.length > 0 && bridge.type === 'yarn'
    ? [...operations, CLEAR_RENDERED_CONFIGURATION]
    : operations;
