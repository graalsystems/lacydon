// SPDX-License-Identifier: Apache-2.0
/**
 * Fake `graal-api` + fake Keycloak, to exercise the MCP server.
 *
 * Why it exists: `graal-api` has **never started** and will not start before S2/S3
 * (constraint of the relaunch). So the tools cannot be validated against a real server.
 * This fake serves as a test bench, and it is written on two supports:
 * - the **shapes of the contract** (`backend/protocol/src/main/resources/merged.yaml`), not made-up
 *   shapes — vendor media types included;
 * - the console's **MSW mocks** (`web/apps/console/src/mocks/db.ts`), from which it takes the
 *   identifiers (`energie-demo`, `prj_conso`, `job_8f2c`…) and the "stateful" mechanics: a created
 *   run progresses `queued → running → succeeded` according to elapsed time, without a timer.
 *
 * It is **deliberately programmable** on the points that the console mocks do not model,
 * on which act 7 and the live suite depend:
 * - `disable(operationId)` → the operation answers `501 feature_disabled` (v1 scope);
 * - `respond(operationId, response)` → the operation returns exactly that response (a `400`
 *   UNAUTHORIZED, costs at €0…): this is how `test/live-strict.test.ts` replays the false
 *   greens found by the review of 2026-09-27;
 * - `revoke()` → the API answers `403` (act 7b: "and if I remove their role…");
 * - `breakKeycloak()` → the token endpoint refuses (missing token / wrong credentials);
 * - `setRunTimings()` and `simulateScheduler()` → a run that completes quickly, a cron schedule
 *   that fires: enough to exercise the live suite without waiting a minute of wall clock.
 *
 * ⚠️ A fake is not a proof: it says that the MCP server speaks correctly to the contract,
 * it says nothing about what the real backend will do.
 */

import { fakeAi, governAi, handleAi } from './fake-ai.ts';
import { DEVICES } from './fake-devices.ts';
import { CATALOG_PLANTED } from './fake-catalog.ts';
import { handleExtra, resetExtra, usageSeries, type ExtraContext } from './fake-extra.ts';
import { handleOrchestration, resetOrchestration } from './fake-orchestration.ts';

export type FakeRequest = {
  method: string;
  path: string;
  query: URLSearchParams;
  headers: Record<string, string>;
  body: unknown;
};

/** `body` as `Uint8Array`: a binary response (file download, code archive). */
export type FakeResponse = { status: number; headers: Record<string, string>; body: unknown };

const MEDIA = (resource: string) => ({ 'Content-Type': `application/vnd.graal.systems.v1.${resource}+json` });

const NOW = new Date('2026-09-24T14:32:00+02:00');
export const FAKE_TENANT = 'energie-demo';
export const FAKE_REALM = 'energie-demo';
export const FAKE_PROJECT = 'prj_conso';
export const FAKE_CLIENT_ID = 'agent-mcp';
export const FAKE_CLIENT_SECRET = 'not-a-real-test-secret';

type Job = {
  id: string;
  name: string;
  project_id: string;
  owner?: string;
  identity_id?: string;
  created?: string;
  updated?: string;
  options?: Record<string, unknown>;
  schedule?: Record<string, unknown>;
  libraries?: unknown[];
  secrets?: string[];
  labels?: Record<string, string>;
  /** The alerts (`Notifications`): the fake sets `id` and secret of new webhooks, like the backend. */
  notifications?: Record<string, Array<Record<string, unknown>>>;
};

type Run = {
  id: string;
  job_id: string;
  project_id: string;
  infrastructure_id?: string;
  /** Edge device of the run (ADR 0085), instead of the infrastructure. */
  device_id?: string;
  name?: string;
  status: string;
  initiator?: string;
  created: string;
  updated: string;
  parameters?: string[];
  /** Instance type chosen at launch (F4.2): returned as is, like the real `JobRun.instance_type`. */
  instance_type?: string;
  /** Free external reference set at launch (bounded to 256, returned as is). */
  external_ref?: string;
  /** Free properties; `failure` (#1048): the named reason of a failure, set by graal-api alone. */
  metadata?: Record<string, unknown>;
};

type State = {
  projects: Array<Record<string, unknown>>;
  jobs: Job[];
  runs: Run[];
  libraries: Array<Record<string, unknown>>;
  notifications: Array<Record<string, unknown>>;
  /** Reference data of instance types (Liquibase seed on the real backend) and tenant identities. */
  instanceTypes: Array<{
    id: string;
    cpus: number;
    memory: string;
    price_per_minute?: number;
    price_currency?: string;
  }>;
  identities: Array<Record<string, unknown>>;
  /** Infrastructures exposed to the tenant (workstream 12 delivered a global one). */
  infrastructures: Array<Record<string, unknown>>;
  /** Tree and contents of the buckets (`upload_bucket_file`, `delete_bucket_file`, `read_bucket_file`). */
  files: Record<string, Array<Record<string, unknown>>>;
  contents: Map<string, Uint8Array>;
  nextRun: number;
  /** Response forced per operation (`disable`, `respond`): it short-circuits the normal behavior. */
  faults: Map<string, FakeResponse>;
  /** Durations of a new run's progression: queued, then running, then succeeded. */
  queuedMs: number;
  runningMs: number;
  /** Simulates the scheduler: a cron schedule that has been set fires at the next read of the runs. */
  schedulerSimulated: boolean;
  /** Jobs whose cron schedule has not yet been fired by the fake scheduler. */
  pendingSchedules: Set<string>;
  /** `Idempotency-Key`s already served: key + job → run (the real backend keeps them 24 h). */
  idempotentRuns: Map<string, string>;
  /** The `traceparent`s received (one per request that carries one), to prove propagation. */
  traceparents: string[];
  revoked: boolean;
  /** Tokens already issued are no longer valid: the API answers 401 (expired token, revoked client). */
  tokensExpired: boolean;
  keycloakBroken: boolean;
  /** `user` claim set on issued tokens: the Application acts for that owner. */
  applicationUser: string | undefined;
};

/** A literal `#1284` would trigger the repository's "hard-coded color" rule (4 hexadecimal digits). */
const runName = (number: number) => `#${number}`;

/** Same thresholds as the console mocks: 3 s queued, 12 s running, then succeeded. */
const QUEUED_MS = 3_000;
const RUNNING_MS = 12_000;

