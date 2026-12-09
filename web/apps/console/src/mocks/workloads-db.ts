// SPDX-License-Identifier: Apache-2.0
/**
 * État MSW des charges interactives et de service du lot **L5** : espaces de travail (Jupyter,
 * VS Code, RStudio), endpoints de serving (sous un projet) et streams.
 *
 * Formes du CONTRAT, validées par `handlers.contract.test.ts`. Un espace de travail créé pendant la
 * session démarre (`starting`) puis devient `running` après `WORKSPACE_START_MS`, calculé sur
 * l'horloge du navigateur à la lecture, sans minuterie : un test rejoue la même séquence.
 */
import { MOCK_MODEL_ID } from './ml-db';
import { NOW } from '@/features/design-lab/fixtures';
import { AGENT_IDENTITY_ID, applyPatch, MOCK_PROJECT_ID } from './db';

const DAY = 86_400_000;
const at = (offsetMs: number) => new Date(NOW.getTime() + offsetMs).toISOString();
type PatchOperation = { op: string; path: string; value?: unknown };

/** Domaine factice des URL publiques (`.test` est réservé, RFC 2606). */
const APPS_DOMAIN = 'apps.graal.test';

/**
 * `SharedPublicUrlsUtils#getUrlFromInfrastructureWithPrefix` : `<id>.<tenant>.<infrastructure>.<domaine>`,
 * servi par la passerelle d'applications (`apps-gateway`, revue C13) qui authentifie avant d'ouvrir.
 */
export const publicUrl = (id: string, tenant: string, infrastructure: string) =>
  `https://${id}.${tenant}.${infrastructure}.${APPS_DOMAIN}`;

/** Démarrage à froid d'un espace de travail (« un démarrage à froid coûte 40 s » en vrai ; 5 s ici). */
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
  /** Projet de rattachement (#55), facultatif : absent du JSON pour un espace libre (`NON_EMPTY`). */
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
  /** Une version du registre (F7.4, ADR 0063) : `model_id` + `model_version`, servie à `replicas`. */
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
 * Un stream (contrat du 2026-10-19) : géré (`options` Kafka ou Pulsar, `infrastructure_id`, `version`,
 * `status`, `public_url` = l'adresse d'amorçage du Service dans `graal-run`) ou externe.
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

/** L'adresse d'amorçage d'un flux géré (`KubernetesStreamSchedulerAdapter#address`). */
export const streamAddress = (id: string, engine: 'kafka' | 'pulsar') =>
  engine === 'kafka'
    ? `st-${id.replace(/_/gu, '-')}.graal-run.svc:9092`
    : `pulsar://st-${id.replace(/_/gu, '-')}.graal-run.svc:6650`;

/** Version de l'image par type, comme `WorkspaceManager#createWorkspace` (RStudio : image de C13). */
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
  // `WorkspaceManager#createWorkspace` : `owner` = l'identifiant de l'utilisateur qui crée.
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
      description: 'Exploration des séries de consommation et des températures.',
      version: WORKSPACE_VERSIONS['jupyter']!,
      type: 'jupyter',
      instance_type: 'Standard_General_D4_v1',
      status: 'running',
      created: at(-6 * DAY),
      updated: at(-DAY),
      labels: { projet: 'conso-regionale' },
      project_id: MOCK_PROJECT_ID,
    },
    {
      ...base,
      id: 'wks-vscode-pipelines',
      name: 'vscode-pipelines',
      description: 'Édition des jobs Python et des tests du projet.',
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
      description: 'Normales saisonnières.',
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
      description: 'Prévision de consommation à J+1 par région (modèle gradient boosting).',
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
      labels: { modele: 'conso-regionale-gbm' },
    },
  ];
}

