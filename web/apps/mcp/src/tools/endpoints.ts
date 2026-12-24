// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { JSON_PATCH, MEDIA } from '../api/media.ts';
import { recipientsFor } from '../notify.ts';
import { assertProjectAllowed, defineTool } from './types.ts';
import {
  id,
  items,
  notification,
  NOTIFY_OPERATIONS,
  pick,
  resolveInfrastructure,
  resolveInstanceType,
} from './shared.ts';

/**
 * Serving endpoints (F7.4, ADR 0063): an endpoint serves ONE version of the model registry
 * (`model_id` = `<project>.<name>`, `model_version`) with `replicas` replicas, called by graal-api.
 * Reading and calling require the READ permission of the endpoint (querying a model writes nothing);
 * creating and changing replicas are notified writes. No tool deletes an endpoint.
 */

const ENDPOINT_FIELDS = [
  'id',
  'name',
  'type',
  'model_id',
  'model_version',
  'replicas',
  'status',
  'public_url',
  'instance_type',
  'infrastructure_id',
  'updated',
] as const;
const endpointSummary = (endpoint: unknown) => pick(endpoint, ENDPOINT_FIELDS);

const MAX_REPLICAS = 10;
const LABELS = { 'graal.systems/created-by': 'agent', 'graal.systems/agent': 'agent-mcp' };
const endpointsPath = (projectId: string) => `/projects/${encodeURIComponent(projectId)}/endpoints`;
const endpointPath = (projectId: string, endpointId: string) =>
  `${endpointsPath(projectId)}/${encodeURIComponent(endpointId)}`;

export const listEndpoints = defineTool({
  name: 'list_endpoints',
  title: 'List model endpoints',
  description:
    'The serving endpoints of a project: which registry model version each one serves, its replicas and ' +
    'status (running, starting, stopped, failed). Call one with `predict`.',
  readOnly: true,
  inputShape: { project_id: id('Project id.') },
  operations: [
    { method: 'GET', path: '/projects/{projectId}/endpoints', operationId: 'findEndpointsByProjectId' },
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const { data } = await context.api.call<unknown>({
      method: 'GET',
      path: endpointsPath(args.project_id),
      query: { page: 0, size: 100 },
      accept: MEDIA.endpoint,
    });
    const page = items(data);
    return { total: page.total, endpoints: page.items.map(endpointSummary) };
  },
});

export const getEndpoint = defineTool({
  name: 'get_endpoint',
  title: 'Get a model endpoint',
  description:
    'One serving endpoint: model and version served, replicas, live status, and the address to call. With ' +
    '`include_metadata`, also the served model signature (inputs, outputs) from the model server.',
  readOnly: true,
  inputShape: {
    project_id: id('Project id.'),
    endpoint_id: id('Endpoint id.'),
    include_metadata: z
      .boolean()
      .optional()
      .describe('Also ask the model server for its metadata (one more call).'),
  },
  operations: [
    {
      method: 'GET',
      path: '/projects/{projectId}/endpoints/{endpointId}',
      operationId: 'findEndpointByIdAndProjectId',
    },
    {
      method: 'GET',
      path: '/projects/{projectId}/endpoints/{endpointId}/proxy/metadata',
      operationId: 'callProxyMetadata',
      when: 'include_metadata',
    },
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const path = endpointPath(args.project_id, args.endpoint_id);
    const { data } = await context.api.call<unknown>({ method: 'GET', path, accept: MEDIA.endpoint });
    if (!args.include_metadata) return { endpoint: endpointSummary(data) };
    const { data: metadata } = await context.api.call<unknown>({
      method: 'GET',
      path: `${path}/proxy/metadata`,
      accept: 'application/json',
    });
    return { endpoint: endpointSummary(data), metadata };
  },
});

export const predict = defineTool({
  name: 'predict',
  title: 'Call a model endpoint',
  description:
    'Send rows to a running endpoint and return the model answer as is. MLflow shape: ' +
    '`{"dataframe_split": {"columns": [...], "data": [[...]]}}`, `{"dataframe_records": [{...}]}` or ' +
    '`{"instances": [...]}`. A stopped endpoint answers 503; a refused input answers 400 with the model message.',
  readOnly: true,
  inputShape: {
    project_id: id('Project id.'),
    endpoint_id: id('Endpoint id.'),
    payload: z
      .record(z.string(), z.unknown())
      .describe('The request body: a JSON object in the MLflow scoring shape.'),
  },
  operations: [
    {
      method: 'POST',
      path: '/projects/{projectId}/endpoints/{endpointId}/proxy/infer',
      operationId: 'callProxyInfer',
    },
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const { data } = await context.api.call<unknown>({
      method: 'POST',
      path: `${endpointPath(args.project_id, args.endpoint_id)}/proxy/infer`,
      contentType: 'application/json',
      accept: 'application/json',
      body: args.payload,
    });
    return { endpoint_id: args.endpoint_id, response: data };
  },
});

