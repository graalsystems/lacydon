// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { multipartFiles } from './data-handlers';
import { adminDb } from './admin-db';
import { CURRENT_USER, db, EMPTY_TENANTS, INSTANCE_TYPES, page } from './db';
import { sansAdmin, forbiddenFor } from './sans-admin';
import { workloadsDb, type MockEndpoint, type MockWorkspace } from './workloads-db';

/**
 * Handlers MSW des charges du lot **L5** : espaces de travail, endpoints de serving (sous un
 * projet) et streams. Contrat de `merged.yaml`, validé par `handlers.contract.test.ts`.
 *
 * Types d'espace de travail : Jupyter, VS Code, RStudio, et depuis le 2026-10-19 Grafana, Superset,
 * Metabase et Zeppelin sont créés (cible de la revue C13 :
 * images du résolveur, passerelle `apps-gateway`). SAS Studio (vague 5) et les types non repris
 * (livecoding) reçoivent 501 `feature_disabled` — la console affiche
 * « fonction indisponible » avec le badge « bientôt », comme les types de job non prouvés.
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

/** Le refus de `StreamManager` / `KubernetesStreamSchedulerAdapter`, message compris (la console le lit). */
const streamInvalid = (detail: string) =>
  HttpResponse.json(
    { code: 'STREAM_INVALID', message: `Stream invalid: ${detail}` },
    { status: 400, headers: MEDIA('error') },
  );
/**
 * Ce que rend le backend pour un flux sans identité (mesuré sur dev le 2026-10-19) : la colonne
 * `s_system.stream.identity_id` est NOT NULL, `app.errors.MissingField` la traduit en
 * 400 `MISSING_PARAMETER` nommant le champ.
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
/** Un extrait de `RESERVED_KAFKA_KEYS` (`KubernetesStreamSchedulerAdapter`). */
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
/** `labels` du corps de création (objet `clé → valeur`), gardés tels quels ; rien sinon. */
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
 * Quotas de RESSOURCES du locataire de démo (F8.12, `ResourceQuotaRules`) : la taille d'un pod contre
 * `job.cpu.max` / `job.memory.max`, puis la somme des espaces EN MARCHE (ou qui démarrent) plus la
 * demande contre `runs.cpu.max` / `runs.memory.max`. Les limites sont celles de `GET /quotas`
 * (`admin-db.ts`, une seule source : la jauge et le refus disent le même plafond) — le locataire de démo
 * a été relevé par l'administrateur de la plateforme (portée `tenant`, décision D6) à 12 vCPU / 64 Gio
 * en cours et 8 vCPU / 48 Gio par run. Graine : jupyter-conso (D4, 4 vCPU) et jupyter-meteo (D2, 2 vCPU)
 * tournent — 6 vCPU sur 12 ; un E8 (8 vCPU) est donc refusé, un GPU N8 (64 Gio) l'est par
 * `job.memory.max`. Le refus reprend mot pour mot le message du backend.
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

/** Le refus de quota pour un espace de `instanceType` qu'on crée ou démarre, `undefined` s'il passe. */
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
 * L'usage courant du locataire de démo, comme `ResourceUsageInputPort` : les espaces EN MARCHE (ou qui démarrent) —
 * le mock ne fait tourner aucun run sur une infrastructure. vCPU et Gio arrondis au-dessus, comme `QuotaManager`.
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

/** Le domaine des espaces de travail du mock (`platform.workspace.domain`). */
export const WORKSPACES_DOMAIN = 'ws.graal.test';

/** Types d'espace de travail que le mock DÉMARRE ; les autres répondent 501. */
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
 * `WorkspaceManager#findWorkspaceById` : `public_url` calculée à chaque lecture. Chaque espace est
 * servi par graal-api sur SON hôte (ADR 0028).
 */
const workspaceBody = (workspace: MockWorkspace, _tenant: string) => ({
  ...workspace,
  public_url: `https://${workspace.id}.${WORKSPACES_DOMAIN}/`,
});

/** `EndpointManager#setPublicUrl` : l'adresse d'appel est la route relayée de graal-api, jamais le pod. */
const endpointBody = ({ project_id: project, ...endpoint }: MockEndpoint, _tenant: string) => ({
  ...endpoint,
  public_url: `/api/v1/projects/${project}/endpoints/${endpoint.id}/proxy/infer`,
});

