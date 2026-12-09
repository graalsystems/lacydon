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
} from '@/components/patterns';
import { descriptionField, edited, oneOf, optionalText, text, withText } from '../shared/form-helpers';
import { MANAGED_ENGINES, STREAM_ENGINES, type ManagedEngine, type StreamInput } from './stream-api';

/**
 * Formulaire d'un stream. Pur, testé par `stream-forms.test.ts`.
 *
 * Le moteur décide des champs : Kafka ou Pulsar GÉRÉ (infrastructure + type d'instance, mêmes
 * sélecteurs que les espaces de travail ; configuration `clé=valeur` pour Kafka), ou flux EXTERNE
 * (identifiant et mot de passe facultatifs). Un seul nœud par flux géré (`number_brokers: 1`) : le
 * backend refuse plus en 501 `stream.multi-node`.
 *
 * La configuration Kafka se saisit en lignes `clé=valeur` (et pas par le champ `keyvalue` des
 * patterns, qui n'ajoute pas de première paire — piège consigné dans `apps/console/CLAUDE.md`). Les
 * clés posées par la plateforme (écoutes, quorum, répertoires, tas) sont refusées par le SERVEUR,
 * en 400 `STREAM_INVALID` : la console traduit ce refus, elle ne duplique pas la liste.
 */
export const TOPIC_NAME = /^[a-z0-9][a-z0-9._-]{0,248}$/u;

/** Une clé de configuration Kafka : la grammaire que le serveur accepte (`log.retention.hours`). */
export const CONF_KEY = /^[a-z][a-z0-9-]*(\.[a-z0-9-]+)*$/u;

/**
 * `identities` : les identités (comptes machine) non verrouillées du tenant, comme l'assistant de
 * création d'un job. `identity_id` est OBLIGATOIRE pour TOUT flux, géré ou externe : la colonne
 * `s_system.stream.identity_id` est NOT NULL, et le serveur répond sinon 400 `MISSING_PARAMETER`
 * (champ `identity_id`) — mesuré sur dev le 2026-10-19.
 */
export type StreamCatalogs = {
  instanceTypes: FieldOption[];
  infrastructures: FieldOption[];
  identities: FieldOption[];
};

const isManaged = (values: Record<string, unknown>) =>
  MANAGED_ENGINES.some((engine) => engine === values['engine']);

/** `clé=valeur` par ligne (lignes vides et `#` ignorées) ; `undefined` si une ligne est illisible. */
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

/** Une seule infrastructure : prise d'office, comme pour les espaces de travail. */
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
      placeholder: 'mesures-postes-sources',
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

/** Définition : nom, description et étiquettes. Le moteur et les options ne changent pas après la création. */
export function streamEditSchema(t: TFunction) {
  return z.object({
    name: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => TOPIC_NAME.test(text(value)), t('admin.streams.errors.name')),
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

/** Objet complet pour `toJsonPatch` : `labels` posé s'il en reste, retiré sinon. */
export const toStreamEditPayload = (entry: Record<string, unknown>, values: FormValues) => {
  const next = edited(entry, values, ['name', 'description']);
  const labels = labelsPayload(values['labels']);
  if (labels) next['labels'] = labels;
  else delete next['labels'];
  return next;
};
