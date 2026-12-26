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
import {
  descriptionField,
  edited,
  oneOf,
  optionalText,
  RESOURCE_NAME,
  text,
  withText,
} from '../shared/form-helpers';
import type { WorkspaceInput } from './workspace-api';

/**
 * Form of a workspace (lot L5, review C13). Pure, tested by `workspace-forms.test.ts`.
 *
 * Types offered: Jupyter and VS Code (brief `vague-2/spaces-work.md`), RStudio (C13 option,
 * image with IRkernel) and SAS Studio (wave 5 of the program, "finish everything" decision). Only the
 * types other than SAS Studio are DELIVERED (`DELIVERED_WORKSPACE_TYPES`); SAS Studio carries the "coming soon"
 * badge and receives 501 `feature_disabled`, like an unproven job type. Superset, Metabase, Zeppelin and
 * Grafana, cut by C13 (501), have been delivered since 2026-10-19 on the model of ADR 0028 (the tool
 * only admits the graal-api relay).
 */
export const WORKSPACE_TYPES = [
  'jupyter',
  'vscode',
  'rstudio',
  'grafana',
  'superset',
  'metabase',
  'zeppelin',
  'sas-studio',
] as const;
export type WorkspaceType = (typeof WORKSPACE_TYPES)[number];
export const DELIVERED_WORKSPACE_TYPES: readonly WorkspaceType[] = [
  'jupyter',
  'vscode',
  'rstudio',
  'grafana',
  'superset',
  'metabase',
  'zeppelin',
];

export const isWorkspaceType = (value: unknown): value is WorkspaceType =>
  WORKSPACE_TYPES.some((type) => type === value);

/**
 * `projects` (#55): the projects that can be offered as owner. Optional: without it, no
 * "Project" field (and the workspace is created without a project, as before).
 */
export type WorkspaceCatalogs = {
  instanceTypes: FieldOption[];
  infrastructures: FieldOption[];
  projects?: FieldOption[];
};

/**
 * "No project" value of the selector: Radix rejects an option with an empty value. It never goes
 * to the server — `project_id` is then ABSENT from the body (creation) or REMOVED (edit).
 */
export const NO_PROJECT = 'none';

/** The "Project" field, translated label; `none` first. */
function projectField(t: TFunction, projects: FieldOption[]): FieldSpec {
  return {
    name: 'project',
    kind: 'select',
    label: t('admin.workspaces.fields.project'),
    description: t('admin.workspaces.fields.projectHelp'),
    options: [{ value: NO_PROJECT, label: t('admin.workspaces.fields.noProject') }, ...projects],
  };
}

const projectChoice = (projects: FieldOption[] | undefined) =>
  z
    .unknown()
    .optional()
    .refine(
      (value) =>
        value === undefined ||
        value === '' ||
        value === NO_PROJECT ||
        (projects ?? []).some((project) => project.value === value),
      'required',
    );

export function workspaceSchema(t: TFunction, catalogs: WorkspaceCatalogs) {
  return z.object({
    type: oneOf(WORKSPACE_TYPES),
    name: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => RESOURCE_NAME.test(text(value)), t('admin.common.errors.resourceName')),
    description: optionalText(),
    instanceType: oneOf(catalogs.instanceTypes.map((option) => option.value)),
    infrastructure: oneOf(catalogs.infrastructures.map((option) => option.value)),
    project: projectChoice(catalogs.projects),
    labels: labelsSchema,
  });
}

/**
 * A single infrastructure: it is picked automatically (brief: "this field should be frozen"). The
 * project offered is `project` (the project open on this workstation) if it is in the catalog, otherwise none.
 */
export function workspaceDefaults(
  type: WorkspaceType,
  catalogs: WorkspaceCatalogs,
  project?: string,
): FormValues {
  return {
    type,
    name: '',
    description: '',
    instanceType: catalogs.instanceTypes[0]?.value ?? '',
    infrastructure: catalogs.infrastructures.length === 1 ? (catalogs.infrastructures[0]?.value ?? '') : '',
    project: project && catalogs.projects?.some((option) => option.value === project) ? project : NO_PROJECT,
    labels: {},
  };
}

