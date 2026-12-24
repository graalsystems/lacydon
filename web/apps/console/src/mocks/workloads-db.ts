// SPDX-License-Identifier: Apache-2.0
/**
 * MSW state of the interactive and serving workloads of lot **L5**: workspaces (Jupyter,
 * VS Code, RStudio), serving endpoints (under a project) and streams.
 *
 * Shapes of the CONTRACT, validated by `handlers.contract.test.ts`. A workspace created during the
 * session starts (`starting`) then becomes `running` after `WORKSPACE_START_MS`, computed on
 * the browser clock at read time, without a timer: a test replays the same sequence.
 */
import { MOCK_MODEL_ID } from './ml-db';
import { NOW } from '@/features/design-lab/fixtures';
import { AGENT_IDENTITY_ID, applyPatch, MOCK_PROJECT_ID } from './db';

const DAY = 86_400_000;
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();
type PatchOperation = { op: string; path: string; value?: unknown };

/** Fake domain of the public URLs (`.test` is reserved, RFC 2606). */
const APPS_DOMAIN = 'apps.graal.test';

/**
 * `SharedPublicUrlsUtils#getUrlFromInfrastructureWithPrefix`: `<id>.<tenant>.<infrastructure>.<domain>`,
 * served by the application gateway (`apps-gateway`, review C13) which authenticates before opening.
 */
export const publicUrl = (id: string, tenant: string, infrastructure: string) =>
  `https://${id}.${tenant}.${infrastructure}.${APPS_DOMAIN}`;

/** Cold start of a workspace ("a cold start costs 40 s" for real; 5 s here). */
export const WORKSPACE_START_MS = 5_000;

export type MockWorkspace = {
  id: string;
  name: string;
  description: string;
  version: string;
  type: string;
  instance_type: string;
  owner: string;
  infrastructure_id: string;
  /** Attached project (#55), optional: absent from the JSON for a free workspace (`NON_EMPTY`). */
  project_id?: string;
  status: string;
  created: string;
  updated: string;
  labels: Record<string, string>;
};

export type MockEndpoint = {
  id: string;
  project_id: string;
  name: string;
  description: string;
  version: string;
  type: string;
  /** A registry version (F7.4, ADR 0063): `model_id` + `model_version`, served with `replicas`. */
  model_id: string;
  model_version: string;
  replicas: number;
  instance_type: string;
  owner: string;
  infrastructure_id: string;
  status: string;
  created: string;
  updated: string;
  labels: Record<string, string>;
};

/**
 * A stream (contract of 2026-10-19): managed (Kafka or Pulsar `options`, `infrastructure_id`, `version`,
 * `status`, `public_url` = the bootstrap address of the Service in `graal-run`) or external.
 */
export type MockStream = {
  id: string;
  name: string;
  description: string;
  type: 'managed' | 'external';
  options?: {
    type: 'kafka' | 'pulsar';
    broker_instance_type: string;
    number_brokers: number;
    conf?: Record<string, string>;
  };
  infrastructure_id?: string;
  version: string;
  status?: string;
  public_url?: string;
  owner: string;
  identity_id: string;
  username?: string;
  created: string;
  updated: string;
  labels?: Record<string, string>;
};

/** The bootstrap address of a managed stream (`KubernetesStreamSchedulerAdapter#address`). */
export const streamAddress = (id: string, engine: 'kafka' | 'pulsar') =>
  engine === 'kafka'
    ? `st-${id.replace(/_/gu, '-')}.graal-run.svc:9092`
    : `pulsar://st-${id.replace(/_/gu, '-')}.graal-run.svc:6650`;

/** Image version by type, like `WorkspaceManager#createWorkspace` (RStudio: C13 image). */
export const WORKSPACE_VERSIONS: Record<string, string> = {
  jupyter: '3.1.1-release-1',
  vscode: '4.9.1-release-1',
  rstudio: '2025.09.0-release-1',
  grafana: '13.2.2',
  superset: '6.1.0',
  metabase: '0.63.18.2',
  zeppelin: '0.12.1',
};