function seedStreams(): MockStream[] {
  return [
    {
      id: 'str_mesures_postes',
      name: 'mesures-postes-sources',
      description: 'Mesures à la minute des postes sources, poussées par les appareils en périphérie.',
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
      public_url: streamAddress('str_mesures_postes', 'kafka'),
      owner: 'usr_camille',
      identity_id: AGENT_IDENTITY_ID,
      created: at(-30 * DAY),
      updated: at(-5 * DAY),
      // Rattaché au projet de la démo (ADR 0096) : la vue d'ensemble du projet le montre (2026-11-06).
      labels: { 'graal.systems/project': MOCK_PROJECT_ID },
    },
    {
      id: 'str_alertes_reseau',
      name: 'alertes-reseau',
      description: 'Alertes d’incident du réseau, consommées par le projet reseau-incidents.',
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
  /** Instant RÉEL de création des espaces de la session : c'est lui qui fait passer à `running`. */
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

/** Statut à la lecture : un espace créé dans la session passe `starting` → `running`. */
function withStatus(workspace: MockWorkspace): MockWorkspace {
  const started = state.startedAt[workspace.id];
  if (started === undefined || workspace.status !== 'starting') return workspace;
  return Date.now() - started >= WORKSPACE_START_MS ? { ...workspace, status: 'running' } : workspace;
}

/** Un flux géré créé dans la session démarre (`starting`) puis tourne, comme un espace de travail. */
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
    { name: 'mesures.postes', partitions: 3 },
    { name: 'mesures.rejets', partitions: 1 },
  ],
  pulsar: [{ name: 'persistent://public/default/mesures', partitions: 1 }],
};

/** Les messages d'un sujet : un JSON, un texte, du HTML (affiché comme texte), une valeur coupée à 4 Kio. */
function topicMessages(engine: 'kafka' | 'pulsar', partitions: number): MockMessage[] {
  const out: MockMessage[] = [];
  const samples = [
    JSON.stringify({ poste: 'PS-0042', tension_kv: 20.4, ts: '2026-11-05T08:00:00Z', ok: true }),
    'relevé manuel : poste PS-0017, RAS',
    '<img src=x onerror="alert(1)"><b>pas du HTML</b>',
    JSON.stringify({ poste: 'PS-0108', tension_kv: 19.8, alarmes: ['surtension', 'température'] }),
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
  // --- explorateur de flux (lecture seule) -------------------------------------------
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
  // --- espaces de travail ------------------------------------------------------------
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
   * `POST /workspaces/{id}/start|stop` (#55) : le Deployment passe à 1 ou 0 réplique. Démarrer
   * repart `starting` (puis `running` après `WORKSPACE_START_MS`, à la lecture) ; arrêter rend
   * l'espace `stopped` aussitôt.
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
      [0, 'INFO', 'scheduler', `Pod ${workspace.id} planifié sur ${workspace.infrastructure_id}.`],
      [2, 'INFO', 'kubelet', `Image ${workspace.type}:${workspace.version} présente sur le nœud.`],
      [6, 'INFO', workspace.type, 'Montage du bucket du tenant (s3fs) : /home/graal/donnees.'],
      [9, 'INFO', workspace.type, 'Variables injectées : AWS_ENDPOINT_URL, TRINO_URI, MLFLOW_TRACKING_URI.'],
    ] as const;
    const ready =
      workspace.status === 'running'
        ? [[12, 'INFO', 'apps-gateway', 'Route publiée derrière la passerelle d’applications.'] as const]
        : [];
    const start = Date.parse(workspace.created);
    return [...lines, ...ready].map(([seconds, level, source, message]) => ({
      at: new Date(start + seconds * 1000).toISOString(),
      level,
      source,
      message,
    }));
  },
  /** `POST /workspaces/{id}/files` : les fichiers déposés (le contrat ne sait pas les relire). */
  uploads: () => state.uploads,
  recordUpload(workspaceId: string, path: string, names: string[]) {
    for (const name of names) state.uploads.push({ workspaceId, path, name });
  },

  // --- endpoints de serving ------------------------------------------------------------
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
    // `replicas` à 0 arrête l'endpoint, au-delà il (re)démarre — le statut suit, comme le cluster.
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
        `Modèle ${endpoint.model_id} version ${endpoint.model_version} téléchargé depuis le registre.`,
      ],
      [3, 'INFO', 'server', `Loaded model 'model' successfully — ${endpoint.replicas} réplique(s).`],
      [65, 'INFO', 'server', 'POST /invocations 200 — 12 ms.'],
    ].map(([seconds, level, source, message]) => ({
      at: new Date(Date.parse(endpoint.updated) + Number(seconds) * 1000).toISOString(),
      level: String(level),
      source: String(source),
      message: String(message),
    })),
  /**
   * `POST …/proxy/infer` : une prévision par ligne d'entrée, calcul factice et déterministe (la
   * consommation de la veille corrigée de la température pour une ligne du modèle de la démo, sinon
   * la moyenne des valeurs numériques), pour que l'écran « Tester » montre une réponse du mock.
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
      // Ligne du modèle de la démo : la veille corrigée de la température (−1,2 % par degré au-dessus de 15 °C).
      if (typeof record['consommation_veille'] === 'number' && typeof record['temperature'] === 'number')
        return Math.round(record['consommation_veille'] * (1 + (15 - record['temperature']) * 0.012));
      const values = (Array.isArray(row) ? row : Object.values(record)).filter(
        (value): value is number => typeof value === 'number',
      );
      const mean = values.length ? values.reduce((sum, value) => sum + value, 0) / values.length : 0;
      return Math.round(mean * 100) / 100;
    });
    // La réponse de MLServer sur `/invocations` (forme MLflow) : relayée telle quelle par graal-api.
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
