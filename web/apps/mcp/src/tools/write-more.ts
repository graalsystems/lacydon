// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { OutOfScopeError, PreconditionError } from '../api/errors.ts';
import { JSON_PATCH, MEDIA } from '../api/media.ts';
import { recipientsFor } from '../notify.ts';
import { catalogKey, resolveOperations, scrubCatalog, tablePath, withCatalogKeys } from './catalog.ts';
import { parameterList, parametersShape } from './workflows.ts';
import { assertProjectAllowed, defineTool } from './types.ts';
import {
  bucketPath,
  id,
  notification,
  NOTIFY_OPERATIONS,
  pick,
  resolveInfrastructure,
  resolveInstanceType,
} from './shared.ts';

/**
 * Writes added by ADR 0022. Same chain as the 4 original ones (`write.ts`): project guard
 * (`assertProjectAllowed`) before the network, `owner` for a machine token, "Agent"
 * notification after each success — and the result says whether it went out.
 *
 * The four **destructive** tools (stopping or deleting) carry `destructive: true`: they are
 * announced `destructiveHint: true` in the protocol, and `src/server.ts` only registers them if
 * `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`. None of them deletes a project, a job, a secret or a
 * table: those remain human actions.
 */

/** Statuses after which a run no longer stops (same list as the console, `api/queries.ts`). */
const TERMINAL = new Set(['succeeded', 'failed', 'cancelled', 'killed', 'skipped']);

/** Stopping = `replace /status` → `killed`: it is the legacy `kill()` (`JobManager.updateRun`). */
const KILL = [{ op: 'replace', path: '/status', value: 'killed' }] as const;

const LABELS = { 'graal.systems/created-by': 'agent', 'graal.systems/agent': 'agent-mcp' };

const runName = (prefix: string) =>
  `${prefix} ${new Date().toISOString().replace('T', ' ').slice(0, 19)} UTC`;

// --- writes -------------------------------------------------------------------------------

export const rerunRun = defineTool({
  name: 'rerun_run',
  title: 'Re-run a job run',
  description:
    'Start a new execution of a job with the same parameters and infrastructure as a previous run (e.g. a ' +
    'failed one). Asynchronous: follow the new run with `get_run`.',
  readOnly: false,
  inputShape: { job_id: id('Job id.'), run_id: id('Id of the run to repeat.') },
  operations: [
    { method: 'GET', path: '/jobs/{jobId}/runs/{runId}', operationId: 'findRunByJobIdAndRunId' },
    { method: 'POST', path: '/jobs/{jobId}/runs', operationId: 'createRunForJob' },
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'source run without infrastructure',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const job = encodeURIComponent(args.job_id);
    const { data: source } = await context.api.call<{
      name?: string;
      parameters?: string[];
      infrastructure_id?: string;
      project_id?: string;
    }>({ method: 'GET', path: `/jobs/${job}/runs/${encodeURIComponent(args.run_id)}`, accept: MEDIA.jobrun });
    if (source?.project_id) assertProjectAllowed(context.tenant, source.project_id);
    const infrastructureId = await resolveInfrastructure(context, source?.infrastructure_id);
    const owner = await context.api.principal();
    const { data } = await context.api.call<{ id?: string; status?: string; project_id?: string }>({
      method: 'POST',
      path: `/jobs/${job}/runs`,
      contentType: MEDIA.jobrun,
      accept: MEDIA.jobrun,
      body: {
        job_id: args.job_id,
        name: runName('agent-mcp rerun'),
        description: `Rerun of ${source?.name ?? args.run_id}`,
        initiator: 'agent-mcp',
        infrastructure_id: infrastructureId,
        ...(owner ? { owner } : {}),
        ...(source?.parameters ? { parameters: source.parameters } : {}),
      },
    });
    const notified = await context.notify({
      icon: 'rotate-ccw',
      subject: `Run restarted: ${args.job_id}`,
      body: `An MCP agent reran run ${args.run_id} of job ${args.job_id} (new run ${data?.id ?? '?'}).`,
      vars: { action: 'rerun_run', job_id: args.job_id, source_run_id: args.run_id, run_id: data?.id ?? '' },
      to: await recipientsFor(context.api, data?.project_id ?? source?.project_id),
    });
    return {
      run: data,
      run_id: data?.id ?? null,
      source_run_id: args.run_id,
      status: data?.status ?? null,
      infrastructure_id: infrastructureId,
      ...notification(notified),
      next: 'get_run_logs with wait_seconds: 30 and next_cursor, until ended (final status included).',
    };
  },
});