function seedWorkspaces(): MockWorkspace[] {
  // `WorkspaceManager#createWorkspace`: `owner` = the id of the user who creates.
  const base = {
    owner: 'usr_camille',
    infrastructure_id: 'inf_graal_run',
    labels: {},
  };
  return [
    {
      ...base,
      id: 'wks-jupyter-conso',
      name: 'jupyter-conso',
      description: 'Exploration of the consumption series and temperatures.',
      version: WORKSPACE_VERSIONS['jupyter']!,
      type: 'jupyter',
      instance_type: 'Standard_General_D4_v1',
      status: 'running',
      created: at(-6 * DAY),
      updated: at(-DAY),
      labels: { project: 'conso-regionale' },
      project_id: MOCK_PROJECT_ID,
    },
    {
      ...base,
      id: 'wks-vscode-pipelines',
      name: 'vscode-pipelines',
      description: 'Editing of the project’s Python jobs and tests.',
      version: WORKSPACE_VERSIONS['vscode']!,
      type: 'vscode',
      instance_type: 'Standard_Development_D2_v1',
      status: 'stopped',
      created: at(-14 * DAY),
      updated: at(-3 * DAY),
    },
    {
      ...base,
      id: 'wks-jupyter-meteo',
      name: 'jupyter-meteo',
      description: 'Seasonal normals.',
      version: WORKSPACE_VERSIONS['jupyter']!,
      type: 'jupyter',
      instance_type: 'Standard_Development_D2_v1',
      owner: 'usr_claire',
      status: 'starting',
      created: at(-10 * 60_000),
      updated: at(-10 * 60_000),
    },
  ];
}

function seedEndpoints(): MockEndpoint[] {
  return [
    {
      id: 'ept_prevision_conso',
      project_id: MOCK_PROJECT_ID,
      name: 'prevision-conso',
      description: 'Next-day (D+1) consumption forecast per region (gradient boosting model).',
      version: '2',
      type: 'mlflow',
      model_id: MOCK_MODEL_ID,
      model_version: 'mv_conso_2',
      replicas: 1,
      instance_type: 'Standard_General_D4_v1',
      owner: 'usr_camille',
      infrastructure_id: 'inf_graal_run',
      status: 'running',
      created: at(-9 * DAY),
      updated: at(-2 * DAY),
      labels: { modelName: 'conso-regionale-gbm' },
    },
  ];
}

function seedStreams(): MockStream[] {
  return [
    {
      id: 'str_measures_desks',
      name: 'substation-measurements',
      description: 'Per-minute measurements from substations, pushed by edge devices.',
      type: 'managed',
      options: {
        type: 'kafka',
        broker_instance_type: 'Standard_Development_D2_v1',
        number_brokers: 1,
        conf: { 'log.retention.hours': '72' },
      },
      infrastructure_id: 'inf_graal_run',
      version: '4.3.1',
      status: 'running',
      public_url: streamAddress('str_measures_desks', 'kafka'),
      owner: 'usr_camille',
      identity_id: AGENT_IDENTITY_ID,
      created: at(-30 * DAY),
      updated: at(-5 * DAY),
      // Attached to the demo project (ADR 0096): the project overview shows it (2026-11-06).
      labels: { 'graal.systems/project': MOCK_PROJECT_ID },
    },
    {
      id: 'str_alerts_reseau',
      name: 'grid-alerts',
      description: 'Grid incident alerts, consumed by the reseau-incidents project.',
      type: 'external',
      version: 'unknown',
      owner: 'usr_camille',
      identity_id: AGENT_IDENTITY_ID,
      username: 'reseau-incidents',
      created: at(-12 * DAY),
      updated: at(-12 * DAY),
    },
  ];
}

type State = {
  workspaces: MockWorkspace[];
  endpoints: MockEndpoint[];
  streams: MockStream[];
  /** REAL creation instant of the session's workspaces: it is what makes them go `running`. */
  startedAt: Record<string, number>;
  uploads: { workspaceId: string; path: string; name: string }[];
  sequence: number;
};

const fresh = (): State => ({
  workspaces: seedWorkspaces(),
  endpoints: seedEndpoints(),
  streams: seedStreams(),
  startedAt: {},
  uploads: [],
  sequence: 0,
});

let state = fresh();

export function resetWorkloadsDb(): void {
  state = fresh();
}

const nextNumber = () => {
  state.sequence += 1;
  return String(state.sequence).padStart(3, '0');
};

const createdAt = () => new Date(NOW.getTime() + (state.sequence + 1) * 60_000).toISOString();

const slug = (value: string) =>
  value
    .trim()
    .toLowerCase()
    .replace(/[^a-z0-9]+/gu, '-')
    .replace(/^-+|-+$/gu, '');

function patched<T extends { id: string; updated: string }>(item: T, operations: PatchOperation[]): T {
  const next = structuredClone(item) as unknown as Record<string, unknown>;
  for (const operation of operations) if (operation.path !== '/id') applyPatch(next, operation);
  state.sequence += 1;
  next['updated'] = new Date(NOW.getTime() + state.sequence * 1000).toISOString();
  return next as unknown as T;
}

