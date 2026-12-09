// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { JSON_PATCH, MEDIA } from '../api/media.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool, type ToolContext } from './types.ts';
import {
  id,
  notification,
  NOTIFY_OPERATIONS,
  pick,
  resolveInfrastructure,
  resolveInstanceType,
} from './shared.ts';

/**
 * Outils du lot L02 (ADR 0042 ; §6 pour le catalogue, qui amende le compte de l'ADR 0033) : sessions interactives (`/sessions`,
 * un noyau Jupyter porté par un espace `kernel`, chaque cellule relayée par graal-api) et écritures du
 * registre de modèles (`/models`, façade du registre MLflow : identifiant `<projet>.<nom>`).
 *
 * Mêmes règles que toute écriture : garde de projet avant le réseau quand la ressource nomme son
 * projet, notification « Agent » après le succès. `delete_session` est destructif (supprime l'espace
 * et son noyau) : enregistré seulement avec `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`.
 */

type SessionLike = {
  id?: string;
  workspace_id?: string;
  project_id?: string;
  name?: string;
  kernel?: string;
  status?: string;
};

const SESSION_FIELDS = [
  'id',
  'name',
  'workspace_id',
  'project_id',
  'kernel',
  'owner',
  'status',
  'created',
  'last_time_used',
];
const VERSION_FIELDS = [
  'id',
  'model_id',
  'project_id',
  'source',
  'run_id',
  'experiment_id',
  'stage',
  'aliases',
  'status',
  'description',
];

async function readSession(context: ToolContext, sessionId: string): Promise<SessionLike> {
  const { data } = await context.api.call<SessionLike>({
    method: 'GET',
    path: `/sessions/${encodeURIComponent(sessionId)}`,
    accept: MEDIA.session,
  });
  if (data?.project_id) assertProjectAllowed(context.tenant, data.project_id);
  return data ?? {};
}

export const listSessions = defineTool({
  name: 'list_sessions',
  title: 'List interactive sessions',
  description:
    'The interactive Python sessions (live Jupyter kernels) readable by the caller, with their kernel status. ' +
    'With `session_id`: that session only. Run code in one with `run_session_cell`.',
  readOnly: true,
  inputShape: { session_id: id('Session id. Given: read that session.').optional() },
  operations: [
    { method: 'GET', path: '/sessions', operationId: 'GetSessions', when: 'session_id omis' },
    {
      method: 'GET',
      path: '/sessions/{session_id}',
      operationId: 'CreateNotebook',
      when: 'session_id fourni',
    },
  ],
  async run(context, args) {
    if (args.session_id) {
      return { session: pick(await readSession(context, args.session_id), SESSION_FIELDS) };
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: '/sessions',
      accept: 'application/json',
    });
    const sessions = (Array.isArray(data) ? data : []) as SessionLike[];
    return { sessions: sessions.map((session) => pick(session, SESSION_FIELDS)), total: sessions.length };
  },
});

export const createSession = defineTool({
  name: 'create_session',
  title: 'Start an interactive session',
  description:
    'Start an interactive Python session: a live Jupyter kernel in its own workspace (counts against the ' +
    '`workspaces` quota, stopped when idle). The kernel needs about a minute to start: `run_session_cell` answers ' +
    '503 until then. Requires /workspace/create on the tenant.',
  readOnly: false,
  inputShape: {
    name: z.string().min(1).max(128).describe('Session name.'),
    project_id: id('Project the session belongs to (its editors can use it).').optional(),
    kernel: z
      .string()
      .regex(/^[A-Za-z0-9._-]{1,64}$/)
      .optional()
      .describe('Kernel name. Omitted: python3.'),
    instance_type: id('Sizing (see `list_instance_types`). Omitted: the smallest.').optional(),
    infrastructure_id: id('Infrastructure (see `list_infrastructures`). Omitted: the first one.').optional(),
  },
  operations: [
    { method: 'POST', path: '/sessions', operationId: 'CreateSession' },
    { method: 'GET', path: '/instance-types', operationId: 'findInstanceTypes', when: 'instance_type omis' },
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'infrastructure_id omis',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    if (args.project_id) assertProjectAllowed(context.tenant, args.project_id);
    const projectId = args.project_id ?? context.tenant.projectId;
    const instanceType = await resolveInstanceType(context, args.instance_type, 'une session');
    const infrastructureId = await resolveInfrastructure(context, args.infrastructure_id);
    const { data } = await context.api.call<SessionLike>({
      method: 'POST',
      path: '/sessions',
      query: {
        workspace_name: args.name,
        infrastructure_id: infrastructureId,
        instance_type: instanceType,
        ...(projectId ? { project_id: projectId } : {}),
        ...(args.kernel ? { kernel: args.kernel } : {}),
      },
      accept: MEDIA.session,
    });
    const notified = await context.notify({
      icon: 'terminal',
      subject: `Session interactive démarrée : ${args.name}`,
      body: `Un agent MCP a démarré la session interactive « ${args.name} » (noyau ${data?.kernel ?? 'python3'}).`,
      vars: { action: 'create_session', session_id: data?.id ?? '', workspace_id: data?.workspace_id ?? '' },
      to: await recipientsFor(context.api, projectId),
    });
    return {
      session: pick(data, SESSION_FIELDS),
      ...notification(notified),
      next: 'run_session_cell once the kernel is up (503 means it is still starting).',
    };
  },
});