function seed(): State {
  const iso = (offsetDays: number) => new Date(NOW.getTime() - offsetDays * 86_400_000).toISOString();
  return {
    projects: [
      {
        id: FAKE_PROJECT,
        name: 'conso-energie',
        description: 'Regional electricity consumption — éco2mix, temperatures, forecasts.',
        // `owner` is the INTERNAL identifier of a user: it is what notifications target.
        owner: 'usr_camille',
        created: iso(200),
        updated: iso(1),
      },
      { id: 'prj_meteo', name: 'meteo-ref', description: 'Weather reference data.', owner: 'usr_camille' },
    ],
    jobs: [
      {
        id: 'job_8f2c',
        name: 'conso-regionale-daily',
        project_id: FAKE_PROJECT,
        owner: 'Claude Code',
        created: iso(90),
        updated: iso(1),
        options: { type: 'spark', instance_type: 'standard-4' },
        // Full schedule, infrastructure included: it is the shape that `schedule_job` now sets,
        // and the one that lets us check the "nothing to change" case.
        schedule: { type: 'cron', cron_expression: '0 6 * * *', infrastructure_id: 'inf_k3d' },
        labels: { 'graal.systems/type': 'spark' },
      },
      {
        id: 'job_1a7e',
        name: 'eco2mix-ingest',
        project_id: FAKE_PROJECT,
        owner: 'Camille Martin',
        created: iso(120),
        updated: iso(1),
        options: { type: 'python', instance_type: 'standard-2', module: 'ingest.py' },
        labels: { 'graal.systems/type': 'python' },
      },
    ],
    runs: [
      {
        id: 'run_8f2c_1284',
        job_id: 'job_8f2c',
        project_id: FAKE_PROJECT,
        name: runName(1284),
        status: 'running',
        initiator: 'Claude Code',
        created: new Date(NOW.getTime() - 252_000).toISOString(),
        updated: new Date(NOW.getTime() - 1_000).toISOString(),
      },
      {
        id: 'run_1a7e_3310',
        job_id: 'job_1a7e',
        project_id: FAKE_PROJECT,
        name: runName(3310),
        status: 'succeeded',
        initiator: 'Camille Martin',
        created: new Date(NOW.getTime() - 540_000).toISOString(),
        updated: new Date(NOW.getTime() - 440_000).toISOString(),
      },
    ],
    libraries: [],
    notifications: [],
    // Deliberately out of order: `create_job` must choose the smallest one, not the first.
    instanceTypes: [
      // Without a price in the grid: graal-api omits price_per_minute (NON_EMPTY).
      { id: 'standard-4', cpus: 4, memory: '16G' },
      // 100 EUR/month ÷ 43,200 min, the per-minute price of the spending guardrail (tranibor-agents#104).
      { id: 'standard-2', cpus: 2, memory: '8G', price_per_minute: 0.0023148148, price_currency: 'EUR' },
    ],
    identities: [{ id: 'idn_conso', name: 'conso-energie', type: 'internal' }],
    infrastructures: [
      {
        id: 'inf_k3d',
        name: 'k3d (smoke)',
        type: 'kubernetes',
        mode: 'kubeconfig',
        location: 'Paris',
        allowed_instance_types: ['standard-2', 'standard-4'],
        // The contract stores the kubeconfig in `target`: no tool must return it.
        target: { type: 'kubernetes', kubeconfig: 'apiVersion: v1\nkind: Config # fake, for tests' },
      },
    ],
    files: seedFiles(),
    contents: new Map<string, Uint8Array>([
      ['/README.md', new TextEncoder().encode('# conso-energie\n\nRaw éco2mix data, by region.\n')],
      [
        '/raw/eco2mix-2026-09.csv',
        new TextEncoder().encode(
          'code_insee_region;date;consommation_mw;eolien\n11;2026-09-01;8123;ND\n24;2026-09-01;2210;412\n',
        ),
      ],
    ]),
    nextRun: 1285,
    faults: new Map<string, FakeResponse>(),
    queuedMs: QUEUED_MS,
    runningMs: RUNNING_MS,
    schedulerSimulated: false,
    pendingSchedules: new Set<string>(),
    idempotentRuns: new Map<string, string>(),
    traceparents: [],
    revoked: false,
    tokensExpired: false,
    keycloakBroken: false,
    applicationUser: undefined,
  };
}

let state = seed();

export const fake = {
  reset: () => {
    state = seed();
    resetExtra();
    resetOrchestration();
    fakeAi.reset();
  },
  /** Disables an operation: it will answer 501 `feature_disabled`, as the v1 scope does. */
  disable: (operationId: string) => state.faults.set(operationId, featureDisabled(operationId)),
  /** Gives the operation back its normal behavior (cancels `disable` as well as `respond`). */
  enable: (operationId: string) => state.faults.delete(operationId),
  /** Forces the response of an operation — a refusal, or a success with no business meaning. */
  respond: (operationId: string, response: FakeResponse) => state.faults.set(operationId, response),
  /** Speeds up the life of a new run (default: 3 s queued, 12 s running). */
  setRunTimings: (queuedMs: number, runningMs: number) => {
    state.queuedMs = queuedMs;
    state.runningMs = runningMs;
  },
  /** Has cron schedules fired by a fake scheduler (disabled by default). */
  simulateScheduler: (enabled = true) => {
    state.schedulerSimulated = enabled;
  },
  /** Act 7b: the agent's role is removed, the API answers 403. */
  revoke: () => {
    state.revoked = true;
  },
  restore: () => {
    state.revoked = false;
  },
  /** Cached tokens expire: the API answers 401, the MCP server must request a new one. */
  expireTokens: (expired = true) => {
    state.tokensExpired = expired;
  },
  breakKeycloak: (broken = true) => {
    state.keycloakBroken = broken;
  },
  /** Has Application tokens issued "on behalf of" this user (`user` claim). */
  actAsUser: (userId: string | undefined) => {
    state.applicationUser = userId;
  },
  notifications: () => state.notifications,
  /** A tenant without an identity: `create_job` must say so, not make up an identifier. */
  clearIdentities: () => {
    state.identities = [];
  },
  /** A platform without infrastructure: `run_job` must say so, not launch into the void. */
  clearInfrastructures: () => {
    state.infrastructures = [];
  },
  libraries: () => state.libraries,
  jobs: () => state.jobs,
  runs: () => state.runs,
  traceparents: () => state.traceparents,
};