function replaceIn<T extends { id: string; updated: string }>(
  items: T[],
  id: string,
  operations: PatchOperation[],
): T | undefined {
  const index = items.findIndex((item) => item.id === id);
  if (index < 0) return undefined;
  const next = patched(items[index]!, operations);
  items[index] = next;
  return next;
}

/** Status at read time: a workspace created in the session goes `starting` → `running`. */
function withStatus(workspace: MockWorkspace): MockWorkspace {
  const started = state.startedAt[workspace.id];
  if (started === undefined || workspace.status !== 'starting') return workspace;
  return Date.now() - started >= WORKSPACE_START_MS ? { ...workspace, status: 'running' } : workspace;
}

/** A managed stream created in the session starts (`starting`) then runs, like a workspace. */
function withStreamStatus(stream: MockStream): MockStream {
  const started = state.startedAt[stream.id];
  if (started === undefined || stream.status !== 'starting') return stream;
  return Date.now() - started >= WORKSPACE_START_MS ? { ...stream, status: 'running' } : stream;
}

type MockMessage = {
  id?: string;
  partition: number;
  offset: number;
  timestamp: string;
  key?: string;
  value: string;
  value_truncated?: boolean;
  value_size: number;
};

const TOPICS: Record<'kafka' | 'pulsar', { name: string; partitions: number }[]> = {
  kafka: [
    { name: 'measurements.substations', partitions: 3 },
    { name: 'measurements.rejets', partitions: 1 },
  ],
  pulsar: [{ name: 'persistent://public/default/measurements', partitions: 1 }],
};

/** The messages of a topic: a JSON, a text, some HTML (displayed as text), a value cut at 4 KiB. */
function topicMessages(engine: 'kafka' | 'pulsar', partitions: number): MockMessage[] {
  const out: MockMessage[] = [];
  const samples = [
    JSON.stringify({ substation: 'PS-0042', voltage_kv: 20.4, ts: '2026-11-05T08:00:00Z', ok: true }),
    'manual reading: substation PS-0017, nothing to report',
    '<img src=x onerror="alert(1)"><b>not HTML</b>',
    JSON.stringify({ substation: 'PS-0108', voltage_kv: 19.8, alarms: ['overvoltage', 'temperature'] }),
    `{"charge":"${'x'.repeat(4096)}`,
  ];
  samples.forEach((value, index) => {
    const truncated = value.length >= 4096;
    out.push({
      ...(engine === 'pulsar' ? { id: `7:${index}:0` } : {}),
      partition: index % partitions,
      offset: Math.floor(index / partitions),
      timestamp: new Date(NOW.getTime() - (samples.length - index) * 60_000).toISOString(),
      ...(index % 2 === 0 ? { key: `PS-${String(index + 1).padStart(4, '0')}` } : {}),
      value: truncated ? value.slice(0, 4096) : value,
      ...(truncated ? { value_truncated: true } : {}),
      value_size: truncated ? 20_480 : value.length,
    });
  });
  return out;
}

