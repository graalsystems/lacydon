// SPDX-License-Identifier: Apache-2.0
import type { TFunction } from 'i18next';
import { z } from 'zod';
import {
  labelsField,
  labelsPayload,
  labelsSchema,
  type FieldSpec,
  type FormValues,
} from '@/components/patterns';
import { descriptionField, optionalText, requiredText, text, withText } from '../shared/form-helpers';
import type { RuntimeInput, RuntimeVersionInput } from './runtime-api';

/**
 * Forms of a TENANT runtime and its versions (ADR 0097). Pure, tested by
 * `runtime-forms.test.ts`.
 *
 * No more Dockerfile (debt 53: the kaniko path is removed): a runtime = a platform BASE
 * (a name from the image table, never an image reference) + versions, each a list of
 * pinned pip packages. `technical_name` remains a short name: lowercase, digits, `.`, `_`, `-`.
 */
export const IMAGE_NAME = /^[a-z0-9]+(?:[._-][a-z0-9]+)*$/u;

/** The offered bases (`graal.runtime.build.bases`, default `python`). */
export const RUNTIME_BASES = ['python'] as const;

export function runtimeSchema(t: TFunction) {
  return z.object({
    name: requiredText(),
    technicalName: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => IMAGE_NAME.test(text(value)), t('admin.runtimes.errors.imageName')),
    description: optionalText(),
    base: requiredText(),
    projectId: requiredText(),
    labels: labelsSchema,
  });
}

export const runtimeDefaults = (projectId = ''): FormValues => ({
  name: '',
  technicalName: '',
  description: '',
  base: RUNTIME_BASES[0],
  projectId,
  labels: {},
});

export function runtimeFields(t: TFunction, projects: { value: string; label: string }[]): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('admin.runtimes.fields.name'),
      required: true,
      placeholder: 'Pandas 2',
    },
    {
      name: 'technicalName',
      kind: 'text',
      label: t('admin.runtimes.fields.technicalName'),
      description: t('admin.runtimes.fields.technicalNameHelp'),
      required: true,
      placeholder: 'pandas-2',
    },
    descriptionField(t('admin.runtimes.fields.description')),
    {
      name: 'base',
      kind: 'select',
      label: t('admin.runtimes.fields.base'),
      description: t('admin.runtimes.fields.baseHelp'),
      required: true,
      options: RUNTIME_BASES.map((base) => ({
        value: base,
        label: t(`admin.runtimes.fields.bases.${base}`),
      })),
    },
    {
      name: 'projectId',
      kind: 'select',
      label: t('admin.runtimes.fields.project'),
      description: t('admin.runtimes.fields.projectHelp'),
      required: true,
      options: projects,
    },
    labelsField(t),
  ];
}

export function toRuntimePayload(values: FormValues): RuntimeInput {
  const labels = labelsPayload(values['labels']);
  return {
    name: text(values['name']),
    technical_name: text(values['technicalName']),
    ...withText(values, 'description'),
    base: text(values['base']),
    project_id: text(values['projectId']),
    ...(labels ? { labels } : {}),
  };
}

// --- versions -------------------------------------------------------------------------------------

/** pip package name (extras allowed) and EXACT version: the same rules as `RuntimeBuilds.validate`. */
const PACKAGE = /^[A-Za-z0-9](?:[A-Za-z0-9._-]{0,98}[A-Za-z0-9])?(?:\[[A-Za-z0-9._,-]{1,100}\])?$/u;
const VERSION = /^[0-9][0-9A-Za-z.+!_-]{0,62}$/u;

/**
 * `nom==version` per line (empty lines and `#` comments ignored) → dependencies, or `undefined` if a
 * line is not a pinned package, or if a package recurs (case and separators normalized).
 */
export function parseDependencies(value: unknown): { reference: string; version: string }[] | undefined {
  const lines = text(value)
    .split(/\r?\n/u)
    .map((line) => line.trim())
    .filter((line) => line !== '' && !line.startsWith('#'));
  if (lines.length === 0 || lines.length > 200) return undefined;
  const seen = new Set<string>();
  const dependencies: { reference: string; version: string }[] = [];
  for (const line of lines) {
    const [reference, version, ...rest] = line.split('==').map((part) => part.trim());
    if (rest.length > 0 || !reference || !version || !PACKAGE.test(reference) || !VERSION.test(version))
      return undefined;
    const key = reference
      .replace(/\[.*$/u, '')
      .toLowerCase()
      .replace(/[-_.]+/gu, '-');
    if (seen.has(key)) return undefined;
    seen.add(key);
    dependencies.push({ reference, version });
  }
  return dependencies;
}

export function versionSchema(t: TFunction) {
  return z.object({
    name: requiredText(),
    technicalName: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => IMAGE_NAME.test(text(value)), t('admin.runtimes.errors.imageName')),
    description: optionalText(),
    dependencies: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => parseDependencies(value) !== undefined, t('admin.runtimes.errors.dependencies')),
  });
}

export const versionDefaults = (): FormValues => ({
  name: '',
  technicalName: '',
  description: '',
  dependencies: '',
});

export function versionFields(t: TFunction): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('admin.runtimes.versions.fields.name'),
      required: true,
      placeholder: '1.0',
    },
    {
      name: 'technicalName',
      kind: 'text',
      label: t('admin.runtimes.versions.fields.technicalName'),
      required: true,
      placeholder: 'v1',
    },
    descriptionField(t('admin.runtimes.versions.fields.description')),
    {
      name: 'dependencies',
      kind: 'textarea',
      label: t('admin.runtimes.versions.fields.dependencies'),
      description: t('admin.runtimes.versions.fields.dependenciesHelp'),
      required: true,
      rows: 8,
      wide: true,
      placeholder: 'pandas==2.2.3\npyarrow==17.0.0',
    },
  ];
}

export function toVersionPayload(values: FormValues): RuntimeVersionInput {
  return {
    name: text(values['name']),
    technical_name: text(values['technicalName']),
    ...withText(values, 'description'),
    dependencies: parseDependencies(values['dependencies']) ?? [],
  };
}