export function workloadsHandlers() {
  return [
    // --- espaces de travail -----------------------------------------------------------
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
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} est obligatoire.`);
      if (!PROVEN_WORKSPACE_TYPES.some((proven) => proven === type))
        return featureDisabled(
          `Les espaces de travail ${type} ne sont pas encore livrés sur cette installation.`,
        );
      if (
        !adminDb
          .infrastructures(tenantOf(request))
          .some((infra) => infra.id === text(input['infrastructure_id']))
      )
        return badRequest('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      // 078272fc : un espace part par le relais, dans graal.run.namespace — refusé sur une
      // infrastructure non fiable ou à namespace propre.
      const host = adminDb.infrastructure(tenantOf(request), text(input['infrastructure_id']));
      if (host && (host.trusted === false || host.target?.namespace))
        return badRequest(
          'INFRASTRUCTURE_WORKLOAD_UNSUPPORTED',
          `Infrastructure ${host.id} cannot host a workspace: ${host.trusted === false ? 'it is not trusted' : 'it has its own namespace'}`,
        );
      // #55 : rattacher exige un projet DE ce locataire (sinon 400 `PROJECT_NOT_FOUND`).
      const projectId = text(input['project_id']);
      if (projectId && !db.project(projectId)) return badRequest('PROJECT_NOT_FOUND', 'Projet inconnu.');
      // F8.12 : un espace créé démarre — il compte dans la somme des quotas de ressources.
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
      if (!workspace) return notFound('WORKSPACE_NOT_FOUND', 'Espace de travail inconnu.');
      return HttpResponse.json(workspaceBody(workspace, tenantOf(request)), { headers: MEDIA('workspace') });
    }),

    http.patch(route('/workspaces/:workspaceId'), async ({ params, request }) => {
      const operations = (await request.json()) as Operations;
      // `WorkspaceManager#updateWorkspace` : le type ne change pas (le backend oublie de le refuser).
      if (operations.some((operation) => operation.path === '/type'))
        return badRequest('WORKSPACE_INVALID', 'Le type d’un espace de travail ne change pas.');
      const project = operations.find(
        (operation) => operation.path === '/project_id' && operation.op !== 'remove',
      );
      if (project && !db.project(text(project.value)))
        return badRequest('PROJECT_NOT_FOUND', 'Projet inconnu.');
      const workspace = workloadsDb.patchWorkspace(String(params['workspaceId']), operations);
      if (!workspace) return notFound('WORKSPACE_NOT_FOUND', 'Espace de travail inconnu.');
      return HttpResponse.json(workspaceBody(workspace, tenantOf(request)), { headers: MEDIA('workspace') });
    }),

    http.delete(route('/workspaces/:workspaceId'), ({ params }) => {
      if (!workloadsDb.deleteWorkspace(String(params['workspaceId'])))
        return notFound('WORKSPACE_NOT_FOUND', 'Espace de travail inconnu.');
      return accepted();
    }),

    // #55 : démarrer, arrêter — 202 sans corps. Un membre ordinaire (`graal.mock.sans-admin`) n'a
    // pas `/workspace/edit` sur les espaces des autres : 403, comme `WorkspaceManager.onWorkspace`.
    ...(['start', 'stop'] as const).map((action) =>
      http.post(route(`/workspaces/:workspaceId/${action}`), ({ params }) => {
        const workspaceId = String(params['workspaceId']);
        const workspace = workloadsDb.workspace(workspaceId);
        if (!workspace) return notFound('WORKSPACE_NOT_FOUND', 'Espace de travail inconnu.');
        if (sansAdmin() && workspace.owner !== CURRENT_USER.id) return forbiddenFor('/workspace/edit');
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
      if (!workloadsDb.workspace(workspaceId))
        return notFound('WORKSPACE_NOT_FOUND', 'Espace de travail inconnu.');
      const files = await multipartFiles(request);
      if (files.length === 0)
        return badRequest('MISSING_PARAMETER', 'Aucun fichier dans le corps multipart.');
      workloadsDb.recordUpload(
        workspaceId,
        new URL(request.url).searchParams.get('path') ?? '/',
        files.map((file) => file.name),
      );
      // `WorkspaceHandler#uploadFile` : 201 sans corps.
      return new HttpResponse(null, { status: 201 });
    }),

    http.get(route('/workspaces/:workspaceId/logs'), ({ params }) => {
      const workspace = workloadsDb.workspace(String(params['workspaceId']));
      if (!workspace) return notFound('WORKSPACE_NOT_FOUND', 'Espace de travail inconnu.');
      return HttpResponse.json(workloadsDb.workspaceLogs(workspace), { headers: MEDIA('log') });
    }),

    // --- endpoints de serving (sous un projet) -----------------------------------------------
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
        if (!text(input[field])) return badRequest('MISSING_PARAMETER', `${field} est obligatoire.`);
      const replicas = input['replicas'] ?? 1;
      if (typeof replicas !== 'number' || !Number.isInteger(replicas) || replicas < 0 || replicas > 10)
        return badRequest('WRONG_TYPE_PARAMETER', 'replicas : un entier de 0 à 10.');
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
      if (!endpoint) return notFound('ENDPOINT_NOT_FOUND', 'Endpoint inconnu.');
      return HttpResponse.json(endpointBody(endpoint, tenantOf(request)), { headers: MEDIA('endpoint') });
    }),

    http.patch(route('/projects/:projectId/endpoints/:endpointId'), async ({ params, request }) => {
      const endpoint = workloadsDb.patchEndpoint(
        String(params['projectId']),
        String(params['endpointId']),
        (await request.json()) as Operations,
      );
      if (!endpoint) return notFound('ENDPOINT_NOT_FOUND', 'Endpoint inconnu.');
      return HttpResponse.json(endpointBody(endpoint, tenantOf(request)), { headers: MEDIA('endpoint') });
    }),

    http.delete(route('/projects/:projectId/endpoints/:endpointId'), ({ params }) => {
      if (!workloadsDb.deleteEndpoint(String(params['projectId']), String(params['endpointId'])))
        return notFound('ENDPOINT_NOT_FOUND', 'Endpoint inconnu.');
      return accepted();
    }),

    http.get(route('/projects/:projectId/endpoints/:endpointId/logs'), ({ params }) => {
      const endpoint = workloadsDb.endpoint(String(params['projectId']), String(params['endpointId']));
      if (!endpoint) return notFound('ENDPOINT_NOT_FOUND', 'Endpoint inconnu.');
      return HttpResponse.json(workloadsDb.endpointLogs(endpoint), { headers: MEDIA('log') });
    }),

    /** `callProxyInfer` : le backend relaie la réponse du serveur de modèle (un objet JSON, ADR 0063). */
    http.post(
      route('/projects/:projectId/endpoints/:endpointId/proxy/infer'),
      async ({ params, request }) => {
        const endpoint = workloadsDb.endpoint(String(params['projectId']), String(params['endpointId']));
        if (!endpoint) return notFound('ENDPOINT_NOT_FOUND', 'Endpoint inconnu.');
        const result = workloadsDb.infer(await request.json().catch(() => undefined));
        if (!result)
          return badRequest('ENDPOINT_INFERENCE_INVALID', 'The model refused the request: no rows.');
        return HttpResponse.json(result);
      },
    ),

    // --- streams --------------------------------------------------------------------------------
    // Une PAGE, comme `StreamHandler#findStreams` (`Mono<Page<Stream>>`, 20 par défaut) et comme le contrat depuis le
    // 2026-10-30 (`StreamPage`, `page`/`size`). Avant, le contrat déclarait un tableau nu et le mock le suivait : la
    // console marchait sur MSW et tombait en prod.
    http.get(route('/streams'), ({ request }) => {
      const url = new URL(request.url);
      const number = Number(url.searchParams.get('page') ?? 0);
      const size = Number(url.searchParams.get('size') ?? 20);
      const streams = isEmptyTenant(request) ? [] : workloadsDb.streams();
      return HttpResponse.json(page(streams, number, size), { headers: MEDIA('stream') });
    }),

    http.post(route('/streams'), async ({ request }) => {
      const input = (await request.json()) as Record<string, unknown>;
      if (!text(input['name'])) return badRequest('MISSING_PARAMETER', 'name est obligatoire.');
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
      // Comme `StreamManager` : un flux sans type, ou géré sans moteur connu, est refusé.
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
        return badRequest('INFRASTRUCTURE_NOT_FOUND', 'Infrastructure inconnue.');
      const conf = (options['conf'] ?? {}) as Record<string, string>;
      if (engine === 'pulsar' && Object.keys(conf).length > 0)
        return streamInvalid('conf is not supported for a managed pulsar stream');
      const reserved = Object.keys(conf).find((key) => RESERVED_KAFKA_KEYS.includes(key));
      if (reserved) return streamInvalid(`conf: ${reserved} is set by the platform`);
      // Comme le backend : la validation du moteur passe d'abord, l'identité manque à l'écriture.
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
      if (!stream) return notFound('STREAM_NOT_FOUND', 'Stream inconnu.');
      return HttpResponse.json(stream, { headers: MEDIA('stream') });
    }),

    http.patch(route('/streams/:streamId'), async ({ params, request }) => {
      const stream = workloadsDb.patchStream(
        String(params['streamId']),
        (await request.json()) as Operations,
      );
      if (!stream) return notFound('STREAM_NOT_FOUND', 'Stream inconnu.');
      return HttpResponse.json(stream, { headers: MEDIA('stream') });
    }),

    // Explorateur d'un flux (lecture seule) : sans sujet, les sujets ; avec un sujet, partitions et derniers messages.
    http.post(route('/streams/:streamId/inspect'), async ({ params, request }) => {
      const stream = workloadsDb.stream(String(params['streamId']));
      if (!stream) return notFound('STREAM_NOT_FOUND', 'Stream inconnu.');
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
        return notFound('STREAM_NOT_FOUND', 'Stream inconnu.');
      return accepted();
    }),
  ];
}