export const workloadsDb = {
  // --- stream explorer (read-only) -------------------------------------------
  inspectStream: (engine: 'kafka' | 'pulsar', topic: string | undefined, limit: number) => {
    const topics = TOPICS[engine];
    if (!topic) return { engine, topics, elapsed_ms: 4 };
    const found = topics.find((candidate) => candidate.name === topic);
    if (!found) return undefined;
    const messages = topicMessages(engine, found.partitions);
    const partitions = Array.from({ length: found.partitions }, (_, partition) => {
      const mine = messages.filter((message) => message.partition === partition);
      return { partition, begin_offset: 0, end_offset: mine.length, messages: mine.length };
    });
    return {
      engine,
      topic,
      partitions,
      messages: messages.slice(0, limit),
      truncated: messages.length > limit,
      elapsed_ms: 4,
    };
  },
  // --- workspaces ------------------------------------------------------------
  workspaces: () => state.workspaces.map(withStatus),
  workspace: (id: string) => {
    const found = state.workspaces.find((workspace) => workspace.id === id);
    return found ? withStatus(found) : undefined;
  },
  createWorkspace(input: {
    name: string;
    type: string;
    description?: string;
    instance_type: string;
    infrastructure_id: string;
    owner: string;
    project_id?: string;
    labels?: Record<string, string>;
  }) {
    const created = createdAt();
    const workspace: MockWorkspace = {
      id: `wks-${slug(input.name)}-${nextNumber()}`,
      name: input.name,
      description: input.description ?? '',
      version: WORKSPACE_VERSIONS[input.type] ?? 'latest',
      type: input.type,
      instance_type: input.instance_type,
      owner: input.owner,
      infrastructure_id: input.infrastructure_id,
      ...(input.project_id ? { project_id: input.project_id } : {}),
      status: 'starting',
      created,
      updated: created,
      labels: input.labels ?? {},
    };
    state.workspaces.unshift(workspace);
    state.startedAt[workspace.id] = Date.now();
    return workspace;
  },
  patchWorkspace: (id: string, operations: PatchOperation[]) => {
    const next = replaceIn(state.workspaces, id, operations);
    return next ? withStatus(next) : undefined;
  },
  /**
   * `POST /workspaces/{id}/start|stop` (#55): the Deployment goes to 1 or 0 replica. Starting
   * goes back to `starting` (then `running` after `WORKSPACE_START_MS`, at read time); stopping makes
   * the workspace `stopped` at once.
   */
  setPower(id: string, up: boolean) {
    const index = state.workspaces.findIndex((workspace) => workspace.id === id);
    if (index < 0) return undefined;
    state.sequence += 1;
    const next = {
      ...state.workspaces[index]!,
      status: up ? 'starting' : 'stopped',
      updated: new Date(NOW.getTime() + state.sequence * 1000).toISOString(),
    };
    state.workspaces[index] = next;
    if (up) state.startedAt[id] = Date.now();
    else delete state.startedAt[id];
    return withStatus(next);
  },
  deleteWorkspace(id: string) {
    const before = state.workspaces.length;
    state.workspaces = state.workspaces.filter((workspace) => workspace.id !== id);
    return state.workspaces.length < before;
  },
  workspaceLogs(workspace: MockWorkspace) {
    const lines = [
      [0, 'INFO', 'scheduler', `Pod ${workspace.id} scheduled on ${workspace.infrastructure_id}.`],
      [2, 'INFO', 'kubelet', `Image ${workspace.type}:${workspace.version} present on the node.`],
      [6, 'INFO', workspace.type, 'Mounting the tenant bucket (s3fs): /home/graal/data.'],
      [9, 'INFO', workspace.type, 'Injected variables: AWS_ENDPOINT_URL, TRINO_URI, MLFLOW_TRACKING_URI.'],
    ] as const;
    const ready =
      workspace.status === 'running'
        ? [[12, 'INFO', 'apps-gateway', 'Route published behind the application gateway.'] as const]
        : [];
    const start = Date.parse(workspace.created);
    return [...lines, ...ready].map(([seconds, level, source, message]) => ({
      at: new Date(start + seconds * 1000).toISOString(),
      level,
      source,
      message,
    }));
  },
  /** `POST /workspaces/{id}/files`: the uploaded files (the contract cannot read them back). */
  uploads: () => state.uploads,
  recordUpload(workspaceId: string, path: string, names: string[]) {
    for (const name of names) state.uploads.push({ workspaceId, path, name });
  },

  // --- serving endpoints ------------------------------------------------------------
  endpoints: (projectId: string) => state.endpoints.filter((endpoint) => endpoint.project_id === projectId),
  endpoint: (projectId: string, id: string) =>
    state.endpoints.find((endpoint) => endpoint.project_id === projectId && endpoint.id === id),
  createEndpoint(
    projectId: string,
    input: {
      name: string;
      type: string;
      description?: string;
      model_id: string;
      model_version: string;
      replicas: number;
      instance_type: string;
      infrastructure_id: string;
      owner: string;
      labels?: Record<string, string>;
    },
  ) {
    const created = createdAt();
    const endpoint: MockEndpoint = {
      id: `ept_${slug(input.name).replace(/-/gu, '_')}_${nextNumber()}`,
      project_id: projectId,
      name: input.name,
      description: input.description ?? '',
      version: input.model_version,
      type: input.type,
      model_id: input.model_id,
      model_version: input.model_version,
      replicas: input.replicas,
      instance_type: input.instance_type,
      owner: input.owner,
      infrastructure_id: input.infrastructure_id,
      status: input.replicas === 0 ? 'stopped' : 'starting',
      created,
      updated: created,
      labels: input.labels ?? {},
    };
    state.endpoints.push(endpoint);
    return endpoint;
  },
  patchEndpoint(projectId: string, id: string, operations: PatchOperation[]) {
    if (!workloadsDb.endpoint(projectId, id)) return undefined;
    const patched = replaceIn(state.endpoints, id, operations);
    // `replicas` at 0 stops the endpoint, above that it (re)starts — the status follows, like the cluster.
    if (patched) patched.status = patched.replicas === 0 ? 'stopped' : 'running';
    return patched;
  },
  deleteEndpoint(projectId: string, id: string) {
    if (!workloadsDb.endpoint(projectId, id)) return false;
    state.endpoints = state.endpoints.filter((endpoint) => endpoint.id !== id);
    return true;
  },
  endpointLogs: (endpoint: MockEndpoint) =>
    [
      [
        0,
        'INFO',
        'fetch-model',
        `Model ${endpoint.model_id} version ${endpoint.model_version} downloaded from the registry.`,
      ],
      [3, 'INFO', 'server', `Loaded model 'model' successfully — ${endpoint.replicas} replica(s).`],
      [65, 'INFO', 'server', 'POST /invocations 200 — 12 ms.'],
    ].map(([seconds, level, source, message]) => ({
      at: new Date(Date.parse(endpoint.updated) + Number(seconds) * 1000).toISOString(),
      level: String(level),
      source: String(source),
      message: String(message),
    })),
  /**
   * `POST …/proxy/infer`: one forecast per input line, fake and deterministic computation (the
   * previous day's consumption corrected for temperature for a line of the demo model, otherwise
   * the average of the numeric values), so that the "Test" screen shows a response from the mock.
   */
  infer(body: unknown) {
    const record = (body ?? {}) as {
      inputs?: unknown;
      instances?: unknown;
      dataframe_records?: unknown;
      dataframe_split?: { columns?: unknown; data?: unknown };
    };
    const split = record.dataframe_split;
    const splitRows =
      split && Array.isArray(split.data) && Array.isArray(split.columns)
        ? split.data.map((row: unknown) =>
            Object.fromEntries(
              (split.columns as unknown[]).map((column, index) => [
                String(column),
                Array.isArray(row) ? row[index] : undefined,
              ]),
            ),
          )
        : undefined;
    const rows = [splitRows, record.dataframe_records, record.inputs, record.instances].find(
      (candidate): candidate is unknown[] => Array.isArray(candidate) && candidate.length > 0,
    );
    if (!rows) return undefined;
    const predictions = rows.map((row) => {
      const record = (row ?? {}) as Record<string, unknown>;
      // Demo model line: the previous day corrected for temperature (−1.2% per degree above 15 °C).
      if (typeof record['consommation_veille'] === 'number' && typeof record['temperature'] === 'number')
        return Math.round(record['consommation_veille'] * (1 + (15 - record['temperature']) * 0.012));
      const values = (Array.isArray(row) ? row : Object.values(record)).filter(
        (value): value is number => typeof value === 'number',
      );
      const mean = values.length ? values.reduce((sum, value) => sum + value, 0) / values.length : 0;
      return Math.round(mean * 100) / 100;
    });
    // The MLServer response on `/invocations` (MLflow shape): relayed as is by graal-api.
    return { predictions };
  },

  // --- streams -------------------------------------------------------------------------
  streams: () => state.streams.map(withStreamStatus),
  stream: (id: string) => {
    const found = state.streams.find((stream) => stream.id === id);
    return found ? withStreamStatus(found) : undefined;
  },
  createStream(
    input: Pick<
      MockStream,
      | 'name'
      | 'description'
      | 'type'
      | 'options'
      | 'infrastructure_id'
      | 'username'
      | 'owner'
      | 'identity_id'
      | 'labels'
    >,
  ) {
    const created = createdAt();
    const id = `str_${slug(input.name).replace(/-/gu, '_')}_${nextNumber()}`;
    const engine = input.options?.type;
    const stream: MockStream = {
      id,
      name: input.name,
      description: input.description ?? '',
      type: input.type,
      owner: input.owner,
      identity_id: input.identity_id,
      created,
      updated: created,
      labels: input.labels ?? {},
      ...(engine
        ? {
            options: input.options,
            infrastructure_id: input.infrastructure_id,
            version: engine === 'kafka' ? '4.3.1' : '4.0.14',
            status: 'starting',
            public_url: streamAddress(id, engine),
          }
        : { version: 'unknown', ...(input.username ? { username: input.username } : {}) }),
    };
    state.streams.push(stream);
    state.startedAt[id] = Date.now();
    return withStreamStatus(stream);
  },
  patchStream: (id: string, operations: PatchOperation[]) => replaceIn(state.streams, id, operations),
  deleteStream(id: string) {
    const before = state.streams.length;
    state.streams = state.streams.filter((stream) => stream.id !== id);
    return state.streams.length < before;
  },
};