export function workspaceFields(t: TFunction, catalogs: WorkspaceCatalogs): FieldSpec[] {
  return [
    {
      name: 'type',
      kind: 'select',
      label: t('admin.workspaces.fields.type'),
      required: true,
      options: WORKSPACE_TYPES.map((type) => ({
        value: type,
        label: DELIVERED_WORKSPACE_TYPES.includes(type)
          ? t(`admin.workspaces.types.${type}`)
          : t('admin.workspaces.soon', { type: t(`admin.workspaces.types.${type}`) }),
      })),
    },
    {
      name: 'name',
      kind: 'text',
      label: t('admin.workspaces.fields.name'),
      description: t('admin.common.resourceNameHelp'),
      required: true,
      placeholder: 'jupyter-conso',
    },
    {
      name: 'instanceType',
      kind: 'select',
      label: t('admin.workspaces.fields.instanceType'),
      required: true,
      options: catalogs.instanceTypes,
    },
    {
      name: 'infrastructure',
      kind: 'select',
      label: t('admin.workspaces.fields.infrastructure'),
      description: t('admin.workspaces.fields.infrastructureHelp'),
      required: true,
      options: catalogs.infrastructures,
    },
    ...(catalogs.projects ? [projectField(t, catalogs.projects)] : []),
    descriptionField(t('admin.workspaces.fields.description')),
    labelsField(t),
  ];
}

const projectOf = (values: FormValues) => {
  const project = text(values['project']);
  return project && project !== NO_PROJECT ? project : '';
};

export function toWorkspacePayload(values: FormValues): WorkspaceInput {
  return {
    name: text(values['name']),
    type: text(values['type']),
    ...withText(values, 'description'),
    instance_type: text(values['instanceType']),
    infrastructure_id: text(values['infrastructure']),
    ...(projectOf(values) ? { project_id: projectOf(values) } : {}),
    ...(labelsPayload(values['labels']) ? { labels: labelsPayload(values['labels']) } : {}),
  };
}

/**
 * Definition: name, description, project (#55) and tags (stored by the backend since 2026-11-05). The type does
 * not change (`WorkspaceManager#updateWorkspace`). Changing project requires `/project/edit` on the NEW project
 * (400 `PROJECT_NOT_FOUND` for a project of another tenant): the server decides.
 */
export function workspaceEditSchema(t: TFunction, current?: string) {
  return z.object({
    name: keepingCurrent(
      current,
      z
        .custom<string>((value) => text(value) !== '', 'required')
        .refine((value) => RESOURCE_NAME.test(text(value)), t('admin.common.errors.resourceName')),
    ),
    description: optionalText(),
    // The current project may not be listed (project unreadable for this user): we do not
    // judge it here, the server rejects a project one cannot modify.
    project: z.unknown().optional(),
    labels: labelsSchema,
  });
}

/** The current project, even if absent from the readable list: offered by its id. */
export const withCurrentProject = (projects: FieldOption[], current: string | undefined): FieldOption[] =>
  current && !projects.some((project) => project.value === current)
    ? [...projects, { value: current, label: current }]
    : projects;

export const workspaceEditFields = (t: TFunction, projects?: FieldOption[]): FieldSpec[] =>
  workspaceFields(t, { instanceTypes: [], infrastructures: [], ...(projects ? { projects } : {}) }).filter(
    (field) => ['name', 'description', 'project', 'labels'].includes(field.name),
  );

/** Initial values of the Definition, project included (`none` for a free workspace). */
export const workspaceEditValues = (workspace: {
  name?: string;
  description?: string;
  project_id?: string;
  labels?: Record<string, string>;
}) => ({
  name: workspace.name ?? '',
  description: workspace.description ?? '',
  project: workspace.project_id || NO_PROJECT,
  labels: labelsValue(workspace.labels),
});

/** JSON Patch: `replace /project_id`, `add` if there was none, `remove` to detach. */
export const toWorkspaceEditPayload = (entry: Record<string, unknown>, values: FormValues) => {
  const next = edited(entry, values, ['name', 'description']);
  if ('project' in values) {
    const project = projectOf(values);
    if (project) next['project_id'] = project;
    else delete next['project_id'];
  }
  if ('labels' in values) {
    const labels = labelsPayload(values['labels']);
    if (labels) next['labels'] = labels;
    else delete next['labels'];
  }
  return next;
};

/** Upload folder in the workspace: absolute path under home, without `..`. */
export const UPLOAD_PATH = /^\/(?:[A-Za-z0-9._-]+\/?)*$/u;
export const isUploadPath = (value: string) => UPLOAD_PATH.test(value) && !value.split('/').includes('..');
