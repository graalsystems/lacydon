// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { MEDIA } from '../api/media.ts';
import { assertProjectAllowed, defineTool } from './types.ts';
import { fileContent, id, items, newestFirst, pageQuery, pageShape, paged, pick } from './shared.ts';

/**
 * Read — projects, job runs, metrics and workflows (ADR 0022).
 * Compact outputs: a run is summed up by its state fields, a workflow by its identity and its
 * schedule; the full detail remains accessible through the corresponding `get_*` tool.
 */

const RUN_FIELDS = [
  'id',
  'name',
  'status',
  'job_id',
  'workflow_id',
  'project_id',
  'initiator',
  'external_ref',
  'infrastructure_id',
  'created',
  'updated',
] as const;
const runSummary = (run: unknown) => pick(run, RUN_FIELDS);

export const getProject = defineTool({
  name: 'get_project',
  title: 'Get a project',
  description:
    'Details of one project (name, description, owner, labels). With `include_stats`, also the run counters of ' +
    'the project (total, completed, failed, running).',
  readOnly: true,
  inputShape: {
    project_id: id('Project id.'),
    include_stats: z.boolean().optional().describe('Also return run statistics (one more call).'),
  },
  operations: [
    { method: 'GET', path: '/projects/{projectId}', operationId: 'findProjectById' },
    {
      method: 'GET',
      path: '/projects/{projectId}/stats',
      operationId: 'getStatsByProjectId',
      when: 'include_stats',
    },
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const path = `/projects/${encodeURIComponent(args.project_id)}`;
    const { data } = await context.api.call<unknown>({ method: 'GET', path, accept: MEDIA.project });
    if (!args.include_stats) return { project: data };
    const { data: stats } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/stats`,
      accept: MEDIA.stats,
    });
    return { project: data, stats };
  },
});

export const listRuns = defineTool({
  name: 'list_runs',
  title: 'List job runs',
  description:
    'Recent job runs, newest first. With `job_id`: the runs of that job. With `project_id`: the latest runs of ' +
    'the project, each with its job. With neither: the latest runs of the whole tenant. `status` filters ' +
    '(e.g. failed, running) — useful to find what broke.',
  readOnly: true,
  inputShape: {
    job_id: id('Job id.').optional(),
    project_id: id('Project id.').optional(),
    status: z
      .string()
      .regex(/^[a-z_]+$/)
      .max(32)
      .optional()
      .describe('Run status to keep (queued, running, succeeded, failed, killed...).'),
    external_ref: z
      .string()
      .min(1)
      .max(256)
      .optional()
      .describe(
        'Only the runs launched with this external reference (`run_job` `external_ref`, exact match).',
      ),
    limit: z.number().int().min(1).max(100).optional().describe('Maximum number of runs (default 20).'),
  },
  operations: [
    { method: 'GET', path: '/jobs/{jobId}/runs', operationId: 'findRunsByJobId', when: 'job_id given' },
    {
      method: 'GET',
      path: '/projects/{projectId}/runs',
      operationId: 'findLatestRunsByProjectId',
      when: 'project_id given',
    },
    { method: 'GET', path: '/runs', operationId: 'findLatestRuns', when: 'neither job_id nor project_id' },
  ],
  async run(context, args) {
    if (args.job_id && args.project_id) throw new TypeError('Pass `job_id` or `project_id`, not both.');
    const limit = args.limit ?? 20;
    if (args.job_id) {
      const { data } = await context.api.call<unknown>({
        method: 'GET',
        path: `/jobs/${encodeURIComponent(args.job_id)}/runs`,
        ...(args.external_ref ? { query: { external_ref: args.external_ref } } : {}),
        accept: MEDIA.jobrun,
      });
      const all = newestFirst(items<{ created?: string; status?: string }>(data).items).filter(
        (run) => !args.status || run.status === args.status,
      );
      return { job_id: args.job_id, total: all.length, runs: all.slice(0, limit).map(runSummary) };
    }
    // An agent limited to a project (GRAAL_MCP_PROJECT_ID) does not see the runs of the whole tenant.
    const projectId = args.project_id ?? context.tenant.projectId;
    if (projectId) assertProjectAllowed(context.tenant, projectId);
    const path = projectId ? `/projects/${encodeURIComponent(projectId)}/runs` : '/runs';
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path,
      // `number` is mandatory in the contract: the number of runs wanted.
      query: {
        number: limit,
        ...(args.status ? { status: args.status } : {}),
        ...(args.external_ref ? { external_ref: args.external_ref } : {}),
      },
      accept: MEDIA.jobrunWithJob,
    });
    const list = items<{ run?: unknown; job?: unknown }>(data).items;
    return {
      ...(projectId ? { project_id: projectId } : {}),
      total: list.length,
      runs: list.map((entry) => ({
        ...runSummary(entry.run),
        job: pick(entry.job, ['id', 'name', 'project_id']),
      })),
    };
  },
});

export const listRunFiles = defineTool({
  name: 'list_run_files',
  title: 'List job run output files',
  description: 'Names of the files produced by a job run (reports, outputs). Read one with `read_run_file`.',
  readOnly: true,
  inputShape: { job_id: id('Job id.'), run_id: id('Run id.') },
  operations: [{ method: 'GET', path: '/jobs/{jobId}/runs/{runId}/files', operationId: 'getRunFiles' }],
  async run(context, args) {
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `/jobs/${encodeURIComponent(args.job_id)}/runs/${encodeURIComponent(args.run_id)}/files`,
      accept: 'application/json',
    });
    const files = items<unknown>(data).items;
    return { job_id: args.job_id, run_id: args.run_id, total: files.length, files };
  },
});

export const readRunFile = defineTool({
  name: 'read_run_file',
  title: 'Read a job run output file',
  description:
    'Content of one file produced by a job run. UTF-8 text is returned as is, binary as base64; the content is ' +
    'truncated to `max_bytes` (default 64 KiB).',
  readOnly: true,
  inputShape: {
    job_id: id('Job id.'),
    run_id: id('Run id.'),
    filename: z
      .string()
      .min(1)
      .max(255)
      .regex(/^[^/\\]+$/, 'filename: a file name, not a path')
      .refine((value) => value !== '..' && value !== '.', 'filename: a file name, not a path')
      .describe('File name, as returned by `list_run_files`.'),
    max_bytes: z.number().int().min(1).max(1_048_576).optional().describe('Maximum bytes returned.'),
  },
  operations: [
    { method: 'GET', path: '/jobs/{jobId}/runs/{runId}/files/{filename}', operationId: 'getFile' },
  ],
  async run(context, args) {
    const { bytes } = await context.api.bytes({
      method: 'GET',
      path:
        `/jobs/${encodeURIComponent(args.job_id)}/runs/${encodeURIComponent(args.run_id)}` +
        `/files/${encodeURIComponent(args.filename)}`,
      accept: 'application/octet-stream',
    });
    return { filename: args.filename, ...fileContent(bytes, args.max_bytes ?? 65_536) };
  },
});

export const listWorkflows = defineTool({
  name: 'list_workflows',
  title: 'List workflows',
  description:
    'List the workflows (DAGs of jobs) of a project, or of the whole tenant when `project_id` is omitted. ' +
    'Paginated.',
  readOnly: true,
  inputShape: { project_id: id('Project id. Omitted: the whole tenant.').optional(), ...pageShape },
  operations: [
    {
      method: 'GET',
      path: '/projects/{projectId}/workflows',
      operationId: 'findWorkflowsByProjectId',
      when: 'project_id given',
    },
    { method: 'GET', path: '/workflows', operationId: 'findWorkflows', when: 'project_id omitted' },
  ],
  async run(context, args) {
    const projectId = args.project_id ?? context.tenant.projectId;
    if (projectId) assertProjectAllowed(context.tenant, projectId);
    const path = projectId ? `/projects/${encodeURIComponent(projectId)}/workflows` : '/workflows';
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path,
      query: pageQuery(args),
      accept: MEDIA.workflow,
    });
    return {
      ...(projectId ? { project_id: projectId } : {}),
      ...paged(items<unknown>(data), 'workflows', (workflow) => ({
        ...pick(workflow, ['id', 'name', 'description', 'project_id', 'schedule', 'updated']),
        tasks: Array.isArray((workflow as { tasks?: unknown[] }).tasks)
          ? (workflow as { tasks: unknown[] }).tasks.length
          : 0,
      })),
    };
  },
});

export const getWorkflow = defineTool({
  name: 'get_workflow',
  title: 'Get a workflow',
  description:
    'Full definition of a workflow: its tasks and their dependencies, schedule, parameters. With ' +
    '`include_stats`, also the run counters.',
  readOnly: true,
  inputShape: {
    workflow_id: id('Workflow id.'),
    include_stats: z.boolean().optional().describe('Also return run statistics (one more call).'),
  },
  operations: [
    { method: 'GET', path: '/workflows/{workflowId}', operationId: 'findWorkflowById' },
    {
      method: 'GET',
      path: '/workflows/{workflowId}/stats',
      operationId: 'getStatsByWorkflowId',
      when: 'include_stats',
    },
  ],
  async run(context, args) {
    const path = `/workflows/${encodeURIComponent(args.workflow_id)}`;
    const { data } = await context.api.call<{ project_id?: string }>({
      method: 'GET',
      path,
      accept: MEDIA.workflow,
    });
    if (data?.project_id) assertProjectAllowed(context.tenant, data.project_id);
    if (!args.include_stats) return { workflow: data };
    const { data: stats } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/stats`,
      accept: MEDIA.stats,
    });
    return { workflow: data, stats };
  },
});

