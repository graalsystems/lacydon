// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { z } from 'zod';
import { defineTool, type ToolContext } from './types.ts';
import { LOWCODE_LANGUAGES } from './read-data.ts';
import { withForbiddenHint } from './shared.ts';

/**
 * La galerie de gabarits low-code et les actions du moteur sur un DAG (2026-10-06), servies par
 * graal-api depuis #54 (`LowCodeManager`, ADR 0009) : `GET /templates…`, `POST /renders…`,
 * `POST /tasks/actions`.
 *
 * Les trois outils sont des LECTURES, même ceux qui appellent un `POST` : rendre un gabarit et
 * vérifier un DAG ne créent rien (le backend calcule, le moteur est sans état). Ils ne notifient donc
 * pas. Le passage à l'écriture se fait ensuite par `create_job` (type `lowcode`, `definition` = le DAG).
 *
 * Pourquoi `render_template` ne crée pas de GRAPHE : un graphe de la console range le tracé de
 * l'éditeur (`metadata.flow` : nœuds, positions, paramètres en mini-langage de la console), pas le
 * DAG du moteur. Passer d'un DAG à ce tracé demanderait de recopier ici le registre des nœuds de
 * l'éditeur (`web/apps/console/src/features/editor/node-types.ts`) ; un graphe sans tracé s'ouvrirait
 * vide. Le DAG rendu va donc au job, pas au graphe.
 *
 * Droits (graal-api, sur le locataire) : `/lowcode/read` pour lire la galerie et les actions
 * (Tenant Member et au-delà), `/lowcode/execute` pour rendre et vérifier (Tenant Developer, Tenant
 * Privileged, Tenant Administrator).
 */

export const LOWCODE_FORBIDDEN_HINT =
  "La galerie low-code exige le rôle /lowcode/read sur le locataire (Tenant Member et au-delà) ; rendre un gabarit ou vérifier un DAG, /lowcode/execute (Tenant Developer, Tenant Privileged). Ne pas réessayer : le dire à l'utilisateur.";

const withLowcodeHint = <T>(call: Promise<T>) => withForbiddenHint(call, LOWCODE_FORBIDDEN_HINT);

/** Nom ou version d'un gabarit : segment de chemin du catalogue livré (`[a-z0-9._-]`). */
const templateSegment = (what: string) =>
  z
    .string()
    .min(1)
    .max(64)
    .regex(/^[a-z0-9][a-z0-9._-]*$/, `${what}: lowercase letters, digits, '.', '_' or '-' only`)
    .describe(what);

const path = (name: string) => `/templates/${encodeURIComponent(name)}/versions`;

/** Les versions d'un gabarit, de la plus ancienne à la plus récente (ordre rendu par graal-api). */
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
    { method: 'GET', path: '/templates', operationId: 'findTemplates', when: 'name omis' },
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
        message: `Le gabarit « ${args.name} » n'existe pas.`,
        hint: 'list_templates donne les gabarits disponibles.',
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
      // Le moteur rend `[schéma par tâche, frameworks]` (`full_dag_check`) ; toute autre forme est rendue telle quelle.
      const [schema, frameworks] = Array.isArray(data) ? data : [undefined, undefined];
      return {
        valid: true,
        language: args.language,
        ...(schema !== undefined ? { schema } : { report: data }),
        ...(Array.isArray(frameworks) ? { frameworks } : {}),
      };
    } catch (error) {
      // Un DAG refusé est la réponse de l'outil, pas sa panne (400 INVALID_DEFINITION, WRONG_TYPE_PARAMETER).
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
