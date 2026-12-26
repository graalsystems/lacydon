// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import {
  labelsField,
  labelsPayload,
  labelsSchema,
  labelsValue,
  type FieldOption,
  type FieldSpec,
  type FormValues,
  keepingCurrent,
} from '@/components/patterns';
import { descriptionField, edited, oneOf, optionalText, text, withText } from '../shared/form-helpers';
import { MANAGED_ENGINES, STREAM_ENGINES, type ManagedEngine, type StreamInput } from './stream-api';

/**
 * Form of a stream. Pure, tested by `stream-forms.test.ts`.
 *
 * The engine decides the fields: MANAGED Kafka or Pulsar (infrastructure + instance type, same
 * selectors as workspaces; `key=value` configuration for Kafka), or EXTERNAL stream
 * (optional username and password). A single node per managed stream (`number_brokers: 1`): the
 * backend refuses more with 501 `stream.multi-node`.
 *
 * The Kafka configuration is typed as `key=value` lines (and not through the `keyvalue` field of the
 * patterns, which does not add a first pair — trap recorded in `apps/console/CLAUDE.md`). The
 * keys set by the platform (listeners, quorum, directories, heap) are refused by the SERVER,
 * with 400 `STREAM_INVALID`: the console translates this refusal, it does not duplicate the list.
 */
export const TOPIC_NAME = /^[a-z0-9][a-z0-9._-]{0,248}$/u;

/** A Kafka configuration key: the grammar the server accepts (`log.retention.hours`). */
export const CONF_KEY = /^[a-z][a-z0-9-]*(\.[a-z0-9-]+)*$/u;

/**
 * `identities`: the unlocked identities (machine accounts) of the tenant, like the job creation
 * wizard. `identity_id` is MANDATORY for EVERY stream, managed or external: the column
 * `s_system.stream.identity_id` is NOT NULL, and the server otherwise answers 400 `MISSING_PARAMETER`
 * (field `identity_id`) — measured on dev on 2026-10-19.
 */
export type StreamCatalogs = {
  instanceTypes: FieldOption[];
  infrastructures: FieldOption[];
  identities: FieldOption[];
};

const isManaged = (values: Record<string, unknown>) =>
  MANAGED_ENGINES.some((engine) => engine === values['engine']);

/** `key=value` per line (empty lines and `#` ignored); `undefined` if a line is unreadable. */
export function parseConf(value: unknown): Record<string, string> | undefined {
  const conf: Record<string, string> = {};
  for (const raw of (typeof value === 'string' ? value : '').split(/\r?\n/u)) {
    const line = raw.trim();
    if (line === '' || line.startsWith('#')) continue;
    const at = line.indexOf('=');
    const key = at > 0 ? line.slice(0, at).trim() : '';
    if (!CONF_KEY.test(key)) return undefined;
    conf[key] = line.slice(at + 1).trim();
  }
  return conf;
}

export function streamSchema(t: TFunction, catalogs: StreamCatalogs) {
  return z
    .object({
      name: z
        .custom<string>((value) => text(value) !== '', 'required')
        .refine((value) => TOPIC_NAME.test(text(value)), t('admin.streams.errors.name')),
      engine: oneOf(STREAM_ENGINES),
      identity: oneOf(catalogs.identities.map((option) => option.value)),
      description: optionalText(),
      infrastructure: z.unknown().optional(),
      instanceType: z.unknown().optional(),
      conf: z.unknown().optional(),
      username: optionalText(),
      password: z.unknown().optional(),
      labels: labelsSchema,
    })
    .superRefine((values, context) => {
      if (!isManaged(values)) return;
      if (!catalogs.infrastructures.some((option) => option.value === values.infrastructure))
        context.addIssue({ code: 'custom', path: ['infrastructure'], message: 'required' });
      if (!catalogs.instanceTypes.some((option) => option.value === values.instanceType))
        context.addIssue({ code: 'custom', path: ['instanceType'], message: 'required' });
      if (values.engine === 'kafka' && parseConf(values.conf) === undefined)
        context.addIssue({ code: 'custom', path: ['conf'], message: t('admin.streams.errors.conf') });
    });
}

/** A single infrastructure: taken automatically, as for workspaces. */
export const streamDefaults = (catalogs: StreamCatalogs): FormValues => ({
  name: '',
  engine: 'kafka',
  identity: catalogs.identities.length === 1 ? (catalogs.identities[0]?.value ?? '') : '',
  description: '',
  infrastructure: catalogs.infrastructures.length === 1 ? (catalogs.infrastructures[0]?.value ?? '') : '',
  instanceType: catalogs.instanceTypes[0]?.value ?? '',
  conf: '',
  username: '',
  password: '',
  labels: {},
});