export const createEndpoint = defineTool({
  name: 'create_endpoint',
  title: 'Serve a model version',
  description:
    'Serve one version of the model registry behind an endpoint of its project (the model must belong to that ' +
    'project). The platform starts it in the background and counts it against the `endpoints` quota: follow ' +
    'its status with `get_endpoint`, then call it with `predict`. `type` is the model flavour (mlflow for a ' +
    'model logged with mlflow).',
  readOnly: false,
  inputShape: {
    project_id: id('Project id.'),
    name: z
      .string()
      .regex(/^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$/)
      .describe('Endpoint name (lowercase letters, digits, dashes).'),
    model_id: z
      .string()
      .min(1)
      .max(300)
      .describe('Registry model id, `<projectId>.<name>` (see the models tools).'),
    model_version: z.string().min(1).max(32).describe('Registry version number, e.g. "3".'),
    type: z
      .enum(['mlflow', 'sklearn', 'xgboost', 'lightgbm', 'tfserving', 'torchserve'])
      .optional()
      .describe(
        'Model flavour (default mlflow). tfserving expects a TensorFlow SavedModel in the version, torchserve a .mar archive.',
      ),
    replicas: z
      .number()
      .int()
      .min(0)
      .max(MAX_REPLICAS)
      .optional()
      .describe('Replicas (default 1; 0 = stopped).'),
    description: z.string().max(2000).optional(),
    instance_type: id('Sizing (see `list_instance_types`). Omitted: the smallest.').optional(),
    infrastructure_id: id('Infrastructure (see `list_infrastructures`). Omitted: the first one.').optional(),
  },
  operations: [
    { method: 'POST', path: '/projects/{projectId}/endpoints', operationId: 'createEndpointForProject' },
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
    assertProjectAllowed(context.tenant, args.project_id);
    const instanceType = await resolveInstanceType(context, args.instance_type, 'un endpoint');
    const infrastructureId = await resolveInfrastructure(context, args.infrastructure_id);
    const owner = await context.api.principal();
    const { data } = await context.api.call<{ id?: string; name?: string }>({
      method: 'POST',
      path: endpointsPath(args.project_id),
      contentType: MEDIA.endpoint,
      accept: MEDIA.endpoint,
      body: {
        name: args.name,
        type: args.type ?? 'mlflow',
        model_id: args.model_id,
        model_version: args.model_version,
        replicas: args.replicas ?? 1,
        instance_type: instanceType,
        infrastructure_id: infrastructureId,
        ...(args.description ? { description: args.description } : {}),
        ...(owner ? { owner } : {}),
        labels: LABELS,
      },
    });
    const notified = await context.notify({
      icon: 'brain-circuit',
      subject: `Endpoint created: ${args.name}`,
      body: `An MCP agent serves ${args.model_id} version ${args.model_version} behind endpoint "${args.name}".`,
      vars: { action: 'create_endpoint', endpoint_id: data?.id ?? '', model_id: args.model_id },
      to: await recipientsFor(context.api, args.project_id),
    });
    return {
      endpoint: endpointSummary(data),
      endpoint_id: data?.id ?? null,
      ...notification(notified),
      next: 'get_endpoint until status is running, then predict.',
    };
  },
});

export const scaleEndpoint = defineTool({
  name: 'scale_endpoint',
  title: 'Scale or stop a model endpoint',
  description:
    'Set the replicas of an endpoint, from 0 to 10. 0 stops it without deleting it (calls then answer 503); ' +
    'a positive number starts it again. The model and its version do not change.',
  readOnly: false,
  inputShape: {
    project_id: id('Project id.'),
    endpoint_id: id('Endpoint id.'),
    replicas: z.number().int().min(0).max(MAX_REPLICAS).describe('Target replicas (0 = stopped).'),
  },
  operations: [
    {
      method: 'PATCH',
      path: '/projects/{projectId}/endpoints/{endpointId}',
      operationId: 'updateEndpointByIdAndProjectId',
    },
    ...NOTIFY_OPERATIONS,
  ],
  async run(context, args) {
    assertProjectAllowed(context.tenant, args.project_id);
    const { data } = await context.api.call<{ name?: string }>({
      method: 'PATCH',
      path: endpointPath(args.project_id, args.endpoint_id),
      contentType: JSON_PATCH,
      accept: MEDIA.endpoint,
      body: [{ op: 'replace', path: '/replicas', value: args.replicas }],
    });
    const name = data?.name ?? args.endpoint_id;
    const notified = await context.notify({
      icon: 'brain-circuit',
      subject:
        args.replicas === 0
          ? `Endpoint stopped: ${name}`
          : `Endpoint at ${args.replicas} replica(s): ${name}`,
      body: `An MCP agent scaled endpoint "${name}" to ${args.replicas} replica(s).`,
      vars: { action: 'scale_endpoint', endpoint_id: args.endpoint_id, replicas: String(args.replicas) },
      to: await recipientsFor(context.api, args.project_id),
    });
    return { endpoint: endpointSummary(data), ...notification(notified) };
  },
});

export const endpointReadTools = [listEndpoints, getEndpoint, predict];
export const endpointWriteTools = [createEndpoint, scaleEndpoint];