// --- tokens ----------------------------------------------------------------

function base64url(value: object): string {
  return Buffer.from(JSON.stringify(value)).toString('base64url');
}

/**
 * Unsigned token: the MCP server only reads `iss` (realm), `azp` and `user` (owner).
 * `user` reproduces the claim carried by a graal Application created by `POST /applications`
 * (measured on 2026-09-25: `user` = internal identifier of its owner).
 */
export function fakeToken(issuer: string, realm: string, clientId: string, user?: string): string {
  const header = base64url({ alg: 'none', typ: 'JWT' });
  const payload = base64url({
    iss: `${issuer}/realms/${realm}`,
    azp: clientId,
    exp: Math.floor(Date.now() / 1000) + 300,
    realm_access: { roles: ['agent'] },
    ...(user ? { user } : {}),
  });
  return `${header}.${payload}.test-signature`;
}

/**
 * Rule of the `graal-api` resolver (`TenantBasedReactiveAuthenticationManagerResolver`):
 * `azp == graal-ui` ⇒ USER token (the backend knows the owner); otherwise MACHINE
 * token, which must name `owner` on what it creates — including an Application that still
 * carries the `user` claim (R2.1, review of 2026-09-28: it no longer inherits from its creator).
 */
export function bearerUser(headers: Record<string, string>): string | undefined {
  const token = /^Bearer (.+)$/.exec(headers['authorization'] ?? '')?.[1];
  const payload = token?.split('.')[1];
  if (!payload) return undefined;
  try {
    const claims = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8')) as {
      azp?: string;
    };
    if (claims.azp === 'graal-ui') return 'usr_ui';
  } catch {
    /* unreadable token: treated as machine */
  }
  return undefined;
}

export function handleToken(issuer: string, realm: string, body: URLSearchParams): FakeResponse {
  if (state.keycloakBroken) {
    return {
      status: 503,
      headers: { 'Content-Type': 'application/json' },
      body: { error: 'temporarily_unavailable' },
    };
  }
  if (realm !== FAKE_REALM) {
    return {
      status: 404,
      headers: { 'Content-Type': 'application/json' },
      body: { error: 'Realm does not exist' },
    };
  }
  if (body.get('grant_type') !== 'client_credentials') {
    return {
      status: 400,
      headers: { 'Content-Type': 'application/json' },
      body: { error: 'unsupported_grant_type' },
    };
  }
  if (body.get('client_id') !== FAKE_CLIENT_ID || body.get('client_secret') !== FAKE_CLIENT_SECRET) {
    return {
      status: 401,
      headers: { 'Content-Type': 'application/json' },
      body: { error: 'invalid_client', error_description: 'Invalid client or Invalid client credentials' },
    };
  }
  return {
    status: 200,
    headers: { 'Content-Type': 'application/json' },
    body: {
      access_token: fakeToken(issuer, realm, FAKE_CLIENT_ID, state.applicationUser),
      expires_in: 300,
      token_type: 'Bearer',
    },
  };
}

// --- API -------------------------------------------------------------------

export const error = (status: number, code: string, message: string, hint?: string): FakeResponse => ({
  status,
  headers: MEDIA('error'),
  body: { code, message, ...(hint ? { hint } : {}) },
});

export const featureDisabled = (operationId: string) =>
  error(
    501,
    'feature_disabled',
    `Operation ${operationId} is disabled on this installation (v1 scope).`,
    'The contract remains stable: 501, never 404.',
  );

/**
 * The scope of a `GET /costs` or `GET /usages`, read like the backend does (`CostHandler`,
 * `UsageHandler`): absent `for` = `tenant`; an unknown dimension (a project identifier passed
 * as is, for example) → 400 `WRONG_TYPE_PARAMETER`; a dimension without its identifier → 400
 * `MISSING_PARAMETER`.
 */
export function costScope(
  query: URLSearchParams,
  dimensions: readonly string[],
): { dimension: string; id: string | undefined } | FakeResponse {
  const dimension = query.get('for') ?? 'tenant';
  if (!dimensions.includes(dimension)) {
    return error(
      400,
      'WRONG_TYPE_PARAMETER',
      `Parameter for is expected to be one of ${dimensions.join(', ')}, got value: ${dimension}`,
    );
  }
  if (dimension === 'tenant') return { dimension, id: undefined };
  // `jobrun` requires `job` AND `jobrun`, `workflowrun` requires `workflow` AND `workflowrun`.
  const required = { jobrun: ['job', 'jobrun'], workflowrun: ['workflow', 'workflowrun'] }[dimension] ?? [
    dimension,
  ];
  const missing = required.find((name) => !query.get(name));
  if (missing) return error(400, 'MISSING_PARAMETER', `Parameter ${missing} is mandatory`);
  return { dimension, id: query.get(dimension) ?? undefined };
}

/** Response forced on an operation by `disable` or `respond`. */
const fault = (operationId: string): FakeResponse =>
  state.faults.get(operationId) ?? featureDisabled(operationId);

export function page<T>(all: T[], pageNumber: number, size: number) {
  const start = pageNumber * size;
  const content = all.slice(start, start + size);
  const pages = Math.max(1, Math.ceil(all.length / size));
  return {
    content,
    number: pageNumber,
    size,
    total: all.length,
    pages,
    first: pageNumber === 0,
    last: pageNumber >= pages - 1,
  };
}

function advance(run: Run): Run {
  if (run.status !== 'queued' && run.status !== 'running') return run;
  if (Date.parse(run.created) < NOW.getTime()) return run;
  const elapsed = Date.now() - Date.parse(run.created);
  const status =
    elapsed < state.queuedMs
      ? 'queued'
      : elapsed < state.queuedMs + state.runningMs
        ? 'running'
        : 'succeeded';
  return { ...run, status, updated: new Date().toISOString() };
}

const LOG_LINES = Array.from({ length: 40 }, (_, index) => ({
  at: new Date(NOW.getTime() - (40 - index) * 1_000).toISOString(),
  message:
    index === 17
      ? 'WARN  column `eolien`: 3 `ND` values converted to null'
      : `INFO  step ${index + 1}/40 — daily aggregation`,
  source: 'driver',
  level: index === 17 ? 'WARN' : 'INFO',
}));