export function streamFields(t: TFunction, catalogs: StreamCatalogs): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('admin.streams.fields.name'),
      description: t('admin.streams.fields.nameHelp'),
      required: true,
      placeholder: 'substation-measurements',
    },
    {
      name: 'engine',
      kind: 'select',
      label: t('admin.streams.fields.engine'),
      description: t('admin.streams.fields.engineHelp'),
      required: true,
      options: STREAM_ENGINES.map((engine) => ({
        value: engine,
        label: t(`admin.streams.engines.${engine}`),
      })),
    },
    {
      name: 'identity',
      kind: 'select',
      label: t('admin.streams.fields.identity'),
      description: t('admin.streams.fields.identityHelp'),
      required: true,
      options: catalogs.identities,
    },
    {
      name: 'infrastructure',
      kind: 'select',
      label: t('admin.streams.fields.infrastructure'),
      description: t('admin.streams.fields.infrastructureHelp'),
      required: true,
      options: catalogs.infrastructures,
      visibleWhen: isManaged,
    },
    {
      name: 'instanceType',
      kind: 'select',
      label: t('admin.streams.fields.instanceType'),
      description: t('admin.streams.fields.instanceTypeHelp'),
      required: true,
      options: catalogs.instanceTypes,
      visibleWhen: isManaged,
    },
    {
      name: 'conf',
      kind: 'textarea',
      label: t('admin.streams.fields.conf'),
      description: t('admin.streams.fields.confHelp'),
      placeholder: 'log.retention.hours=24\nnum.partitions=3',
      rows: 3,
      wide: true,
      visibleWhen: (values) => values['engine'] === 'kafka',
    },
    {
      name: 'username',
      kind: 'text',
      label: t('admin.streams.fields.username'),
      visibleWhen: (values) => values['engine'] === 'external',
    },
    {
      name: 'password',
      kind: 'secret',
      label: t('admin.streams.fields.password'),
      description: t('admin.streams.fields.passwordHelp'),
      visibleWhen: (values) => values['engine'] === 'external',
    },
    descriptionField(t('admin.streams.fields.description')),
    labelsField(t),
  ];
}

export function toStreamPayload(values: FormValues): StreamInput {
  const labels = labelsPayload(values['labels']);
  const base = {
    name: text(values['name']),
    identity_id: text(values['identity']),
    ...withText(values, 'description'),
    ...(labels ? { labels } : {}),
  };
  const engine = MANAGED_ENGINES.find((known): known is ManagedEngine => known === values['engine']);
  if (!engine) {
    const password = typeof values['password'] === 'string' ? values['password'] : '';
    return {
      ...base,
      type: 'external',
      ...withText(values, 'username'),
      ...(password ? { password } : {}),
    };
  }
  const conf = engine === 'kafka' ? (parseConf(values['conf']) ?? {}) : {};
  return {
    ...base,
    type: 'managed',
    infrastructure_id: text(values['infrastructure']),
    options: {
      type: engine,
      broker_instance_type: text(values['instanceType']),
      number_brokers: 1,
      ...(Object.keys(conf).length > 0 ? { conf } : {}),
    },
  };
}

/** Definition: name, description and tags. The engine and the options do not change after creation. */
export function streamEditSchema(t: TFunction, current?: string) {
  return z.object({
    name: keepingCurrent(
      current,
      z
        .custom<string>((value) => text(value) !== '', 'required')
        .refine((value) => TOPIC_NAME.test(text(value)), t('admin.streams.errors.name')),
    ),
    description: optionalText(),
    labels: labelsSchema,
  });
}

export function streamEditFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('admin.streams.fields.name'),
      description: t('admin.streams.fields.nameHelp'),
      required: true,
    },
    descriptionField(t('admin.streams.fields.description')),
    labelsField(t),
  ];
}

export const streamValuesOf = (stream: {
  name?: string;
  description?: string;
  labels?: Record<string, string>;
}): FormValues => ({
  name: stream.name ?? '',
  description: stream.description ?? '',
  labels: labelsValue(stream.labels),
});

/** Complete object for `toJsonPatch`: `labels` set if any remain, removed otherwise. */
export const toStreamEditPayload = (entry: Record<string, unknown>, values: FormValues) => {
  const next = edited(entry, values, ['name', 'description']);
  const labels = labelsPayload(values['labels']);
  if (labels) next['labels'] = labels;
  else delete next['labels'];
  return next;
};