export const runWorkflow = defineTool({
  name: 'run_workflow',
  title: 'Run a workflow',
  description:
    'Start an execution of a workflow (all its tasks, in dependency order). `parameters` feed the declared ' +
    '`inputs` of the workflow (checked by graal-api: a required input without value is refused) and ' +
    '`{{ params.<name> }}` in the steps. Asynchronous: follow it with `get_workflow_run` and ' +
    '`get_workflow_run_steps`.',
  readOnly: false,
  inputShape: {
    workflow_id: id('Workflow id.'),
    infrastructure_id: id('Execution infrastructure. Omitted: the first one exposed.').optional(),
    name: z.string().min(1).max(200).optional().describe('Run name. Omitted: "agent-mcp <UTC time>".'),
    parameters: parametersShape('Run parameters.').optional(),
  },
  operations: [
    { method: 'GET', path: '/workflows/{workflowId}', operationId: 'findWorkflowById' },
    { method: 'POST', path: '/workflows/{workflowId}/runs', operationId: 'createRunForWorkflow' },
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'infrastructure_id omitted',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const parameters =
      args.parameters === undefined ? undefined : parameterList(args.parameters, 'parameters');
    if (parameters?.problems.length) {
      throw new PreconditionError(
        `Run parameters refused before sending: ${parameters.problems.join('; ')}.`,
        'Pass "name=value" strings or a {"name": value} object; never a secret.',
      );
    }
    const path = `/workflows/${encodeURIComponent(args.workflow_id)}`;
    const { data: workflow } = await context.api.call<{ project_id?: string; name?: string }>({
      method: 'GET',
      path,
      accept: MEDIA.workflow,
    });
    if (workflow?.project_id) assertProjectAllowed(context.tenant, workflow.project_id);
    const infrastructureId = await resolveInfrastructure(context, args.infrastructure_id);
    const owner = await context.api.principal();
    const { data } = await context.api.call<{ id?: string; status?: string }>({
      method: 'POST',
      path: `${path}/runs`,
      contentType: MEDIA.workflowrun,
      accept: MEDIA.workflowrun,
      body: {
        workflow_id: args.workflow_id,
        // The backend reads the project IN the run (`createRun` → `findProjectById(run.project_id)`).
        ...(workflow?.project_id ? { project_id: workflow.project_id } : {}),
        name: args.name ?? runName('agent-mcp'),
        infrastructure_id: infrastructureId,
        ...(owner ? { owner } : {}),
        ...(parameters ? { parameters: parameters.list } : {}),
      },
    });
    const notified = await context.notify({
      icon: 'play',
      subject: `Workflow launched: ${workflow?.name ?? args.workflow_id}`,
      body: `An MCP agent launched workflow ${args.workflow_id} (run ${data?.id ?? '?'}).`,
      vars: { action: 'run_workflow', workflow_id: args.workflow_id, run_id: data?.id ?? '' },
      to: await recipientsFor(context.api, workflow?.project_id),
    });
    return {
      run: data,
      run_id: data?.id ?? null,
      infrastructure_id: infrastructureId,
      ...notification(notified),
      next: 'get_workflow_run with this run_id.',
    };
  },
});

