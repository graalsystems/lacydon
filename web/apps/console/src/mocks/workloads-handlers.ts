// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { multipartFiles } from './data-handlers';
import { adminDb } from './admin-db';
import { CURRENT_USER, db, EMPTY_TENANTS, INSTANCE_TYPES, page } from './db';
import { withoutAdmin, forbiddenFor } from './no-admin';
import { workloadsDb, type MockEndpoint, type MockWorkspace } from './workloads-db';

/**
 * MSW handlers of the lot **L5** workloads: workspaces, serving endpoints (under a
 * project) and streams. Contract of `merged.yaml`, validated by `handlers.contract.test.ts`.
 *
 * Workspace types: Jupyter, VS Code, RStudio, and since 2026-10-19 Grafana, Superset,
 * Metabase and Zeppelin are created (target of review C13:
 * resolver images, `apps-gateway` gateway). SAS Studio (wave 5) and the types not carried over
 * (livecoding) receive 501 `feature_disabled` — the console displays
 * "feature unavailable" with the "coming soon" badge, like unproven job types.
 */
const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const notFound = (code: string, message: string) =>
  HttpResponse.json({ code, message }, { status: 404, headers: MEDIA('error') });
const badRequest = (code: string, reason: string) =>
  HttpResponse.json({ code, message: 'Bad request', reason }, { status: 400, headers: MEDIA('error') });
const accepted = () => new HttpResponse(null, { status: 202 });
const featureDisabled = (reason: string) =>
  HttpResponse.json(
    { code: 'feature_disabled', message: 'Feature disabled', reason },
    { status: 501, headers: MEDIA('error') },
  );

/** The refusal of `StreamManager` / `KubernetesStreamSchedulerAdapter`, message included (the console reads it). */
const streamInvalid = (detail: string) =>
  HttpResponse.json(
    { code: 'STREAM_INVALID', message: `Stream invalid: ${detail}` },
    { status: 400, headers: MEDIA('error') },
  );
/**
 * What the backend returns for a stream without identity (measured on dev on 2026-10-19): the column
 * `s_system.stream.identity_id` is NOT NULL, `app.errors.MissingField` translates it into
 * 400 `MISSING_PARAMETER` naming the field.
 */
const missingIdentity = () =>
  HttpResponse.json(
    {
      code: 'MISSING_PARAMETER',
      message: 'Parameter identity_id is mandatory',
      errors: [
        { field: 'identity_id', code: 'MISSING_PARAMETER', message: 'Parameter identity_id is mandatory' },
      ],
    },
    { status: 400, headers: MEDIA('error') },
  );
/** An excerpt of `RESERVED_KAFKA_KEYS` (`KubernetesStreamSchedulerAdapter`). */
const RESERVED_KAFKA_KEYS = [
  'listeners',
  'advertised.listeners',
  'process.roles',
  'node.id',
  'controller.quorum.voters',
  'log.dirs',
];

type Operations = { op: string; path: string; value?: unknown }[];
const text = (value: unknown) => (typeof value === 'string' ? value.trim() : '');
/** `labels` of the creation body (`key → value` object), kept as is; nothing otherwise. */
const labelsIn = (value: unknown): { labels?: Record<string, string> } =>
  value && typeof value === 'object' && !Array.isArray(value)
    ? { labels: value as Record<string, string> }
    : {};
const tenantOf = (request: Request) => request.headers.get('X-Tenant') ?? '';
const isEmptyTenant = (request: Request) => EMPTY_TENANTS.includes(tenantOf(request));
const pageParams = (request: Request) => {
  const url = new URL(request.url);
  return {
    number: Number(url.searchParams.get('page') ?? 0),
    size: Number(url.searchParams.get('size') ?? 20),
  };
};