export const runSessionCell = defineTool({
  name: 'run_session_cell',
  title: 'Run code in an interactive session',
  description:
    'EXECUTE Python code in a session kernel (state is kept between cells, like a notebook) and return its ' +
    'outputs (stdout, results, errors with traceback). Runs with the rights of the session workspace: ' +
    'requires /workspace/edit on it (or /project/edit on its project). 503: the kernel is still starting.',
  readOnly: false,
  inputShape: {
    session_id: id('Session id (see `list_sessions`).'),
    code: z
      .string()
      .min(1)
      .max(1024 * 1024)
      .describe('Python source of the cell.'),
    timeout_seconds: z.number().int().min(1).max(3600).optional().describe('Cell timeout. Omitted: 60 s.'),
  },
  operations: [
    { method: 'GET', path: '/sessions/{session_id}', operationId: 'CreateNotebook', when: 'garde de projet' },
    { method: 'POST', path: '/sessions/{session_id}', operationId: 'RunSession' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const before = await readSession(context, args.session_id);
    const { data } = await context.api.call<{
      status?: string;
      execution_count?: number;
      outputs?: unknown[];
      duration_ms?: number;
    }>({
      method: 'POST',
      path: `/sessions/${encodeURIComponent(args.session_id)}`,
      contentType: MEDIA.sessioncell,
      accept: MEDIA.sessionresult,
      body: { code: args.code, ...(args.timeout_seconds ? { timeout_seconds: args.timeout_seconds } : {}) },
    });
    const notified = await context.notify({
      icon: 'terminal',
      subject: `Cellule exécutée : ${before.name ?? args.session_id}`,
      body: `Un agent MCP a exécuté une cellule (${args.code.length} caractères) dans la session « ${before.name ?? args.session_id} » : ${data?.status ?? '?'}.`,
      vars: { action: 'run_session_cell', session_id: args.session_id, status: data?.status ?? '' },
      to: await recipientsFor(context.api, before.project_id),
    });
    return { session_id: args.session_id, result: data, ...notification(notified) };
  },
});

export const registerModelVersion = defineTool({
  name: 'register_model_version',
  title: 'Register a model version',
  description:
    'Register a new version of a model from a run of the project (`runs:/<run_id>/<path>`, e.g. `runs:/abc/model`), ' +
    "creating the model in the project first if it does not exist. The registry is MLflow's: the version is also " +
    'visible to the `mlflow` client. Requires /experiment/edit on the project.',
  readOnly: false,
  inputShape: {
    project_id: id('Project owning the model.'),
    name: z
      .string()
      .min(1)
      .max(256)
      .regex(/^[^/:\\%]+$/)
      .describe('Model name (no / : \\ %).'),
    source: z
      .string()
      .min(1)
      .max(2048)
      .regex(/^(runs:\/|mlflow-artifacts:\/|models:\/)/)
      .describe('runs:/<run_id>/<path>, mlflow-artifacts:/… or models:/… of the project.'),
    run_id: id('MLflow run id the version comes from.').optional(),
    description: z.string().max(5000).optional(),
  },
  operations: [
    {
      method: 'GET',
      path: '/models/{modelId}',
      operationId: 'findModelById',
      when: 'le modèle existe-t-il ?',
    },
    { method: 'POST', path: '/models', operationId: 'createModel', when: 'modèle absent' },
    { method: 'POST', path: '/models/{modelId}/versions', operationId: 'createModelVersion' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const modelId = `${args.project_id}.${args.name}`;
    const path = `/models/${encodeURIComponent(modelId)}`;
    let created = false;
    try {
      await context.api.call<unknown>({ method: 'GET', path, accept: MEDIA.model });
    } catch (error) {
      if ((error as { status?: number }).status !== 404) throw error;
      await context.api.call<unknown>({
        method: 'POST',
        path: '/models',
        contentType: MEDIA.model,
        accept: MEDIA.model,
        body: { name: args.name, project_id: args.project_id },
      });
      created = true;
    }
    const { data } = await context.api.call<Record<string, unknown>>({
      method: 'POST',
      path: `${path}/versions`,
      contentType: MEDIA.modelversion,
      accept: MEDIA.modelversion,
      body: {
        source: args.source,
        ...(args.run_id ? { run_id: args.run_id } : {}),
        ...(args.description ? { description: args.description } : {}),
      },
    });
    const notified = await context.notify({
      icon: 'box',
      subject: `Version de modèle enregistrée : ${args.name} v${String(data?.id ?? '?')}`,
      body: `Un agent MCP a enregistré la version ${String(data?.id ?? '?')} du modèle « ${args.name} » depuis ${args.source}.`,
      vars: { action: 'register_model_version', model_id: modelId, version: String(data?.id ?? '') },
      to: await recipientsFor(context.api, args.project_id),
    });
    return {
      model_id: modelId,
      model_created: created,
      version: pick(data, VERSION_FIELDS),
      ...notification(notified),
    };
  },
});

const STAGES = ['None', 'Staging', 'Production', 'Archived'] as const;

export const setModelVersionStage = defineTool({
  name: 'set_model_version_stage',
  title: 'Set the stage or aliases of a model version',
  description:
    'Move a model version to a stage (None, Staging, Production, Archived) and/or replace its aliases ' +
    '(e.g. ["champion"]). Requires /experiment/edit on the model project.',
  readOnly: false,
  idempotent: true,
  inputShape: {
    model_id: id('Model id `<project>.<name>` (see `list_models`).'),
    version_id: id('Version number.'),
    stage: z.enum(STAGES).optional(),
    aliases: z
      .array(z.string().regex(/^[A-Za-z0-9_-]{1,64}$/))
      .max(20)
      .optional(),
  },
  operations: [
    { method: 'PATCH', path: '/models/{modelId}/versions/{versionId}', operationId: 'updateModelVersion' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const projectId = args.model_id.split('.', 1)[0] ?? '';
    assertProjectAllowed(context.tenant, projectId);
    const patch: Array<{ op: 'replace' | 'add'; path: string; value: unknown }> = [];
    if (args.stage) patch.push({ op: 'replace', path: '/stage', value: args.stage });
    if (args.aliases) patch.push({ op: 'add', path: '/aliases', value: args.aliases });
    if (patch.length === 0) return { model_id: args.model_id, version_id: args.version_id, changed: false };
    const { data } = await context.api.call<Record<string, unknown>>({
      method: 'PATCH',
      path: `/models/${encodeURIComponent(args.model_id)}/versions/${encodeURIComponent(args.version_id)}`,
      contentType: JSON_PATCH,
      accept: MEDIA.modelversion,
      body: patch,
    });
    const notified = await context.notify({
      icon: 'box',
      subject: `Version de modèle modifiée : ${args.model_id} v${args.version_id}`,
      body: `Un agent MCP a passé la version ${args.version_id} du modèle ${args.model_id} en ${args.stage ?? 'inchangé'}${args.aliases ? ` (alias : ${args.aliases.join(', ')})` : ''}.`,
      vars: {
        action: 'set_model_version_stage',
        model_id: args.model_id,
        version: args.version_id,
        stage: args.stage ?? '',
      },
      to: await recipientsFor(context.api, projectId),
    });
    return { model_id: args.model_id, version: pick(data, VERSION_FIELDS), patch, ...notification(notified) };
  },
});

export const deleteSession = defineTool({
  name: 'delete_session',
  title: 'Delete an interactive session',
  description:
    'DELETE an interactive session: its kernel, its workspace and the variables it held are gone (files written ' +
    'to buckets or tables are not touched). Releases its quota.',
  readOnly: false,
  destructive: true,
  idempotent: true,
  inputShape: { session_id: id('Session id.') },
  operations: [
    {
      method: 'GET',
      path: '/sessions/{session_id}',
      operationId: 'CreateNotebook',
      when: 'lecture avant suppression',
    },
    { method: 'DELETE', path: '/sessions/{session_id}', operationId: 'DeleteSession' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const before = await readSession(context, args.session_id);
    await context.api.call<unknown>({
      method: 'DELETE',
      path: `/sessions/${encodeURIComponent(args.session_id)}`,
      accept: 'application/json',
    });
    const notified = await context.notify({
      icon: 'trash',
      subject: `Session supprimée : ${before.name ?? args.session_id}`,
      body: `Un agent MCP a supprimé la session interactive ${before.name ?? args.session_id} et son noyau.`,
      vars: {
        action: 'delete_session',
        session_id: args.session_id,
        workspace_id: before.workspace_id ?? '',
      },
      to: await recipientsFor(context.api, before.project_id),
    });
    return {
      session_id: args.session_id,
      name: before.name ?? null,
      deleted: true,
      ...notification(notified),
    };
  },
});

export const mlSessionReadTools = [listSessions];
export const mlSessionWriteTools = [
  createSession,
  runSessionCell,
  registerModelVersion,
  setModelVersionStage,
];
export const mlSessionDestructiveTools = [deleteSession];