export const uploadBucketFile = defineTool({
  name: 'upload_bucket_file',
  title: 'Upload a file to a bucket',
  description:
    'Write one file into a bucket directory (a dataset sample, a config, a report). The content is sent ' +
    'base64-encoded; an existing file with the same name is overwritten. For code used by jobs, prefer ' +
    '`upload_code`.',
  readOnly: false,
  inputShape: {
    bucket_id: id('Bucket id.'),
    directory: bucketPath('Target directory in the bucket, e.g. / or /raw.'),
    filename: z
      .string()
      .min(1)
      .max(255)
      .regex(/^[^/\\]+$/, 'filename: a file name, not a path')
      .refine((value) => value !== '..' && value !== '.', 'filename: a file name, not a path')
      .describe('File name, e.g. sample.csv.'),
    content: z.string().min(1).describe('File content, base64-encoded.'),
  },
  operations: [
    { method: 'POST', path: '/buckets/{bucketId}/data', operationId: 'uploadFile' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const bytes = Uint8Array.from(Buffer.from(args.content, 'base64'));
    if (bytes.length === 0) throw new TypeError('`content` is empty once decoded (base64 expected).');
    const form = new FormData();
    form.append('filename', new Blob([bytes], { type: 'application/octet-stream' }), args.filename);
    await context.api.call<unknown>({
      method: 'POST',
      path: `/buckets/${encodeURIComponent(args.bucket_id)}/data`,
      query: { path: args.directory },
      form,
      // The backend predicate is on the Accept: `*/*` satisfies it, the default JSON does not (404).
      accept: '*/*',
    });
    const path = `${args.directory.replace(/\/$/, '')}/${args.filename}`;
    const notified = await context.notify({
      icon: 'upload',
      subject: `File uploaded: ${args.filename}`,
      body: `An MCP agent uploaded ${path} (${bytes.length} bytes) to bucket ${args.bucket_id}.`,
      vars: { action: 'upload_bucket_file', bucket_id: args.bucket_id, path, size: String(bytes.length) },
      to: await recipientsFor(context.api, undefined),
    });
    return { bucket_id: args.bucket_id, path, size_bytes: bytes.length, ...notification(notified) };
  },
});

export const setTableDescription = defineTool({
  name: 'set_table_description',
  title: 'Set a catalog table description',
  description:
    'Document a catalog table: set (or replace) its description, as an RFC 6902 JSON Patch. The data itself ' +
    'is not touched. Layer, database and table are designated by technical_name, id or displayed name.',
  readOnly: false,
  inputShape: {
    layer: catalogKey('Layer: technical_name, id or displayed name.'),
    database: catalogKey('Database: technical_name, id or displayed name.'),
    table: catalogKey('Table: technical_name, id or displayed name.'),
    description: z.string().min(1).max(4000).describe('New description (plain text or Markdown).'),
  },
  operations: [
    {
      method: 'GET',
      path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}',
      operationId: 'findTableById',
      when: 'read before patch',
    },
    {
      method: 'PATCH',
      path: '/layers/{layer_name}/databases/{database_name}/tables/{table_name}',
      operationId: 'updateTable',
    },
    ...resolveOperations('table'),
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    // Displayed name accepted: on 404, the levels are reread (`withCatalogKeys`, `catalog.ts`).
    const found = await withCatalogKeys(context, args, (keys) =>
      context.api.call<{ description?: string | null }>({
        method: 'GET',
        path: tablePath(keys),
        accept: MEDIA.table,
      }),
    );
    const keys = found.keys;
    const before = found.result.data;
    const qualified = `${keys.layer}.${keys.database}.${keys.table}`;
    if (before?.description === args.description) {
      throw new OutOfScopeError(
        `Table ${qualified} already carries exactly this description.`,
        'No write issued: nothing to change.',
      );
    }
    // RFC 6902: `replace` requires the member to exist, `add` otherwise.
    const patch = [
      {
        op: typeof before?.description === 'string' ? 'replace' : 'add',
        path: '/description',
        value: args.description,
      },
    ];
    const { data } = await context.api.call<unknown>({
      method: 'PATCH',
      path: tablePath(keys),
      contentType: JSON_PATCH,
      accept: MEDIA.table,
      body: patch,
    });
    const notified = await context.notify({
      icon: 'pencil',
      subject: `Table documented: ${qualified}`,
      body: `An MCP agent updated the description of table ${qualified}.`,
      vars: {
        action: 'set_table_description',
        layer: keys.layer,
        database: keys.database ?? '',
        table: keys.table ?? '',
      },
      to: await recipientsFor(context.api, undefined),
    });
    return {
      table: scrubCatalog(data),
      ...(found.resolved_from ? { resolved_from: found.resolved_from } : {}),
      patch,
      ...notification(notified),
    };
  },
});