export const getWorkflowRun = defineTool({
  name: 'get_workflow_run',
  title: 'Get a workflow run',
  description:
    'State of a workflow execution. With `run_id`: that run and its events (which task started, failed...). ' +
    'Without: the latest run plus a summary of the most recent ones — use it right after `run_workflow`.',
  readOnly: true,
  inputShape: {
    workflow_id: id('Workflow id.'),
    run_id: id('Workflow run id. Omitted: the most recent run.').optional(),
    limit: z
      .number()
      .int()
      .min(1)
      .max(50)
      .optional()
      .describe('Recent runs listed when `run_id` is omitted.'),
  },
  operations: [
    {
      method: 'GET',
      path: '/workflows/{workflowId}/runs/{runId}',
      operationId: 'findRunByWorkflowIdAndRunId',
      when: 'run_id given',
    },
    {
      method: 'GET',
      path: '/workflows/{workflowId}/runs/{runId}/events',
      operationId: 'findEventsByWorkflowIdAndRunId',
      when: 'run_id given',
    },
    {
      method: 'GET',
      path: '/workflows/{workflowId}/runs',
      operationId: 'findRunsByWorkflowId',
      when: 'run_id omitted',
    },
  ],
  async run(context, args) {
    const workflow = encodeURIComponent(args.workflow_id);
    if (args.run_id) {
      const path = `/workflows/${workflow}/runs/${encodeURIComponent(args.run_id)}`;
      const { data } = await context.api.call<unknown>({ method: 'GET', path, accept: MEDIA.workflowrun });
      const { data: events } = await context.api.call<unknown>({
        method: 'GET',
        path: `${path}/events`,
        accept: MEDIA.event,
      });
      return { run: data, events: items<unknown>(events).items };
    }
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: `/workflows/${workflow}/runs`,
      accept: MEDIA.workflowrun,
    });
    const runs = newestFirst(items<{ created?: string }>(data).items);
    return {
      total_runs: runs.length,
      run: runs[0] ?? null,
      recent: runs.slice(0, args.limit ?? 10).map(runSummary),
    };
  },
});

export const workloadReadTools = [
  getProject,
  listRuns,
  listRunFiles,
  readRunFile,
  listWorkflows,
  getWorkflow,
  getWorkflowRun,
];