/** Contract operation served by a `/jobs/{jobId}…` route (for forced responses). */
function jobOperation(method: string, segments: string[]): string | undefined {
  if (segments.length === 2) {
    return { GET: 'findJobByJobId', DELETE: 'deleteJobById', PATCH: 'updateJob' }[method];
  }
  if (segments[2] !== 'runs') return undefined;
  if (segments.length === 3) return { GET: 'findRunsByJobId', POST: 'createRunForJob' }[method];
  if (segments.length === 4 && method === 'GET') return 'findRunByJobIdAndRunId';
  if (segments[4] === 'logs' && segments[5] === 'stream' && method === 'GET') return 'streamLogs';
  if (segments[4] === 'logs' && method === 'GET') return 'getLogs';
  return undefined;
}

/** Simulated output of a bash job: each `echo "…"` writes its text, the rest is traced as is. */
function scriptOutput(job: Job, run: Run): typeof LOG_LINES {
  const script = job.options?.['lines'];
  if (!Array.isArray(script)) return [];
  return script.map((line) => ({
    at: run.updated,
    message: String(/^echo\s+"(.*)"$/.exec(String(line))?.[1] ?? line),
    source: 'driver',
    level: 'INFO',
  }));
}

export const CATALOG = {
  bronze: {
    eco2mix: {
      conso_regionale: ['code_insee_region', 'date', 'consommation_mw', 'eolien'],
      temperature: ['code_insee_region', 'date', 'temperature_c'],
    },
  },
  gold: {
    previsions: { conso_temp_daily: ['code_insee_region', 'date', 'consommation_mw', 'temperature_c'] },
  },
} as const;

/**
 * A catalog entry as the real backend returns it: an opaque `id`, a `technical_name`
 * (the fake's key) and a displayed `name` that DIFFERS from it — otherwise a tool that passes the
 * displayed name would pass against the fake and fail against the real one.
 */
function catalogEntry(key: string): { id: string; technical_name: string; name: string } {
  return { id: `id-${key}`, technical_name: key, name: key.charAt(0).toUpperCase() + key.slice(1) };
}

/** Resolves a catalog URL segment by `id` or `technical_name`, like `find*ByIdOrName`. */
function resolveCatalogKey(keys: string[], segment: string | undefined): string | undefined {
  if (!segment) return undefined;
  const wanted = decodeURIComponent(segment);
  return keys.find((key) => key === wanted || catalogEntry(key).id === wanted);
}

export const BUCKETS = [
  { id: 'bkt_conso', name: 'conso-energie', created: NOW.toISOString() },
  { id: 'bkt_libs', name: 'libraries', created: NOW.toISOString() },
];

/** Bucket tree (common to all the fake's buckets): mutable, reset to new by `reset`. */
function seedFiles(): Record<string, Array<Record<string, unknown>>> {
  return {
    '/': [
      { directory: true, path: '/raw', name: 'raw' },
      {
        directory: false,
        path: '/README.md',
        name: 'README.md',
        metadata: { size: '412', content_type: 'text/markdown' },
      },
    ],
    '/raw': [
      {
        directory: false,
        path: '/raw/eco2mix-2026-09.csv',
        name: 'eco2mix-2026-09.csv',
        metadata: { size: '9218764', content_type: 'text/csv' },
      },
    ],
  };
}

/** What the `fake-extra.ts` routes read and write of the main state. */
function extraContext(): ExtraContext {
  return {
    fault: (operationId) => (state.faults.has(operationId) ? fault(operationId) : undefined),
    projects: state.projects,
    jobs: state.jobs,
    runs: state.runs,
    advance,
    notifications: state.notifications,
    instanceTypes: state.instanceTypes,
    infrastructures: state.infrastructures,
    libraries: state.libraries,
    files: state.files,
    contents: state.contents,
    now: NOW,
  };
}

/**
 * Single entry point of the fake `graal-api`. A pure function with regard to the network: it serves
 * both the MSW handlers of the tests and the real HTTP server of `serve-fake-api.ts`.
 */