/**
 * RESOURCE quotas of the demo tenant (F8.12, `ResourceQuotaRules`): the size of a pod against
 * `job.cpu.max` / `job.memory.max`, then the sum of the RUNNING (or starting) workspaces plus the
 * request against `runs.cpu.max` / `runs.memory.max`. The limits are those of `GET /quotas`
 * (`admin-db.ts`, a single source: the gauge and the refusal say the same cap) — the demo tenant
 * was raised by the platform administrator (scope `tenant`, decision D6) to 12 vCPU / 64 GiB
 * in progress and 8 vCPU / 48 GiB per run. Seed: jupyter-conso (D4, 4 vCPU) and jupyter-meteo (D2, 2 vCPU)
 * are running — 6 vCPU out of 12; an E8 (8 vCPU) is therefore refused, a GPU N8 (64 GiB) is refused by
 * `job.memory.max`. The refusal repeats the backend message word for word.
 */
export function mockResourceQuotas() {
  const limit = (key: string, fallback: number) => adminDb.quota(key)?.limit ?? fallback;
  return {
    'job.cpu.max': limit('job.cpu.max', 4),
    'job.memory.max': limit('job.memory.max', 10),
    'runs.cpu.max': limit('runs.cpu.max', 8),
    'runs.memory.max': limit('runs.memory.max', 16),
  };
}

const gib = (memory: string | undefined) => {
  const match = /^(\d+(?:\.\d+)?)\s*(Gi|Mi)?$/u.exec(memory ?? '');
  if (!match) return 0;
  return match[2] === 'Mi' ? Number(match[1]) / 1024 : Number(match[1]);
};
const footprint = (instanceType: string) => {
  const type = INSTANCE_TYPES.find((candidate) => candidate.id === instanceType);
  return { cpus: type?.cpus ?? 0, memory: gib(type?.memory) };
};
const quotaExceeded = (key: string, unit: string, max: number, current: number, requested: number) =>
  HttpResponse.json(
    {
      code: 'QUOTA_EXCEEDED',
      message: `Operation results in exceeding quota ${key} (${unit}). Maximum allowed: ${max}, Current in use: ${current}, Additional requested: ${requested}.`,
    },
    { status: 400, headers: MEDIA('error') },
  );

/** The quota refusal for a workspace of `instanceType` being created or started, `undefined` if it passes. */
export function workspaceQuotaRefusal(instanceType: string, excluding?: string): Response | undefined {
  const quotas = mockResourceQuotas();
  const requested = footprint(instanceType);
  if (requested.cpus > quotas['job.cpu.max'])
    return quotaExceeded('job.cpu.max', 'vCPU', quotas['job.cpu.max'], 0, requested.cpus);
  if (requested.memory > quotas['job.memory.max'])
    return quotaExceeded('job.memory.max', 'GiB', quotas['job.memory.max'], 0, requested.memory);
  const running = workloadsDb
    .workspaces()
    .filter(
      (workspace) =>
        workspace.id !== excluding && ['running', 'starting', 'pending'].includes(workspace.status),
    )
    .map((workspace) => footprint(workspace.instance_type));
  const cpus = running.reduce((sum, item) => sum + item.cpus, 0);
  const memory = running.reduce((sum, item) => sum + item.memory, 0);
  if (cpus + requested.cpus > quotas['runs.cpu.max'])
    return quotaExceeded('runs.cpu.max', 'vCPU', quotas['runs.cpu.max'], cpus, requested.cpus);
  if (memory + requested.memory > quotas['runs.memory.max'])
    return quotaExceeded('runs.memory.max', 'GiB', quotas['runs.memory.max'], memory, requested.memory);
  return undefined;
}

/**
 * The current usage of the demo tenant, like `ResourceUsageInputPort`: the RUNNING (or starting) workspaces —
 * the mock runs no run on an infrastructure. vCPU and GiB rounded up, like `QuotaManager`.
 */
export function mockResourceUsage() {
  const running = workloadsDb
    .workspaces()
    .filter((workspace) => ['running', 'starting', 'pending'].includes(workspace.status))
    .map((workspace) => footprint(workspace.instance_type));
  return {
    runs: 0,
    cpus: Math.ceil(running.reduce((sum, item) => sum + item.cpus, 0)),
    memory: Math.ceil(running.reduce((sum, item) => sum + item.memory, 0)),
  };
}

/** The domain of the mock's workspaces (`platform.workspace.domain`). */
export const WORKSPACES_DOMAIN = 'ws.graal.test';

