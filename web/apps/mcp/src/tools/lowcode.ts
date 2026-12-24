// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { z } from 'zod';
import { defineTool, type ToolContext } from './types.ts';
import { LOWCODE_LANGUAGES } from './read-data.ts';
import { withForbiddenHint } from './shared.ts';

/**
 * The gallery of low-code templates and the engine's actions on a DAG (2026-10-06), served by
 * graal-api since #54 (`LowCodeManager`, ADR 0009): `GET /templates…`, `POST /renders…`,
 * `POST /tasks/actions`.
 *
 * All three tools are READS, even those that call a `POST`: rendering a template and
 * verifying a DAG create nothing (the backend computes, the engine is stateless). So they do not
 * notify. The move to writing is then done through `create_job` (type `lowcode`, `definition` = the DAG).
 *
 * Why `render_template` does not create a GRAPH: a console graph stores the editor's layout
 * (`metadata.flow`: nodes, positions, parameters in the console's mini-language), not the
 * engine's DAG. Going from a DAG to that layout would require copying here the editor's node
 * registry (`web/apps/console/src/features/editor/node-types.ts`); a graph without a layout would open
 * empty. So the rendered DAG goes to the job, not to the graph.
 *
 * Permissions (graal-api, on the tenant): `/lowcode/read` to read the gallery and the actions
 * (Tenant Member and above), `/lowcode/execute` to render and verify (Tenant Developer, Tenant
 * Privileged, Tenant Administrator).
 */

export const LOWCODE_FORBIDDEN_HINT =
  'The low-code gallery requires the /lowcode/read role on the tenant (Tenant Member and above); rendering a template or checking a DAG, /lowcode/execute (Tenant Developer, Tenant Privileged). Do not retry: tell the user.';

const withLowcodeHint = <T>(call: Promise<T>) => withForbiddenHint(call, LOWCODE_FORBIDDEN_HINT);

/** Name or version of a template: path segment of the shipped catalog (`[a-z0-9._-]`). */
const templateSegment = (what: string) =>
  z
    .string()
    .min(1)
    .max(64)
    .regex(/^[a-z0-9][a-z0-9._-]*$/, `${what}: lowercase letters, digits, '.', '_' or '-' only`)
    .describe(what);

const path = (name: string) => `/templates/${encodeURIComponent(name)}/versions`;

/** The versions of a template, from the oldest to the newest (order returned by graal-api). */
async function versionsOf(context: ToolContext, name: string): Promise<string[]> {
  const { data } = await withLowcodeHint(
    context.api.call<unknown>({ method: 'GET', path: path(name), accept: 'application/json' }),
  );
  return Array.isArray(data) ? data.filter((item): item is string => typeof item === 'string') : [];
}

export const listTemplates = defineTool({
  name: 'list_templates',
  title: 'List low-code templates',
  description:
    'The gallery of low-code pipeline templates shipped with graal (read a dataset from a bucket, filter, ' +
    'aggregate, write it back...). Without `name`: every template with its latest version. With `name`: its ' +
    'versions and the parameters of one version (latest by default), each with its type and an example — ' +
    'exactly what `render_template` expects as `values`.',
  readOnly: true,
  inputShape: {
    name: templateSegment('Template name (from the list).').optional(),
    version: templateSegment('Template version. Omitted: the latest.').optional(),
  },
  operations: [
    { method: 'GET', path: '/templates', operationId: 'findTemplates', when: 'name omitted' },
    { method: 'GET', path: '/templates/{name}/versions', operationId: 'findTemplateVersions', when: 'name' },
    {
      method: 'GET',
      path: '/templates/{name}/versions/{version}',
      operationId: 'findTemplateMetadata',
      when: 'name',
    },
  ],
  async run(context, args) {
    if (!args.name) {
      if (args.version) throw new TypeError('`version` needs `name`.');
      const { data } = await withLowcodeHint(
        context.api.call<unknown>({ method: 'GET', path: '/templates', accept: 'application/json' }),
      );
      const templates = Array.isArray(data) ? data : [];
      return { total: templates.length, templates, next: 'list_templates with a name for its parameters.' };
    }
    const versions = await versionsOf(context, args.name);
    const version = args.version ?? versions.at(-1);
    if (!version) return { name: args.name, versions, template: null };
    const { data } = await withLowcodeHint(
      context.api.call<unknown>({
        method: 'GET',
        path: `${path(args.name)}/${encodeURIComponent(version)}`,
        accept: 'application/json',
      }),
    );
    return { name: args.name, versions, version, template: data, next: 'render_template with these values.' };
  },
});