export function handleApi(request: FakeRequest): FakeResponse {
  const { method, path, query } = request;
  const inboundTrace = request.headers['traceparent'];
  if (inboundTrace) state.traceparents.push(inboundTrace);

  if (!request.headers['x-tenant']) return error(400, 'missing_tenant', 'X-Tenant header missing.');
  if (request.headers['x-tenant'] !== FAKE_TENANT) {
    return error(
      403,
      'forbidden_tenant',
      `The token is not valid for tenant ${request.headers['x-tenant']}.`,
    );
  }
  if (!/^Bearer .+/.test(request.headers['authorization'] ?? '')) {
    return error(401, 'unauthorized', 'Token missing.');
  }
  if (state.tokensExpired) return error(401, 'unauthorized', 'Token expired.');
  if (state.revoked) {
    return error(403, 'forbidden', 'The agent’s role was removed on this project.', 'Governance: act 7b.');
  }

  // Agent governance (ADR 0080 §6), like `AgentPolicyWebFilter`: before any route.
  const governance = governAi(request);
  if (governance) return governance;
  // LLM gateway, RAG, assistants, drift, agents (ADR 0080, `fake-ai.ts`).
  const aiRoute = handleAi(request);
  if (aiRoute) return aiRoute;

  const segments = path.split('/').filter(Boolean);

  // The orchestration routes (`fake-orchestration.ts`, 2026-10-10), then those of ADR 0022
  // (`fake-extra.ts`), go first.
  const orchestration = handleOrchestration(request, extraContext());
  if (orchestration) return orchestration;
  const extra = handleExtra(request, extraContext());
  if (extra) return extra;

  // GET /projects
  if (method === 'GET' && path === '/projects') {
    if (state.faults.has('findProjects')) return fault('findProjects');
    return { status: 200, headers: MEDIA('project'), body: state.projects };
  }

  // GET /projects/{id} — the owner is the recipient of the "Agent" notifications.
  if (method === 'GET' && segments[0] === 'projects' && segments.length === 2) {
    if (state.faults.has('findProjectById')) return fault('findProjectById');
    const project = state.projects.find((item) => item['id'] === decodeURIComponent(segments[1] ?? ''));
    if (!project) return error(404, 'PROJECT_NOT_FOUND', `Project ${segments[1]} unknown.`);
    return { status: 200, headers: MEDIA('project'), body: project };
  }

  // POST /projects/{id}/imports/oozie (ADR 0105, H5): the translator is on the graal-api side, the fake returns a report.
  if (
    method === 'POST' &&
    segments[0] === 'projects' &&
    segments[2] === 'imports' &&
    segments[3] === 'oozie'
  ) {
    const body = (request.body ?? {}) as {
      workflow_xml?: string;
      coordinator_xml?: string;
      infrastructure_id?: string;
      dry_run?: boolean;
      name_prefix?: string;
    };
    if (!String(body.workflow_xml ?? '').includes('<workflow-app')) {
      return error(400, 'INVALID_DEFINITION', 'workflow_xml: <workflow-app> root element expected');
    }
    const dryRun = body.dry_run !== false;
    // Like graal-api (2026-11-05): an applied coordinator becomes a cron, which names its infrastructure.
    if (!dryRun && body.coordinator_xml && !body.infrastructure_id) {
      return error(400, 'MISSING_PARAMETER', 'infrastructure_id');
    }
    const name = body.name_prefix ?? 'sales-daily';
    return {
      status: dryRun ? 200 : 201,
      headers: MEDIA('oozieimport'),
      body: {
        dry_run: dryRun,
        workflow: { name, type: 'workflow', ...(dryRun ? {} : { id: 'wf_oozie', created: true }) },
        jobs: [
          {
            name: `${name}-agregat`,
            type: 'spark',
            node: 'agregat',
            ...(dryRun ? {} : { id: 'job_oz1', created: true }),
          },
        ],
        untranslated: [{ node: 'cleanup', type: 'pig', reason: 'Pig: no Pig in graal' }],
        unresolved: [],
        missing: [],
        actions: 2,
        translated_actions: 1,
      },
    };
  }

  // Reference data that `create_job` reads when the caller specifies nothing.
  if (method === 'GET' && path === '/instance-types') {
    if (state.faults.has('findInstanceTypes')) return fault('findInstanceTypes');
    return { status: 200, headers: MEDIA('instance-type'), body: state.instanceTypes };
  }
  if (method === 'GET' && path === '/identities') {
    if (state.faults.has('findIdentities')) return fault('findIdentities');
    return { status: 200, headers: MEDIA('identity'), body: state.identities };
  }
  if (method === 'GET' && path === '/infrastructures') {
    if (state.faults.has('findInfrastructures')) return fault('findInfrastructures');
    return { status: 200, headers: MEDIA('infrastructure'), body: state.infrastructures };
  }

  // Usage series of a workspace and of an endpoint (ADR 0053); run, job and project: `fake-extra.ts`.
  if (method === 'GET' && /^\/(projects\/[^/]+\/endpoints\/[^/]+|workspaces\/[^/]+)\/metrics$/u.test(path)) {
    if (state.faults.has('metrics')) return fault('metrics');
    return usageSeries({ method, path, query, headers: {}, body: undefined });
  }

  // GET /search?q= — ADR 0043: the real graal-api filters by permission; the fake searches its projects and
  // jobs (name or description, case ignored) and returns contract `Result`s. An empty `q`: 400.
  if (method === 'GET' && path === '/search') {
    if (state.faults.has('search')) return fault('search');
    const q = (query.get('q') ?? '').trim().toLowerCase();
    if (!q)
      return {
        status: 400,
        headers: MEDIA('error'),
        body: { code: 'MISSING_PARAMETER', message: 'Parameter q is mandatory' },
      };
    const matches = (name: unknown, description: unknown) =>
      `${String(name ?? '')} ${String(description ?? '')}`.toLowerCase().includes(q);
    const results = [
      ...state.projects
        .filter((project) => matches(project['name'], project['description']))
        .map((project) => ({
          type: 'project',
          result: { id: project['id'], name: project['name'], description: project['description'] },
        })),
      ...state.jobs
        .filter((job) => matches(job.name, undefined))
        .map((job) => ({
          type: 'job',
          result: { id: job.id, name: job.name, project_id: job.project_id },
        })),
    ];
    return { status: 200, headers: MEDIA('result'), body: results };
  }

  // GET /jobs  |  POST/GET /projects/{id}/jobs
  const pageNumber = Number(query.get('page') ?? 0);
  const size = Number(query.get('size') ?? 200);
  const typeFilter = query.get('type');

  if (method === 'GET' && path === '/jobs') {
    if (state.faults.has('findJobs')) return fault('findJobs');
    const all = state.jobs.filter((job) => !typeFilter || job.options?.['type'] === typeFilter);
    return { status: 200, headers: MEDIA('job'), body: page(all, pageNumber, size) };
  }

  if (segments[0] === 'projects' && segments[1] && segments[2] === 'jobs' && segments.length === 3) {
    const projectId = decodeURIComponent(segments[1]);
    const project = state.projects.find((item) => item['id'] === projectId);
    if (!project) return error(404, 'project_not_found', `Project ${projectId} unknown.`);

    if (method === 'GET') {
      if (state.faults.has('findJobsByProjectId')) return fault('findJobsByProjectId');
      const all = state.jobs.filter(
        (job) => job.project_id === projectId && (!typeFilter || job.options?.['type'] === typeFilter),
      );
      return { status: 200, headers: MEDIA('job'), body: page(all, pageNumber, size) };
    }

    if (method === 'POST') {
      if (state.faults.has('createJobForProject')) return fault('createJobForProject');
      const input = (request.body ?? {}) as Partial<Job>;
      if (!input.name) return error(400, 'bad_request', '`name` is required.');
      // The three refusals below are those of the real graal-api, measured on 2026-09-25, in its order.
      if (!input.options?.['instance_type']) {
        return error(400, 'MISSING_PARAMETER', 'Parameter instanceType is mandatory');
      }
      const user = bearerUser(request.headers);
      if (!user && !input.owner) return error(400, 'MISSING_OWNER', 'No owner defined for resource');
      // NOT NULL column bound without bindNull: the backend answers 500, not 400. Reproduced as is.
      if (!input.identity_id) return error(500, 'UNKNOWN', 'Unknown error');
      const now = new Date().toISOString();
      const job: Job = {
        id: `job_${Math.random().toString(36).slice(2, 6)}`,
        name: input.name,
        project_id: projectId,
        // The real backend ignores `owner` for a user (and even leaves it null: JobManager:463).
        // The fake keeps the user, which makes the difference between modes observable.
        owner: user ?? input.owner,
        identity_id: input.identity_id,
        created: now,
        updated: now,
        // Every new job carries `{type: "once"}` on the real backend: schedule_job will do a `replace`.
        schedule: { type: 'once' },
        ...(input.options ? { options: input.options } : {}),
        ...(input.libraries ? { libraries: input.libraries } : {}),
        ...(input.secrets ? { secrets: input.secrets } : {}),
        ...(input.labels ? { labels: input.labels } : {}),
      };
      state.jobs.push(job);
      return { status: 200, headers: MEDIA('job'), body: job };
    }
  }

  // /jobs/{jobId}...
  if (segments[0] === 'jobs' && segments[1]) {
    const jobId = decodeURIComponent(segments[1]);
    // A forced response applies BEFORE the existence check, as on the real backend: the scope answers
    // 501 there whatever the identifier, and `GET /jobs/{unknown}/runs` returned
    // 400 JOB_NOT_FOUND there (measured on 2026-09-25).
    const operation = jobOperation(method, segments);
    if (operation && state.faults.has(operation)) return fault(operation);
    const job = state.jobs.find((item) => item.id === jobId);
    if (!job) return error(404, 'job_not_found', `Job ${jobId} unknown.`);

    if (segments.length === 2 && method === 'GET') {
      return { status: 200, headers: MEDIA('job'), body: job };
    }

    // No MCP tool deletes: this route serves the cleanup of the live suite (raw call).
    if (segments.length === 2 && method === 'DELETE') {
      state.jobs = state.jobs.filter((item) => item.id !== jobId);
      state.runs = state.runs.filter((run) => run.job_id !== jobId);
      state.pendingSchedules.delete(jobId);
      return { status: 204, headers: {}, body: undefined };
    }

    if (segments.length === 2 && method === 'PATCH') {
      const patch = request.body;
      if (!Array.isArray(patch)) return error(400, 'bad_request', 'The body must be a JSON Patch array.');
      // The webhooks without id BEFORE writing: returned as they are, they stay without a secret (like the backend).
      const legacy = Object.values(job.notifications ?? {})
        .flat()
        .filter((item) => item['type'] === 'webhook' && !item['id'])
        .map(webhookFingerprint);
      for (const operation of patch as Array<{ op: string; path: string; value?: unknown }>) {
        if (!/^\/(schedule|description|labels|notifications$)/.test(operation.path)) {
          return error(400, 'bad_request', `Patch path refused: ${operation.path}`);
        }
        // An `ai` notification has never been implemented: 501, like `NotificationSecrets` (2026-10-19).
        if (
          operation.path === '/notifications' &&
          JSON.stringify(operation.value ?? null).includes('"type":"ai"')
        ) {
          return error(
            501,
            'feature_disabled',
            'The "notifications.ai" feature is not enabled on this installation.',
          );
        }
        if (operation.op === 'remove') delete (job as Record<string, unknown>)[operation.path.slice(1)];
        else if (operation.path === '/schedule') job.schedule = operation.value as Record<string, unknown>;
        else if (operation.path.startsWith('/schedule/')) {
          job.schedule = { ...(job.schedule ?? {}), [operation.path.slice(10)]: operation.value };
        } else (job as Record<string, unknown>)[operation.path.slice(1)] = operation.value;
      }
      job.updated = new Date().toISOString();
      if (state.schedulerSimulated && job.schedule?.['type'] === 'cron') state.pendingSchedules.add(job.id);
      return { status: 200, headers: MEDIA('job'), body: revealNotificationSecrets(job, legacy) };
    }

    if (segments[2] === 'runs' && segments.length === 3) {
      if (method === 'GET') {
        // The fake scheduler has no clock: a cron schedule that has been set fires at the next read of
        // the job's runs. It proves that the live suite KNOWS how to observe a
        // trigger, not that the real scheduler will produce one.
        if (state.pendingSchedules.delete(jobId)) {
          const now = new Date().toISOString();
          state.runs.unshift({
            id: `run_${Math.random().toString(36).slice(2, 10)}`,
            job_id: jobId,
            project_id: job.project_id,
            name: runName(state.nextRun),
            status: 'queued',
            initiator: 'scheduler',
            ...(typeof job.schedule?.['infrastructure_id'] === 'string'
              ? { infrastructure_id: job.schedule['infrastructure_id'] }
              : {}),
            created: now,
            updated: now,
          });
          state.nextRun += 1;
        }
        const wanted = request.query.get('external_ref');
        const runs = state.runs
          .filter((run) => run.job_id === jobId)
          .filter((run) => wanted === null || run.external_ref === wanted)
          .map(advance)
          .sort((a, b) => b.created.localeCompare(a.created));
        return { status: 200, headers: MEDIA('jobrun'), body: runs };
      }
      if (method === 'POST') {
        const input = (request.body ?? {}) as {
          parameters?: string[];
          initiator?: string;
          owner?: string;
          infrastructure_id?: string;
          device_id?: string;
          name?: string;
          instance_type?: string;
          external_ref?: string;
        };
        // `name` bound without `bindNull` on the backend side: absent ⇒ 500, not 400 (measured on 2026-09-26).
        if (!input.name) return error(500, 'UNKNOWN', 'Unknown error');
        // Same rule as for a job: a machine token must say under which owner it launches.
        if (!bearerUser(request.headers) && !input.owner) {
          return error(400, 'MISSING_OWNER', 'No owner defined for resource');
        }
        // Measured on 2026-09-25: without infrastructure, the backend throws a bare RuntimeException and
        // answers 500 "Unknown error" ("Need at least an infrastructure or a device" in the log).
        // A device (ADR 0085) replaces the infrastructure; if unknown, the backend answers 400
        // `DEVICE_NOT_FOUND` (`JobManager.deviceReadyForRun`).
        if (input.device_id && !input.infrastructure_id) {
          if (!DEVICES.some((device) => device.id === input.device_id)) {
            return error(400, 'DEVICE_NOT_FOUND', `Device id ${input.device_id} doesn't exist`);
          }
        } else if (!input.infrastructure_id) return error(500, 'UNKNOWN', 'Unknown error');
        if (input.external_ref !== undefined && input.external_ref.length > 256) {
          return error(400, 'EXTERNAL_REF_INVALID', 'external_ref: 256 characters at most');
        }
        // Idempotency: same key + same job = the run already launched, returned with `Idempotent-Replayed`.
        const idemKey = request.headers['idempotency-key'];
        const idemSlot = idemKey ? `${jobId}\u0000${idemKey}` : undefined;
        const served = idemSlot ? state.idempotentRuns.get(idemSlot) : undefined;
        const servedRun = served ? state.runs.find((candidate) => candidate.id === served) : undefined;
        if (servedRun) {
          return {
            status: 200,
            headers: { ...MEDIA('jobrun'), 'Idempotent-Replayed': 'true' },
            body: servedRun,
          };
        }
        const now = new Date().toISOString();
        const run: Run = {
          id: `run_${Math.random().toString(36).slice(2, 10)}`,
          job_id: jobId,
          project_id: job.project_id,
          name: input.name,
          ...(input.external_ref ? { external_ref: input.external_ref } : {}),
          status: 'queued',
          initiator: input.initiator ?? 'agent-mcp',
          ...(input.infrastructure_id ? { infrastructure_id: input.infrastructure_id } : {}),
          ...(input.device_id && !input.infrastructure_id ? { device_id: input.device_id } : {}),
          created: now,
          updated: now,
          ...(input.parameters ? { parameters: input.parameters } : {}),
          ...(input.instance_type ? { instance_type: input.instance_type } : {}),
        };
        state.nextRun += 1;
        state.runs.unshift(run);
        if (idemSlot) state.idempotentRuns.set(idemSlot, run.id);
        return { status: 200, headers: MEDIA('jobrun'), body: run };
      }
    }

    if (segments[2] === 'runs' && segments[3]) {
      const runId = decodeURIComponent(segments[3]);
      const found = state.runs.find((run) => run.id === runId);
      if (!found) return error(404, 'run_not_found', `Run ${runId} unknown.`);
      const run = advance(found);

      if (segments.length === 4 && method === 'GET') {
        return { status: 200, headers: MEDIA('jobrun'), body: run };
      }

      // Live log (SSE): `status`, a `log` batch (id = cursor), `end` if the run is finished. The
      // fake backend closes after the available lines: the caller reopens with Last-Event-ID.
      if (segments[4] === 'logs' && segments[5] === 'stream' && method === 'GET') {
        const cursor = Number(request.headers['last-event-id'] ?? query.get('cursor') ?? 0);
        const lines = run.status === 'succeeded' ? [...LOG_LINES, ...scriptOutput(job, run)] : LOG_LINES;
        const available = run.status === 'queued' ? 0 : run.status === 'running' ? 13 : lines.length;
        const from = Number.isFinite(cursor) ? cursor : 0;
        const entries = lines.slice(from, available);
        const terminal = !['queued', 'running'].includes(run.status);
        const frames = [
          ': connected\n\n',
          `event: status\ndata: ${JSON.stringify({ status: run.status, terminal })}\n\n`,
        ];
        if (entries.length > 0)
          frames.push(`id: ${Math.max(from, available)}\nevent: log\ndata: ${JSON.stringify(entries)}\n\n`);
        if (terminal) frames.push(`event: end\ndata: ${JSON.stringify({ status: run.status })}\n\n`);
        return {
          status: 200,
          headers: { 'Content-Type': 'text/event-stream' },
          body: new TextEncoder().encode(frames.join('')),
        };
      }

      if (segments[4] === 'logs' && method === 'GET') {
        const cursor = Number(query.get('cursor') ?? 0);
        // A successful bash run also returns the output of its script (`echo "x"` → `x`): that is what the
        // live suite checks on the real backend, the marker it had its job write.
        const lines = run.status === 'succeeded' ? [...LOG_LINES, ...scriptOutput(job, run)] : LOG_LINES;
        const available = run.status === 'queued' ? 0 : run.status === 'running' ? 13 : lines.length;
        const entries = lines.slice(Number.isFinite(cursor) ? cursor : 0, available);
        return {
          status: 200,
          headers: { ...MEDIA('log'), 'X-Cursor': String(Math.max(cursor, available)) },
          body: entries,
        };
      }
    }
  }

  // Catalog: layers > databases > tables > fields. Like the real backend
  // (`R2Dbc*RepositoryAdapterImpl.find*ByIdOrName`), a level is designated by its `id` or its
  // `technical_name`, NEVER by its displayed `name`: `GET /layers/Raw/databases` returns 404 when the
  // layer is called "Raw" and has "raw" as `technical_name` (measured on 2026-09-28).
  if (segments[0] === 'layers') {
    if (state.faults.has('findLayers')) return fault('findLayers');
    const layerName = resolveCatalogKey(Object.keys(CATALOG), segments[1]);
    const layer = layerName ? (CATALOG as Record<string, unknown>)[layerName] : undefined;
    if (segments[1] && !layer) return error(404, 'LAYER_NOT_FOUND', 'Layer not found');

    if (!segments[1] && method === 'GET') {
      return {
        status: 200,
        headers: MEDIA('layer'),
        body: Object.keys(CATALOG).map((name) => ({ ...catalogEntry(name), description: `Layer ${name}` })),
      };
    }
    const databases = layer as Record<string, Record<string, readonly string[]>>;
    if (segments[2] === 'databases' && segments.length === 3 && method === 'GET') {
      return {
        status: 200,
        headers: MEDIA('database'),
        body: Object.keys(databases).map((name) => ({ ...catalogEntry(name), layer_name: layerName })),
      };
    }
    const databaseName = resolveCatalogKey(Object.keys(databases), segments[3]);
    const tables = databaseName ? databases[databaseName] : undefined;
    if (segments[3] && !tables) return error(404, 'DATABASE_NOT_FOUND', 'Database not found');
    if (segments[4] === 'tables' && segments.length === 5 && method === 'GET') {
      return {
        status: 200,
        headers: MEDIA('table'),
        body: Object.keys(tables ?? {}).map((name) => ({
          ...catalogEntry(name),
          // A location with credentials (`fake-catalog.ts`): `list_catalog` must mask it.
          ...(layerName === 'gold'
            ? { uri: `s3://agent-gold:${CATALOG_PLANTED.uriSecret}@minio.internal:9000/gold/${name}` }
            : {}),
          database_name: databaseName,
          layer_name: layerName,
        })),
      };
    }
    // A table, its columns and its governance: `fake-catalog.ts` (served before this block).
  }

  // Buckets and files
  if (segments[0] === 'buckets' && segments.length === 1 && method === 'GET') {
    if (state.faults.has('findBuckets')) return fault('findBuckets');
    return { status: 200, headers: MEDIA('bucket'), body: BUCKETS };
  }
  if (segments[0] === 'buckets' && segments[2] === 'data' && method === 'GET') {
    if (state.faults.has('getDataFiles')) return fault('getDataFiles');
    const bucketId = decodeURIComponent(segments[1] ?? '');
    if (!BUCKETS.some((bucket) => bucket.id === bucketId)) {
      return error(404, 'bucket_not_found', `Bucket ${bucketId} unknown.`);
    }
    const wanted = query.get('path');
    if (wanted === null) return error(400, 'bad_request', 'The `path` parameter is required.');
    const files = state.files[wanted];
    if (!files) return error(404, 'file_not_found', `Path ${wanted} unknown.`);
    return { status: 200, headers: MEDIA('file'), body: files };
  }

  // Costs
  if (method === 'GET' && path === '/costs') {
    if (state.faults.has('getCosts')) return fault('getCosts');
    // `for` names the DIMENSION and the identifier follows in its own parameter, like
    // `CostHandler.findCosts`: `for=<project-id>` is a 400 there (the bug fixed on 2026-10-10).
    const scope = costScope(query, ['tenant', 'project', 'job', 'jobrun', 'workflow', 'workflowrun']);
    if ('status' in scope) return scope;
    if (scope.dimension === 'project') {
      return {
        status: 200,
        headers: MEDIA('costs'),
        body: {
          amount: scope.id === 'prj_conso' ? 412.2 : 0,
          currency: 'EUR',
          type: null,
          period: [new Date(NOW.getTime() - 30 * 86_400_000).toISOString(), NOW.toISOString()],
          cumulative: [0, 412.2],
          by_type: scope.id === 'prj_conso' ? { INSTANCE: 400.2, EGRESS: 12 } : {},
        },
      };
    }
    return {
      status: 200,
      headers: MEDIA('costs'),
      body: {
        // The shape of the REAL graal-api (measured on 2026-09-28): `amount` + `currency`, not the
        // `total: number` of merged.yaml.
        amount: 1284.5,
        currency: 'EUR',
        type: null,
        period: [new Date(NOW.getTime() - 30 * 86_400_000).toISOString(), NOW.toISOString()],
        cumulative: [0, 412.2, 830.1, 1284.5],
        by_type: { spark: 812.3, python: 401.7, bash: 70.5 },
      },
    };
  }

  // Libraries (code upload)
  if (path === '/libraries' && method === 'POST') {
    if (state.faults.has('uploadLibrary')) return fault('uploadLibrary');
    const uploads = (request.body ?? []) as Array<{ filename: string; size: number }>;
    if (uploads.length === 0) return error(400, 'bad_request', 'No file received.');
    const blobs = uploads.map((upload) => ({
      key: `lib_${Math.random().toString(36).slice(2, 10)}`,
      filename: upload.filename,
      size: String(upload.size),
      content_type: 'application/octet-stream',
      last_modified: new Date().toISOString(),
    }));
    state.libraries.push(...blobs);
    return { status: 201, headers: MEDIA('blobmetadata'), body: blobs };
  }

  // Notifications (the console's "Agents" feed)
  if (path === '/notifications' && method === 'POST') {
    if (state.faults.has('sendNotification')) return fault('sendNotification');
    const input = (request.body ?? {}) as { to?: unknown; vars?: unknown };
    // `vars` is an object (decision 4 of S3): the real backend answers 400 to a string. `to` is
    // a user's identifier; without it, the notification would go to nobody.
    if (typeof input.to !== 'string' || !input.to) return error(400, 'bad_request', '`to` is required.');
    if (input.vars !== undefined && (typeof input.vars !== 'object' || input.vars === null)) {
      return error(400, 'bad_request', '`vars` must be an object.');
    }
    state.notifications.push({ received_at: new Date().toISOString(), ...(request.body as object) });
    // The contract says 201; the real graal-api answers 200 (measured). Both are a success.
    return { status: 200, headers: {}, body: undefined };
  }

  return error(404, 'not_found', `${method} ${path} is not served by the fake graal-api.`);
}