/**
 * The only types whose image the platform pins (`RuntimeImageResolver.MANAGED_WORKSPACES`,
 * D1 of 2026-09-29): `jupyter` and `vscode`, read from `GRAAL_RUNTIME_IMAGE_<TYPE>` (Harbor
 * `graal-runtime`), 501 `feature_disabled` if the image is not set. The six other types that
 * `WorkspaceManager` accepts (superset, metabase…) still pull a `docker.io` image (backend debt C13)
 * that the paved road admission refuses: an agent must not be able to request them.
 */
const WORKSPACE_TYPES = ['jupyter', 'vscode'] as const;

export const createWorkspace = defineTool({
  name: 'create_workspace',
  title: 'Start a workspace',
  description:
    'Create and start an interactive workspace (Jupyter or VS Code). The platform ' +
    'schedules it immediately and counts it against the `workspaces` quota. Follow its status and URL with ' +
    '`get_workspace`. Pause it with `stop_workspace` (files kept), resume it with `start_workspace`.',
  readOnly: false,
  inputShape: {
    name: z.string().min(1).max(100).describe('Workspace name.'),
    type: z.enum(WORKSPACE_TYPES).describe('Workspace type.'),
    description: z.string().max(2000).optional(),
    instance_type: id('Sizing (see `list_instance_types`). Omitted: the smallest.').optional(),
    infrastructure_id: id('Infrastructure (see `list_infrastructures`). Omitted: the first one.').optional(),
  },
  operations: [
    { method: 'POST', path: '/workspaces', operationId: 'createWorkspace' },
    {
      method: 'GET',
      path: '/instance-types',
      operationId: 'findInstanceTypes',
      when: 'instance_type omitted',
    },
    {
      method: 'GET',
      path: '/infrastructures',
      operationId: 'findInfrastructures',
      when: 'infrastructure_id omitted',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const instanceType = await resolveInstanceType(context, args.instance_type, 'a workspace');
    const infrastructureId = await resolveInfrastructure(context, args.infrastructure_id);
    const owner = await context.api.principal();
    const { data } = await context.api.call<{ id?: string; status?: string; name?: string }>({
      method: 'POST',
      path: '/workspaces',
      contentType: MEDIA.workspace,
      accept: MEDIA.workspace,
      body: {
        name: args.name,
        type: args.type,
        instance_type: instanceType,
        infrastructure_id: infrastructureId,
        ...(args.description ? { description: args.description } : {}),
        // Machine token: the backend requires an explicit owner (400 MISSING_OWNER otherwise).
        ...(owner ? { owner } : {}),
        labels: LABELS,
      },
    });
    const notified = await context.notify({
      icon: 'monitor',
      subject: `Workspace started: ${args.name}`,
      body: `An MCP agent created workspace "${args.name}" (${args.type}).`,
      vars: { action: 'create_workspace', workspace_id: data?.id ?? '', type: args.type },
      to: await recipientsFor(context.api, undefined),
    });
    return {
      workspace: pick(data, ['id', 'name', 'type', 'version', 'status', 'public_url', 'instance_type']),
      workspace_id: data?.id ?? null,
      instance_type: instanceType,
      infrastructure_id: infrastructureId,
      ...notification(notified),
      next: 'get_workspace for its status and URL.',
    };
  },
});

export const moreWriteTools = [rerunRun, runWorkflow, uploadBucketFile, setTableDescription, createWorkspace];

// --- destructive (registered opt-in: GRAAL_MCP_ALLOW_DESTRUCTIVE=1) --------------------------

type RunLike = { id?: string; status?: string; project_id?: string; name?: string };

export const cancelRun = defineTool({
  name: 'cancel_run',
  title: 'Cancel a job run',
  description:
    'Stop a queued or running job execution (status → killed). Work in progress is lost. A run that already ' +
    'finished is left untouched and reported as such.',
  readOnly: false,
  destructive: true,
  idempotent: true,
  inputShape: { job_id: id('Job id.'), run_id: id('Run id.') },
  operations: [
    {
      method: 'GET',
      path: '/jobs/{jobId}/runs/{runId}',
      operationId: 'findRunByJobIdAndRunId',
      when: 'read before stop',
    },
    { method: 'PATCH', path: '/jobs/{jobId}/runs/{runId}', operationId: 'updateRun' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const path = `/jobs/${encodeURIComponent(args.job_id)}/runs/${encodeURIComponent(args.run_id)}`;
    const { data: before } = await context.api.call<RunLike>({ method: 'GET', path, accept: MEDIA.jobrun });
    if (before?.project_id) assertProjectAllowed(context.tenant, before.project_id);
    if (before?.status && TERMINAL.has(before.status)) {
      return { run_id: args.run_id, cancelled: false, status: before.status, reason: 'run already finished' };
    }
    const { data } = await context.api.call<RunLike>({
      method: 'PATCH',
      path,
      contentType: JSON_PATCH,
      accept: MEDIA.jobrun,
      body: KILL,
    });
    const notified = await context.notify({
      icon: 'square',
      subject: `Run stopped: ${before?.name ?? args.run_id}`,
      body: `An MCP agent stopped run ${args.run_id} of job ${args.job_id}.`,
      vars: { action: 'cancel_run', job_id: args.job_id, run_id: args.run_id },
      to: await recipientsFor(context.api, before?.project_id),
    });
    return {
      run_id: args.run_id,
      cancelled: true,
      status: data?.status ?? null,
      ...notification(notified),
      next: 'get_run to follow the stop.',
    };
  },
});

export const cancelWorkflowRun = defineTool({
  name: 'cancel_workflow_run',
  title: 'Cancel a workflow run',
  description:
    'Stop a running workflow execution (status → killed): tasks not yet started will not run. A workflow ' +
    'run that already finished is left untouched and reported as such.',
  readOnly: false,
  destructive: true,
  idempotent: true,
  inputShape: { workflow_id: id('Workflow id.'), run_id: id('Workflow run id.') },
  operations: [
    {
      method: 'GET',
      path: '/workflows/{workflowId}/runs/{runId}',
      operationId: 'findRunByWorkflowIdAndRunId',
      when: 'read before stop',
    },
    {
      method: 'PATCH',
      path: '/workflows/{workflowId}/runs/{runId}',
      operationId: 'updateRunByWorkflowIdAndRunId',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const path = `/workflows/${encodeURIComponent(args.workflow_id)}/runs/${encodeURIComponent(args.run_id)}`;
    const { data: before } = await context.api.call<RunLike>({
      method: 'GET',
      path,
      accept: MEDIA.workflowrun,
    });
    if (before?.project_id) assertProjectAllowed(context.tenant, before.project_id);
    if (before?.status && TERMINAL.has(before.status)) {
      return { run_id: args.run_id, cancelled: false, status: before.status, reason: 'run already finished' };
    }
    const { data } = await context.api.call<RunLike>({
      method: 'PATCH',
      path,
      contentType: JSON_PATCH,
      // The contract announces a `jobrun` as the response of this operation (sic): that is what we ask for.
      accept: MEDIA.jobrun,
      body: KILL,
    });
    const notified = await context.notify({
      icon: 'square',
      subject: `Workflow stopped: ${before?.name ?? args.run_id}`,
      body: `An MCP agent stopped run ${args.run_id} of workflow ${args.workflow_id}.`,
      vars: { action: 'cancel_workflow_run', workflow_id: args.workflow_id, run_id: args.run_id },
      to: await recipientsFor(context.api, before?.project_id),
    });
    return {
      run_id: args.run_id,
      cancelled: true,
      status: data?.status ?? null,
      ...notification(notified),
      next: 'get_workflow_run to follow the stop.',
    };
  },
});

export const deleteWorkspace = defineTool({
  name: 'delete_workspace',
  title: 'Stop and delete a workspace',
  description:
    'DELETE a workspace for good. Files kept only inside the workspace are lost; data in buckets and tables is ' +
    'not touched. Releases its quota. To only pause it (files kept), use `stop_workspace` instead.',
  readOnly: false,
  destructive: true,
  idempotent: true,
  inputShape: { workspace_id: id('Workspace id.') },
  operations: [
    {
      method: 'GET',
      path: '/workspaces/{workspaceId}',
      operationId: 'findWorkspaceById',
      when: 'read before deletion',
    },
    { method: 'DELETE', path: '/workspaces/{workspaceId}', operationId: 'deleteWorkspaceById' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const path = `/workspaces/${encodeURIComponent(args.workspace_id)}`;
    const { data: before } = await context.api.call<{ name?: string; type?: string }>({
      method: 'GET',
      path,
      accept: MEDIA.workspace,
    });
    await context.api.call<unknown>({ method: 'DELETE', path, accept: MEDIA.workspace });
    const notified = await context.notify({
      icon: 'trash',
      subject: `Workspace deleted: ${before?.name ?? args.workspace_id}`,
      body: `An MCP agent stopped and deleted workspace ${before?.name ?? args.workspace_id}.`,
      vars: { action: 'delete_workspace', workspace_id: args.workspace_id, type: before?.type ?? '' },
      to: await recipientsFor(context.api, undefined),
    });
    return {
      workspace_id: args.workspace_id,
      name: before?.name ?? null,
      deleted: true,
      ...notification(notified),
    };
  },
});

export const deleteBucketFile = defineTool({
  name: 'delete_bucket_file',
  title: 'Delete bucket files',
  description:
    'DELETE up to 20 FILES of a bucket, by absolute path. Irreversible. Directories are refused: the backend ' +
    'deletes exact keys and does not recurse.',
  readOnly: false,
  destructive: true,
  idempotent: true,
  inputShape: {
    bucket_id: id('Bucket id.'),
    paths: z
      .array(bucketPath('Absolute file path, e.g. /tmp/sample.csv.'))
      .min(1)
      .max(20)
      .describe('Files to delete (1-20).'),
  },
  operations: [
    { method: 'DELETE', path: '/buckets/{bucketId}/data', operationId: 'deleteFiles' },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    const directories = args.paths.filter((path) => path.endsWith('/'));
    if (directories.length > 0) {
      throw new TypeError(`Directories cannot be deleted by this tool: ${directories.join(', ')}.`);
    }
    await context.api.call<unknown>({
      method: 'DELETE',
      path: `/buckets/${encodeURIComponent(args.bucket_id)}/data`,
      query: { path: args.paths },
    });
    const notified = await context.notify({
      icon: 'trash',
      subject: `Files deleted: ${args.paths.length} in ${args.bucket_id}`,
      body: `An MCP agent deleted ${args.paths.join(', ')} from bucket ${args.bucket_id}.`,
      vars: { action: 'delete_bucket_file', bucket_id: args.bucket_id, paths: args.paths.join(',') },
      to: await recipientsFor(context.api, undefined),
    });
    return { bucket_id: args.bucket_id, deleted: args.paths, ...notification(notified) };
  },
});

export const destructiveTools = [cancelRun, cancelWorkflowRun, deleteWorkspace, deleteBucketFile];