export const renderTemplate = defineTool({
  name: 'render_template',
  title: 'Render a low-code template',
  description:
    'Fill a gallery template with values and get the resulting low-code DAG. Every declared parameter is ' +
    'required and typed (see `list_templates`); unknown or mistyped values are refused. Nothing is saved: ' +
    'check the DAG with `verify_dag`, then run it with `create_job` (type lowcode, `definition` = the DAG).',
  readOnly: true,
  inputShape: {
    name: templateSegment('Template name.'),
    version: templateSegment('Template version. Omitted: the latest.').optional(),
    values: z
      .record(z.string(), z.unknown())
      .describe('Parameter values, e.g. {"bucket": "energie-demo", "input_path": "raw/eco2mix/", ...}.'),
  },
  operations: [
    {
      method: 'GET',
      path: '/templates/{name}/versions',
      operationId: 'findTemplateVersions',
      when: 'version omise',
    },
    { method: 'POST', path: '/renders/{name}/versions/{version}', operationId: 'GenerateTemplate' },
  ],
  async run(context, args) {
    const version = args.version ?? (await versionsOf(context, args.name)).at(-1);
    if (!version) {
      throw new ApiError(404, {
        code: 'TEMPLATE_NOT_FOUND',
        message: `Template "${args.name}" does not exist.`,
        hint: 'list_templates gives the available templates.',
      });
    }
    const { data } = await withLowcodeHint(
      context.api.call<unknown>({
        method: 'POST',
        path: `/renders/${encodeURIComponent(args.name)}/versions/${encodeURIComponent(version)}`,
        contentType: 'application/json',
        accept: 'application/json',
        body: args.values,
      }),
    );
    return {
      name: args.name,
      version,
      dag: data,
      next: 'verify_dag, then create_job with type lowcode and this DAG as definition.',
    };
  },
});

export const verifyDag = defineTool({
  name: 'verify_dag',
  title: 'Verify a low-code DAG (engine report)',
  description:
    'Check a low-code DAG with the engine and get its full report: the column schema computed for each task ' +
    'and the frameworks able to run it. Nothing runs, nothing is saved. A refused DAG returns `valid: false` ' +
    'with the reason. Same check as `verify_lowcode`, with the details.',
  readOnly: true,
  inputShape: {
    dag: z
      .record(z.string(), z.unknown())
      .describe('The low-code DAG (object with `tasks`), e.g. the output of `render_template`.'),
    language: z.enum(LOWCODE_LANGUAGES).describe('Target language checked for compatibility.'),
  },
  operations: [{ method: 'POST', path: '/tasks/actions', operationId: 'applyTask' }],
  async run(context, args) {
    if (!Array.isArray((args.dag as { tasks?: unknown }).tasks)) {
      throw new TypeError('`dag.tasks` must be an array: pass a low-code DAG.');
    }
    try {
      const { data } = await withLowcodeHint(
        context.api.call<unknown>({
          method: 'POST',
          path: '/tasks/actions',
          contentType: 'application/json',
          accept: 'application/json',
          body: { type: 'verify', language: args.language, dag: args.dag },
        }),
      );
      // The engine returns `[schema per task, frameworks]` (`full_dag_check`); any other shape is returned as is.
      const [schema, frameworks] = Array.isArray(data) ? data : [undefined, undefined];
      return {
        valid: true,
        language: args.language,
        ...(schema !== undefined ? { schema } : { report: data }),
        ...(Array.isArray(frameworks) ? { frameworks } : {}),
      };
    } catch (error) {
      // A refused DAG is the tool's answer, not its failure (400 INVALID_DEFINITION, WRONG_TYPE_PARAMETER).
      if (error instanceof ApiError && error.status === 400) {
        const body = (error.body ?? {}) as { message?: string };
        return {
          valid: false,
          language: args.language,
          code: error.code ?? null,
          reason: body.message ?? null,
        };
      }
      throw error;
    }
  },
});

export const lowcodeReadTools = [listTemplates, renderTemplate, verifyDag];