/**
 * Like the backend (`NotificationSecrets`, 2026-10-19): a webhook without `id` receives one and a
 * secret, returned in THIS response only; the stored job never has a secret (the one sent by the
 * client is erased). FAKE secret, deterministic for the tests.
 */
function webhookFingerprint(item: Record<string, unknown>): string {
  return `${String(item['url'] ?? '')} ${String(item['method'] ?? 'POST').toUpperCase()}`;
}

function revealNotificationSecrets(job: Job, legacy: string[] = []): Job {
  const remaining = [...legacy];
  const created = new Map<string, string>();
  for (const list of Object.values(job.notifications ?? {})) {
    for (const notification of list) {
      delete notification['secret'];
      if (notification['type'] === 'webhook' && !notification['id']) {
        const index = remaining.indexOf(webhookFingerprint(notification));
        if (index >= 0) {
          remaining.splice(index, 1);
          continue;
        }
        const id = `ntf_${created.size + 1}_${Math.random().toString(36).slice(2, 8)}`;
        notification['id'] = id;
        created.set(id, `${'f'.repeat(56)}${String(created.size).padStart(8, '0')}`);
      }
    }
  }
  const copy = structuredClone(job);
  for (const list of Object.values(copy.notifications ?? {})) {
    for (const notification of list) {
      const secret = created.get(String(notification['id'] ?? ''));
      if (secret) notification['secret'] = secret;
    }
  }
  return copy;
}