/** Workspace types the mock STARTS; the others answer 501. */
export const PROVEN_WORKSPACE_TYPES = [
  'jupyter',
  'vscode',
  'rstudio',
  'grafana',
  'superset',
  'metabase',
  'zeppelin',
] as const;

/**
 * `WorkspaceManager#findWorkspaceById`: `public_url` computed on each read. Each workspace is
 * served by graal-api on ITS host (ADR 0028).
 */
const workspaceBody = (workspace: MockWorkspace, _tenant: string) => ({
  ...workspace,
  public_url: `https://${workspace.id}.${WORKSPACES_DOMAIN}/`,
});

/** `EndpointManager#setPublicUrl`: the call address is the relayed route of graal-api, never the pod. */
const endpointBody = ({ project_id: project, ...endpoint }: MockEndpoint, _tenant: string) => ({
  ...endpoint,
  public_url: `/api/v1/projects/${project}/endpoints/${endpoint.id}/proxy/infer`,
});

export function workloadsHandlers() {
  return [
    // --- workspaces -----------------------------------------------------------
    http.get(route('/workspaces'), ({ request }) => {
      const { number, size } = pageParams(request);
      const tenant = tenantOf(request);
      const workspaces = isEmptyTenant(request) ? [] : workloadsDb.workspaces();
      return HttpResponse.json(
        page(
          workspaces.map((workspace) => workspaceBody(workspace, tenant)),
          number,
          size,
        ),
        { headers: MEDIA('workspace') },
      );
    }),

    http.post(route('/workspaces'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      const type = text(input['type']);
      for (const field of ['name', 'type', 'instance_type', 'infrastructure_id'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} is required.`);
      if (!PROVEN_WORKSPACE_TYPES.some((proven) => proven === type))
        return featureDisabled(`${type} workspaces are not delivered on this installation yet.`);
      if (
        !adminDb
          .infrastructures(tenantOf(request))
          .some((infra) => infra.id === text(input['infrastructure_id']))
      )
        return badRequest('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      // 078272fc: a workspace leaves through the relay, in graal.run.namespace — refused on an
      // untrusted infrastructure or one with its own namespace.
      const host = adminDb.infrastructure(tenantOf(request), text(input['infrastructure_id']));
      if (host && (host.trusted === false || host.target?.namespace))
        return badRequest(
          'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED',
          `Infrastructure ${host.id} cannot host a workspace: ${host.trusted === false ? 'it is not trusted' : 'it has its own namespace'}`,
        );
      // #55: attaching requires a project OF this tenant (otherwise 400 `PROJECT_NOT_FOUND`).
      const projectId = text(input['project_id']);
      if (projectId && !db.project(projectId)) return badRequest('PROJECT_NOT_FOUND', 'Unknown project.');
      // F8.12: a created workspace starts — it counts in the sum of the resource quotas.
      const refusal = workspaceQuotaRefusal(text(input['instance_type']));
      if (refusal) return refusal;
      const workspace = workloadsDb.createWorkspace({
        name: text(input['name']),
        type,
        description: text(input['description']),
        instance_type: text(input['instance_type']),
        infrastructure_id: text(input['infrastructure_id']),
        owner: CURRENT_USER.id,
        ...(projectId ? { project_id: projectId } : {}),
        ...labelsIn(input['labels']),
      });
      return HttpResponse.json(workspaceBody(workspace, tenantOf(request)), {
        status: 201,
        headers: MEDIA('workspace'),
      });
    }),

    http.get(route('/workspaces/:workspaceId'), ({ params, request }) => {
      const workspace = workloadsDb.workspace(String(params['workspaceId']));
      if (!workspace) return notFound('WORKSPACE_NOT_FOUND', 'Unknown workspace.');
      return HttpResponse.json(workspaceBody(workspace, tenantOf(request)), { headers: MEDIA('workspace') });
    }),

    http.patch(route('/workspaces/:workspaceId'), async ({ params, request }) => {
      const operations = (await request.json()) as Operations;
      // `WorkspaceManager#updateWorkspace`: the type does not change (the backend forgets to refuse it).
      if (operations.some((operation) => operation.path === '/type'))
        return badRequest('WORKSPACE_INVALID', 'The type of a workspace does not change.');
      const project = operations.find(
        (operation) => operation.path === '/project_id' && operation.op !== 'remove',
      );
      if (project && !db.project(text(project.value)))
        return badRequest('PROJECT_NOT_FOUND', 'Unknown project.');
      const workspace = workloadsDb.patchWorkspace(String(params['workspaceId']), operations);
      if (!workspace) return notFound('WORKSPACE_NOT_FOUND', 'Unknown workspace.');
      return HttpResponse.json(workspaceBody(workspace, tenantOf(request)), { headers: MEDIA('workspace') });
    }),

    http.delete(route('/workspaces/:workspaceId'), ({ params }) => {
      if (!workloadsDb.deleteWorkspace(String(params['workspaceId'])))
        return notFound('WORKSPACE_NOT_FOUND', 'Unknown workspace.');
      return accepted();
    }),

    // #55: start, stop — 202 without body. An ordinary member (`graal.mock.no-admin`) does not
    // have `/workspace/edit` on others' workspaces: 403, like `WorkspaceManager.onWorkspace`.
    ...(['start', 'stop'] as const).map((action) =>
      http.post(route(`/workspaces/:workspaceId/${action}`), ({ params }) => {
        const workspaceId = String(params['workspaceId']);
        const workspace = workloadsDb.workspace(workspaceId);
        if (!workspace) return notFound('WORKSPACE_NOT_FOUND', 'Unknown workspace.');
        if (withoutAdmin() && workspace.owner !== CURRENT_USER.id) return forbiddenFor('/workspace/edit');
        if (action === 'start' && !['running', 'starting', 'pending'].includes(workspace.status)) {
          const refusal = workspaceQuotaRefusal(workspace.instance_type, workspaceId);
          if (refusal) return refusal;
        }
        workloadsDb.setPower(workspaceId, action === 'start');
        return accepted();
      }),
    ),

    http.post(route('/workspaces/:workspaceId/files'), async ({ params, request }) => {
      const workspaceId = String(params['workspaceId']);
      if (!workloadsDb.workspace(workspaceId)) return notFound('WORKSPACE_NOT_FOUND', 'Unknown workspace.');
      const files = await multipartFiles(request);
      if (files.length === 0) return badRequest('MISSING_PARAMETER', 'No file in the multipart body.');
      workloadsDb.recordUpload(
        workspaceId,
        new URL(request.url).searchParams.get('path') ?? '/',
        files.map((file) => file.name),
      );
      // `WorkspaceHandler#uploadFile`: 201 without body.
      return new HttpResponse(null, { status: 201 });
    }),

    http.get(route('/workspaces/:workspaceId/logs'), ({ params }) => {
      const workspace = workloadsDb.workspace(String(params['workspaceId']));
      if (!workspace) return notFound('WORKSPACE_NOT_FOUND', 'Unknown workspace.');
      return HttpResponse.json(workloadsDb.workspaceLogs(workspace), { headers: MEDIA('log') });
    }),

    // --- serving endpoints (under a project) -----------------------------------------------
    http.get(route('/projects/:projectId/endpoints'), ({ params, request }) => {
      const { number, size } = pageParams(request);
      const tenant = tenantOf(request);
      const endpoints = workloadsDb.endpoints(String(params['projectId']));
      return HttpResponse.json(
        page(
          endpoints.map((endpoint) => endpointBody(endpoint, tenant)),
          number,
          size,
        ),
        { headers: MEDIA('endpoint') },
      );
    }),

    http.post(route('/projects/:projectId/endpoints'), async ({ params, request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      for (const field of ['name', 'type', 'model_id', 'model_version', 'instance_type', 'infrastructure_id'])
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} is required.`);
      const replicas = input['replicas'] ?? 1;
      if (typeof replicas !== 'number' || !Number.isInteger(replicas) || replicas < 0 || replicas > 10)
        return badRequest('WRONG_TYPE_PARAMETER', 'replicas: an integer from 0 to 10.');
      const endpoint = workloadsDb.createEndpoint(String(params['projectId']), {
        name: text(input['name']),
        type: text(input['type']),
        description: text(input['description']),
        model_id: text(input['model_id']),
        model_version: text(input['model_version']),
        replicas,
        instance_type: text(input['instance_type']),
        infrastructure_id: text(input['infrastructure_id']),
        owner: CURRENT_USER.id,
        ...labelsIn(input['labels']),
      });
      return HttpResponse.json(endpointBody(endpoint, tenantOf(request)), {
        status: 201,
        headers: MEDIA('endpoint'),
      });
    }),

    http.get(route('/projects/:projectId/endpoints/:endpointId'), ({ params, request }) => {
      const endpoint = workloadsDb.endpoint(String(params['projectId']), String(params['endpointId']));
      if (!endpoint) return notFound('ENDPOINT_NOT_FOUND', 'Endpoint unknown.');
      return HttpResponse.json(endpointBody(endpoint, tenantOf(request)), { headers: MEDIA('endpoint') });
    }),

    http.patch(route('/projects/:projectId/endpoints/:endpointId'), async ({ params, request }) => {
      const endpoint = workloadsDb.patchEndpoint(
        String(params['projectId']),
        String(params['endpointId']),
        (await request.json()) as Operations,
      );
      if (!endpoint) return notFound('ENDPOINT_NOT_FOUND', 'Endpoint unknown.');
      return HttpResponse.json(endpointBody(endpoint, tenantOf(request)), { headers: MEDIA('endpoint') });
    }),

    http.delete(route('/projects/:projectId/endpoints/:endpointId'), ({ params }) => {
      if (!workloadsDb.deleteEndpoint(String(params['projectId']), String(params['endpointId'])))
        return notFound('ENDPOINT_NOT_FOUND', 'Endpoint unknown.');
      return accepted();
    }),

    http.get(route('/projects/:projectId/endpoints/:endpointId/logs'), ({ params }) => {
      const endpoint = workloadsDb.endpoint(String(params['projectId']), String(params['endpointId']));
      if (!endpoint) return notFound('ENDPOINT_NOT_FOUND', 'Endpoint unknown.');
      return HttpResponse.json(workloadsDb.endpointLogs(endpoint), { headers: MEDIA('log') });
    }),

    /** `callProxyInfer`: the backend relays the model server's response (a JSON object, ADR 0063). */
    http.post(
      route('/projects/:projectId/endpoints/:endpointId/proxy/infer'),
      async ({ params, request }) => {
        const endpoint = workloadsDb.endpoint(String(params['projectId']), String(params['endpointId']));
        if (!endpoint) return notFound('ENDPOINT_NOT_FOUND', 'Endpoint unknown.');
        const result = workloadsDb.infer(await request.json().catch(() => undefined));
        if (!result)
          return badRequest('ENDPOINT_INFERENCE_INVALID', 'The model refused the request: no rows.');
        return HttpResponse.json(result);
      },
    ),

    // --- streams --------------------------------------------------------------------------------
    // A PAGE, like `StreamHandler#findStreams` (`Mono<Page<Stream>>`, 20 by default) and like the contract since
    // 2026-10-30 (`StreamPage`, `page`/`size`). Before, the contract declared a bare array and the mock
    // followed it: the
    // console worked on MSW and crashed in prod.
    http.get(route('/streams'), ({ request }) => {
      const url = new URL(request.url);
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 20);
      const streams = isEmptyTenant(request) ? [] : workloadsDb.streams();
      return HttpResponse.json(page(streams, number, size), { headers: MEDIA('stream') });
    }),

    http.post(route('/streams'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name is required.');
      const type = text(input['type']);
      const name = text(input['name']);
      const description = text(input['description']);
      const identityId = text(input['identity_id']);
      if (type === 'external') {
        if (!identityId) return missingIdentity();
        const stream = workloadsDb.createStream({
          name,
          description,
          type,
          identity_id: identityId,
          owner: CURRENT_USER.id,
          ...labelsIn(input['labels']),
          ...(text(input['username']) ? { username: text(input['username']) } : {}),
        });
        return HttpResponse.json(stream, { status: 201, headers: MEDIA('stream') });
      }
      // Like `StreamManager`: a stream without type, or managed without a known engine, is refused.
      const options = (input['options'] ?? {}) as Record<string, unknown>;
      const engine = options['type'];
      if (type !== 'managed' || (engine !== 'kafka' && engine !== 'pulsar'))
        return streamInvalid(`unsupported type ${type || 'null'}`);
      if (typeof options['number_brokers'] === 'number' && options['number_brokers'] > 1)
        return featureDisabled('stream.multi-node');
      const instanceType = text(options['broker_instance_type']) || text(options['instance_type']);
      if (!INSTANCE_TYPES.some((known) => known.id === instanceType))
        return HttpResponse.json(
          {
            code: 'WRONG_TYPE_PARAMETER',
            message: `Parameter broker_instance_type is expected to be a known instance type, got value: ${instanceType}`,
          },
          { status: 400, headers: MEDIA('error') },
        );
      if (
        !adminDb
          .infrastructures(tenantOf(request))
          .some((infra) => infra.id === text(input['infrastructure_id']))
      )
        return badRequest('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure unknown.');
      const conf = (options['conf'] ?? {}) as Record<string, string>;
      if (engine === 'pulsar' && Object.keys(conf).length > 0)
        return streamInvalid('conf is not supported for a managed pulsar stream');
      const reserved = Object.keys(conf).find((key) => RESERVED_KAFKA_KEYS.includes(key));
      if (reserved) return streamInvalid(`conf: ${reserved} is set by the platform`);
      // Like the backend: engine validation goes first, the identity is missing at write time.
      if (!identityId) return missingIdentity();
      const stream = workloadsDb.createStream({
        name,
        description,
        type: 'managed',
        identity_id: identityId,
        owner: CURRENT_USER.id,
        ...labelsIn(input['labels']),
        infrastructure_id: text(input['infrastructure_id']),
        options: {
          type: engine,
          broker_instance_type: instanceType,
          number_brokers: 1,
          ...(Object.keys(conf).length > 0 ? { conf } : {}),
        },
      });
      return HttpResponse.json(stream, { status: 201, headers: MEDIA('stream') });
    }),

    http.get(route('/streams/:streamId'), ({ params }) => {
      const stream = workloadsDb.stream(String(params['streamId']));
      if (!stream) return notFound('STREAM_NOT_FOUND', 'Stream unknown.');
      return HttpResponse.json(stream, { headers: MEDIA('stream') });
    }),

    http.patch(route('/streams/:streamId'), async ({ params, request }) => {
      const stream = workloadsDb.patchStream(
        String(params['streamId']),
        (await request.json()) as Operations,
      );
      if (!stream) return notFound('STREAM_NOT_FOUND', 'Stream unknown.');
      return HttpResponse.json(stream, { headers: MEDIA('stream') });
    }),

    // Explorer of a stream (read-only): without a topic, the topics; with a topic, partitions and latest messages.
    http.post(route('/streams/:streamId/inspect'), async ({ params, request }) => {
      const stream = workloadsDb.stream(String(params['streamId']));
      if (!stream) return notFound('STREAM_NOT_FOUND', 'Stream unknown.');
      const text = await request.text();
      const body = (text ? JSON.parse(text) : {}) as { topic?: string; limit?: number };
      if (body.limit !== undefined && (!Number.isInteger(body.limit) || body.limit < 1 || body.limit > 100))
        return badRequest('INVALID_PARAMETER', 'limit must be between 1 and 100');
      if (stream.type === 'external') return featureDisabled('stream.inspect.external');
      if (stream.status !== 'running')
        return HttpResponse.json(
          { code: 'STREAM_UNAVAILABLE', message: 'Stream is not running' },
          { status: 409, headers: MEDIA('error') },
        );
      const engine = stream.options?.type === 'pulsar' ? 'pulsar' : 'kafka';
      const inspection = workloadsDb.inspectStream(engine, body.topic, body.limit ?? 20);
      if (!inspection) return badRequest('STREAM_INVALID', `unknown topic ${body.topic}`);
      return HttpResponse.json(inspection, { headers: MEDIA('stream-inspection') });
    }),

    http.delete(route('/streams/:streamId'), ({ params }) => {
      if (!workloadsDb.deleteStream(String(params['streamId'])))
        return notFound('STREAM_NOT_FOUND', 'Stream unknown.');
      return accepted();
    }),
  ];
}
