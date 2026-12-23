// SPDX-License-Identifier: Apache-2.0
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { PresentedToken, TokenProvider, type TokenSource } from '../src/auth/token.ts';
import { MEDIA } from '../src/api/media.ts';
import { loadConfig, type ServerConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';
import { LIVE_TOOLS } from './live-tools.ts';

/**
 * **Live** suite: the 12 original tools (ADR 0012 minus `search`, removed by ADR 0026; `live-tools.ts`) against
 * the REAL `graal-api` and the REAL Keycloak. The tools added by ADR 0022 are only exercised against the fake
 * (`test/tools-more.test.ts`): it is written in the README, § What is not verified.
 *
 * Skipped without `GRAAL_MCP_LIVE=1`. It simulates nothing: `client_credentials` token issued by
 * Keycloak, requests on `GRAAL_API_URL`, real writes (a bash job is created, launched,
 * scheduled, then deleted at the end by a `DELETE` outside the tools — the MCP server has none).
 * **It writes: do not run it against a shared stack without its owner's agreement.**
 *
 * It is STRICT (review of 2026-09-27, C15, finding CW-09). Until 27/09, it counted as
 * green `search` → 501, `list_bucket_files` → 400, `get_costs` → €0, `upload_code` → 400/500,
 * `run_job` → 500 and a `schedule_job` without effect. From now on:
 * - any unexpected tool error makes the test fail, whatever its code (501 included);
 * - each tool must return a **business result**: the project is visible, the run goes to success, its log
 *   carries the script output, the schedule TRIGGERS a run, the costs are non-zero, at least one bucket has
 *   content;
 * - a refusal is only allowed where it is the expected result (unknown identifier), and with the
 *   exact code of the contract (404, not 400);
 * - at the end, each of the 12 tools must have at least one green test, and the cleanup must have
 *   succeeded: otherwise the suite fails.
 *
 * That the suite really does fail is proven by `test/live-strict.test.ts`, which runs it against the
 * fake `graal-api` made faulty (a 501, a 400, €0, a silent schedule…).
 *
 * Variables:
 * - `GRAAL_API_URL` (default `http://localhost:8080/api/v1`), `GRAAL_KEYCLOAK_URL` (`http://localhost:8089`);
 * - `GRAAL_MCP_TENANT` (`graal-admin`), `GRAAL_MCP_REALM` (`admin`), `GRAAL_MCP_CLIENT_ID` (`graal-seed`),
 *   `GRAAL_MCP_CLIENT_SECRET` (**mandatory**, never in git: `GRAAL_SEED_CLIENT_SECRET` of `dev/.env`);
 * - `GRAAL_MCP_LIVE_PROJECT_ID` (**mandatory**): a project created by a **user** (a machine
 *   token cannot create one: `MISSING_OWNER`). Without it, the suite refuses to start — a
 *   skipped write is not a green write;
 * - `GRAAL_MCP_LIVE_USER` / `GRAAL_MCP_LIVE_PASSWORD` (optional): a realm user, to
 *   replay in "presented token" mode and read `GET /notifications` under their identity;
 * - `GRAAL_MCP_LIVE_KEEP=1`: do not delete what the suite created (the job then keeps a
 *   daily schedule);
 * - `GRAAL_MCP_LIVE_RUN_TIMEOUT_S` (300): maximum wait for a run to succeed;
 * - `GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S`: maximum wait for the run triggered by the schedule
 *   (default: until the scheduled time, between 90 and 150 s, plus 120 s);
 * - `GRAAL_MCP_LIVE_POLL_MS` (5000): interval between two reads.
 */
const LIVE = process.env['GRAAL_MCP_LIVE'] === '1';
const env = process.env;
const API = (env['GRAAL_API_URL'] ?? 'http://localhost:8080/api/v1').replace(/\/+$/, '');
const KEYCLOAK = (env['GRAAL_KEYCLOAK_URL'] ?? 'http://localhost:8089').replace(/\/+$/, '');
const TENANT = env['GRAAL_MCP_TENANT'] ?? 'graal-admin';
const REALM = env['GRAAL_MCP_REALM'] ?? 'admin';
const PROJECT = env['GRAAL_MCP_LIVE_PROJECT_ID'] ?? '';
const LIVE_USER = env['GRAAL_MCP_LIVE_USER'];
const LIVE_PASSWORD = env['GRAAL_MCP_LIVE_PASSWORD'];

/** Positive number read from the environment, otherwise the default value. */
const positive = (name: string, fallback: number) => {
  const value = Number(env[name] ?? fallback);
  return Number.isFinite(value) && value > 0 ? value : fallback;
};
const RUN_TIMEOUT_MS = positive('GRAAL_MCP_LIVE_RUN_TIMEOUT_S', 300) * 1000;
const SCHEDULE_TIMEOUT_MS = env['GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S']
  ? positive('GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S', 270) * 1000
  : undefined;
const POLL_MS = positive('GRAAL_MCP_LIVE_POLL_MS', 5000);
/** Vitest margin beyond the waits above. */
const MARGIN_MS = 30_000;

/** Terminal statuses of a run: `complete` on the real backend (EventWatcher), `succeeded` in the mocks. */
const RUN_SUCCESS = new Set(['complete', 'completed', 'succeeded', 'success']);
const RUN_FAILURE = new Set(['failed', 'error', 'cancelled', 'canceled', 'killed', 'aborted']);

type Outcome = { tool: string; mode: string; detail: string };
const outcomes: Outcome[] = [];
/** A tool is only recorded "green" AFTER all its assertions: never on a tolerated refusal. */
const green = (tool: string, mode: string, detail = '') => outcomes.push({ tool, mode, detail });

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- tool payloads: free-form JSON, read in the assertions
type Payload = any;
type Result = { payload: Payload; isError: boolean };
type Session = {
  call: (name: string, args?: Record<string, unknown>) => Promise<Result>;
  close: () => Promise<void>;
};

async function open(config: ServerConfig, tokens: TokenSource): Promise<Session> {
  const server = openSession(config, tokens, TENANT);
  const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
  const client = new Client({ name: 'suite-live', version: '0.0.0' });
  await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
  return {
    async call(name, args = {}) {
      const result = await client.callTool({ name, arguments: args });
      const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
      return { payload: text ? JSON.parse(text) : undefined, isError: result.isError === true };
    },
    async close() {
      await client.close();
      await server.close();
    },
  };
}

/**
 * A call that MUST succeed. Any tool error makes the test fail, with what is needed to
 * understand it without rerunning: HTTP code, `kind`, `code` and message of the contract.
 */
function ok(tool: string, result: Result): Payload {
  if (result.isError) {
    const p = result.payload ?? {};
    throw new Error(
      `${tool}: unexpected error — HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''}: ${p.message ?? JSON.stringify(p)}`,
    );
  }
  return result.payload;
}

/** An EXPECTED refusal: tool error, and HTTP code exactly among `statuses`. */
function refused(tool: string, result: Result, statuses: number[]): Payload {
  if (!result.isError) throw new Error(`${tool}: a refusal was expected, the tool succeeded.`);
  const p = result.payload ?? {};
  if (!statuses.includes(p.status)) {
    throw new Error(
      `${tool}: refusal expected with HTTP ${statuses.join(' or ')}, got HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''}: ${p.message ?? ''}`,
    );
  }
  return p;
}

/**
 * KNOWN gaps between the code returned and the contract, declared as debt rather than left silently
 * red (R2.5b, 2026-09-29). Each one is shown in the final table and carried by an
 * `it.todo` that names the expected fix.
 */
type Debt = { tool: string; contract: number[]; got: string; ref: string };
const debts: Debt[] = [];

/**
 * An expected refusal whose HTTP code may deviate from the contract in a KNOWN way: the contract
 * code passes; the debt code (exact status AND `code`) passes too, but is recorded as debt;
 * any other result fails. The day the debt is fixed, the test stays green and the debt line
 * disappears from the table: that is the signal to remove the debt and its `it.todo`.
 */
function refusedOrDebt(
  tool: string,
  result: Result,
  contract: number[],
  debt: { status: number; code: string; ref: string },
): Payload {
  if (!result.isError) throw new Error(`${tool}: a refusal was expected, the tool succeeded.`);
  const p = result.payload ?? {};
  if (contract.includes(p.status)) return p;
  if (p.status === debt.status && p.code === debt.code) {
    debts.push({ tool, contract, got: `${p.status} ${p.code}`, ref: debt.ref });
    return p;
  }
  throw new Error(
    `${tool}: refusal expected with HTTP ${contract.join(' or ')} (or the known debt ${debt.status} ${debt.code}), ` +
      `got HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''}: ${p.message ?? ''}`,
  );
}

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

/** Rereads until `done` returns a value, or fails at the deadline saying what was seen. */
async function poll<T>(
  what: string,
  deadline: number,
  read: () => Promise<{ done: T | undefined; seen: string }>,
): Promise<T> {
  let seen = '(nothing read)';
  for (;;) {
    const step = await read();
    seen = step.seen;
    if (step.done !== undefined) return step.done;
    if (Date.now() >= deadline) throw new Error(`${what}: deadline exceeded — last read: ${seen}`);
    await sleep(POLL_MS);
  }
}

/**
 * Schedule that fires once a day, at the next full minute more than 90 s away
 * (UTC): far enough for the PATCH to be taken into account, close enough to be waited for.
 * Daily rather than "every minute": if the cleanup fails, the job does not run wild.
 */
function nextDailyCron(now = new Date()): { expression: string; fireAt: Date } {
  const fireAt = new Date(now.getTime() + 90_000);
  fireAt.setUTCSeconds(0, 0);
  fireAt.setUTCMinutes(fireAt.getUTCMinutes() + 1);
  return { expression: `${fireAt.getUTCMinutes()} ${fireAt.getUTCHours()} * * *`, fireAt };
}

/** Raw API call, outside the MCP server: independent verification and cleanup. */
async function raw(
  token: string,
  method: string,
  path: string,
  accept: string,
  body?: unknown,
  contentType?: string,
) {
  const response = await fetch(`${API}${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${token}`,
      'X-Tenant': TENANT,
      Accept: accept,
      ...(contentType ? { 'Content-Type': contentType } : {}),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  const text = await response.text();
  let payload: unknown = text;
  try {
    payload = text ? JSON.parse(text) : undefined;
  } catch {
    /* non-JSON body: returned as is */
  }
  return { status: response.status, payload };
}

async function userToken(): Promise<string> {
  const response = await fetch(`${KEYCLOAK}/realms/${REALM}/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'password',
      client_id: 'graal-ui',
      username: LIVE_USER ?? '',
      password: LIVE_PASSWORD ?? '',
    }),
  });
  if (!response.ok) throw new Error(`user token refused (HTTP ${response.status})`);
  return ((await response.json()) as { access_token: string }).access_token;
}

describe.skipIf(!LIVE)('the 12 original tools against the real graal-api', () => {
  let config: ServerConfig;
  let tokens: TokenProvider;
  let app: Session;
  const created: { jobs: string[] } = { jobs: [] };
  /** What the tests pass on to one another, in file order. */
  const state: { projectName?: string; jobId?: string; runId?: string; marker: string } = {
    marker: `suite-live-${Date.now()}`,
  };
  const need = <T>(value: T | undefined, what: string): T => {
    if (value === undefined) throw new Error(`missing prerequisite: ${what} (a previous test failed)`);
    return value;
  };

  beforeAll(async () => {
    const missing = ['GRAAL_MCP_CLIENT_SECRET', 'GRAAL_MCP_LIVE_PROJECT_ID'].filter((name) => !env[name]);
    if (missing.length > 0) {
      throw new Error(
        `${missing.join(' and ')} missing: GRAAL_MCP_CLIENT_SECRET = GRAAL_SEED_CLIENT_SECRET from dev/.env, ` +
          'GRAAL_MCP_LIVE_PROJECT_ID = a project created by a user. The suite skips no write.',
      );
    }
    config = loadConfig({
      GRAAL_API_URL: API,
      GRAAL_KEYCLOAK_URL: KEYCLOAK,
      GRAAL_MCP_TENANT: TENANT,
      GRAAL_MCP_REALM: REALM,
      GRAAL_MCP_CLIENT_ID: env['GRAAL_MCP_CLIENT_ID'] ?? 'graal-seed',
      GRAAL_MCP_CLIENT_SECRET: env['GRAAL_MCP_CLIENT_SECRET'],
      ...(env['GRAAL_MCP_IDENTITY_ID'] ? { GRAAL_MCP_IDENTITY_ID: env['GRAAL_MCP_IDENTITY_ID'] } : {}),
      ...(env['GRAAL_MCP_NOTIFY_TO'] ? { GRAAL_MCP_NOTIFY_TO: env['GRAAL_MCP_NOTIFY_TO'] } : {}),
    } as NodeJS.ProcessEnv);
    tokens = new TokenProvider(config);
    app = await open(config, tokens);
  });

  afterAll(async () => {
    await app?.close();
    const cleanup: string[] = [];
    if (config && env['GRAAL_MCP_LIVE_KEEP'] !== '1') {
      const token = await tokens.accessToken(config.tenants.get(TENANT)!);
      // Sweep by NAME, not only by remembered identifier: a test that fails after the
      // creation (measured on 2026-09-25: a `live-suite-user-…` stayed in the database) must
      // not leave a row behind it. `DELETE` is deliberately outside the MCP server, which has
      // no deletion tool.
      const ids = new Set(created.jobs);
      const { payload } = await raw(token, 'GET', `/projects/${PROJECT}/jobs?page=0&size=200`, MEDIA.job);
      const listed = (payload as { content?: Array<{ id?: string; name?: string }> }).content ?? [];
      for (const job of listed) {
        if (job.id && job.name?.startsWith('suite-live-')) ids.add(job.id);
      }
      for (const jobId of ids) {
        const { status } = await raw(token, 'DELETE', `/jobs/${jobId}`, MEDIA.error);
        if (status >= 300) cleanup.push(`${jobId} → HTTP ${status}`);
      }
    }

    const names = [...LIVE_TOOLS];
    const passes = new Set(outcomes.map((outcome) => outcome.tool));
    const missingTools = names.filter((name) => !passes.has(name));
    const width = Math.max(18, ...outcomes.map((o) => o.tool.length));
    const lines = outcomes.map((o) => `  ${o.tool.padEnd(width)}  ${o.mode.padEnd(16)}  green  ${o.detail}`);
    process.stdout.write(
      `\nlive suite — ${API} (tenant ${TENANT})\n${lines.join('\n')}\n` +
        `  ${names.length - missingTools.length}/${names.length} tools green with a business result` +
        `${missingTools.length ? ` — missing: ${missingTools.join(', ')}` : ''}\n` +
        (debts.length
          ? `  declared debts (deviation from the contract, known):\n${debts
              .map((d) => `    ${d.tool}: contract ${d.contract.join('/')}, got ${d.got} — ${d.ref}`)
              .join('\n')}\n`
          : '') +
        '\n',
    );

    // Two end conditions, which make the suite fail even if each test taken on its own passed.
    if (cleanup.length > 0) throw new Error(`incomplete cleanup: ${cleanup.join(' ; ')}`);
    if (missingTools.length > 0) {
      throw new Error(
        `tools without a green business result: ${missingTools.join(', ')} (${names.length}/${names.length} required)`,
      );
    }
  });

  it('the suite covers the 12 original tools (ADR 0026: search removed)', () => {
    expect(LIVE_TOOLS).toHaveLength(12);
    expect(LIVE_TOOLS as readonly string[]).not.toContain('search');
  });

  // --- reading: what the tenant contains --------------------------------------------------------

  it('list_projects → the project of the suite is visible', async () => {
    // Measured trap: `set -a; . dev/.env` exports GRAAL_MCP_TENANT/REALM/CLIENT_ID of another
    // tenant, and the suite reads them — override explicitly to target graal-admin.
    const payload = ok('list_projects', await app.call('list_projects'));
    expect(payload.tenant).toBe(TENANT);
    const project = (payload.projects as Array<{ id?: string; name?: string }>).find((p) => p.id === PROJECT);
    expect(project, `project ${PROJECT} must appear in list_projects`).toBeTruthy();
    state.projectName = project?.name ?? PROJECT;
    green('list_projects', 'Application', `${payload.total} project(s), including ${state.projectName}`);
  });

  it('list_jobs (whole tenant, paginated) → a readable page', async () => {
    const payload = ok('list_jobs', await app.call('list_jobs', { page: 0, size: 5 }));
    expect(typeof payload.total).toBe('number');
    expect(Array.isArray(payload.jobs)).toBe(true);
    expect(payload.jobs.length).toBeLessThanOrEqual(5);
    green('list_jobs', 'Application', `${payload.total} job(s), page ${payload.page}/${payload.pages}`);
  });

  it('list_catalog → at least one layer, and its databases can be read', async () => {
    const layers = ok('list_catalog', await app.call('list_catalog'));
    expect(layers.level).toBe('layers');
    expect(layers.total, 'empty catalog: no layer').toBeGreaterThan(0);
    // The `id`, not the displayed `name`: measured on 2026-09-28, `GET /layers/Raw/databases` → 404
    // (the "Raw" layer has "raw" as technical_name).
    const first = (layers.layers as Array<{ id?: string; name?: string }>)[0];
    const layer = first?.id;
    expect(layer, `layer ${JSON.stringify(first)} has no id`).toBeTruthy();
    const databases = ok('list_catalog', await app.call('list_catalog', { layer }));
    expect(databases.level).toBe('databases');
    green(
      'list_catalog',
      'Application',
      `${layers.total} layer(s); ${first?.name ?? layer} → ${databases.total} database(s)`,
    );
  });

  it('list_bucket_files → each bucket can be read, and one of them has content', async () => {
    const buckets = ok('list_bucket_files', await app.call('list_bucket_files'));
    expect(buckets.total, 'no visible bucket').toBeGreaterThan(0);
    const contents: string[] = [];
    for (const bucket of buckets.buckets as Array<{ id: string; name?: string }>) {
      // A refusal here is NOT tolerated: it is exactly the UNAUTHORIZED refusal of the review (403 since debt 13, 400
      // before) (the agent without `Bucket Reader`), which the old suite counted as green.
      const files = ok(
        `list_bucket_files(${bucket.id})`,
        await app.call('list_bucket_files', { bucket_id: bucket.id }),
      );
      contents.push(`${bucket.name ?? bucket.id}:${files.total}`);
    }
    expect(
      contents.some((entry) => !entry.endsWith(':0')),
      `all buckets are empty (${contents.join(', ')})`,
    ).toBe(true);
    green('list_bucket_files', 'Application', contents.join(', '));
  });

  it('get_costs → a non-zero amount', async () => {
    const payload = ok('get_costs', await app.call('get_costs'));
    expect(payload.scope).toBe(TENANT);
    // `amount` + `currency`: the shape the real graal-api returns (CostStats), not a `total`.
    const amount = payload.amount;
    expect(typeof amount, `amount missing: ${JSON.stringify(payload.costs)}`).toBe('number');
    expect(payload.currency, `currency missing: ${JSON.stringify(payload.costs)}`).toBeTruthy();
    expect(amount, 'zero cost: no price is seeded, or no run is counted').toBeGreaterThan(0);
    green('get_costs', 'Application', `${amount} ${payload.currency}`);
  });

  // --- writing: upload, create, launch, follow, schedule ----------------------------------------

  it('upload_code → a storage key', async () => {
    const payload = ok(
      'upload_code',
      await app.call('upload_code', {
        filename: 'suite-live.py',
        content: Buffer.from(`print("${state.marker}")\n`).toString('base64'),
      }),
    );
    expect(payload.code_key).toBeTruthy();
    green('upload_code', 'Application', `key ${payload.code_key}`);
  });

  it('create_job (bash) → job created, then read back by get_job and by list_jobs of the project', async () => {
    const name = state.marker;
    const payload = ok(
      'create_job',
      await app.call('create_job', {
        project_id: PROJECT,
        name,
        type: 'bash',
        lines: [`echo "${state.marker}"`],
        description: 'created by the live suite of the MCP server',
      }),
    );
    expect(payload.job_id).toBeTruthy();
    created.jobs.push(payload.job_id);
    state.jobId = payload.job_id;
    expect(payload.instance_type).toBeTruthy();
    expect(payload.identity_id).toBeTruthy();
    green(
      'create_job',
      'Application',
      `job ${payload.job_id}, instance ${payload.instance_type}, notified ${payload.notified} → ${payload.notified_users.join(',') || '(nobody)'}`,
    );

    const job = ok('get_job', await app.call('get_job', { job_id: payload.job_id }));
    expect(job.job?.id).toBe(payload.job_id);
    expect(job.job?.name).toBe(name);
    green('get_job', 'Application', `read back: ${job.job?.name}`);

    const listed = ok('list_jobs', await app.call('list_jobs', { project_id: PROJECT, size: 200 }));
    expect(listed.jobs.some((item: { id: string }) => item.id === payload.job_id)).toBe(true);
  });

  it(
    'run_job → the run goes to success (get_run), and its log carries the script output (get_run_logs)',
    async () => {
      const jobId = need(state.jobId, 'job created');
      const launched = ok('run_job', await app.call('run_job', { job_id: jobId }));
      expect(launched.run_id).toBeTruthy();
      state.runId = launched.run_id;
      green('run_job', 'Application', `run ${launched.run_id} (${launched.status})`);

      const deadline = Date.now() + RUN_TIMEOUT_MS;
      const final = await poll(`run ${launched.run_id}`, deadline, async () => {
        const read = ok('get_run', await app.call('get_run', { job_id: jobId, run_id: launched.run_id }));
        const status = String(read.run?.status ?? '').toLowerCase();
        if (RUN_FAILURE.has(status)) throw new Error(`run ${launched.run_id} failed: status "${status}"`);
        return { done: RUN_SUCCESS.has(status) ? status : undefined, seen: `status '${status}'` };
      });
      green('get_run', 'Application', `run ${launched.run_id} → ${final}`);

      const logs = ok(
        'get_run_logs',
        await app.call('get_run_logs', { job_id: jobId, run_id: launched.run_id, limit: 2000 }),
      );
      expect(logs.returned, 'empty log').toBeGreaterThan(0);
      expect(
        JSON.stringify(logs.entries).includes(state.marker),
        `the log does not carry "${state.marker}": the script did not run`,
      ).toBe(true);
      green('get_run_logs', 'Application', `${logs.returned} line(s), script output present`);
    },
    RUN_TIMEOUT_MS + MARGIN_MS,
  );

  it(
    'schedule_job → the job carries the cron, and the schedule TRIGGERS a run',
    async () => {
      const jobId = need(state.jobId, 'job created');
      const before = ok('get_run', await app.call('get_run', { job_id: jobId }));
      const known = new Set<string>([state.runId, before.run?.id].filter(Boolean));
      const cron = nextDailyCron();

      const payload = ok(
        'schedule_job',
        await app.call('schedule_job', { job_id: jobId, cron_expression: cron.expression, timezone: 'UTC' }),
      );
      expect(payload.job.schedule).toMatchObject({ type: 'cron', cron_expression: cron.expression });
      const after = ok('get_job', await app.call('get_job', { job_id: jobId }));
      expect(after.job.schedule.cron_expression).toBe(cron.expression);

      // The business result of a schedule is a run that nobody launched by hand.
      // Measured by the review: the PATCH was saved, and nothing ever fired.
      const deadline = Date.now() + (SCHEDULE_TIMEOUT_MS ?? cron.fireAt.getTime() - Date.now() + 120_000);
      const fired = await poll(`schedule "${cron.expression}" (UTC)`, deadline, async () => {
        const read = ok('get_run', await app.call('get_run', { job_id: jobId }));
        const id: string | undefined = read.run?.id;
        return {
          done: id && !known.has(id) ? read.run : undefined,
          seen: `${read.total_runs} run(s), last ${id ?? '(none)'}`,
        };
      });
      green(
        'schedule_job',
        'Application',
        `“${cron.expression}” UTC → run ${fired.id} triggered (initiator ${fired.initiator ?? '?'})`,
      );
    },
    (SCHEDULE_TIMEOUT_MS ?? 270_000) + MARGIN_MS,
  );

  // --- expected refusals: the exact code of the contract, nothing else ----------------------------

  it('unknown identifiers → contract 404 (get_job, get_run_logs)', async () => {
    refused('get_job', await app.call('get_job', { job_id: 'missing-live-suite' }), [404]);
    refused(
      'get_run_logs',
      await app.call('get_run_logs', { job_id: 'missing-live-suite', run_id: 'r' }),
      [404],
    );
  });

  it('get_run on an unknown job → 404 of the contract, or the declared debt 400 JOB_NOT_FOUND', async () => {
    // Gap noted on 2026-09-25, measured again on 2026-09-29: `GET /jobs/{id}/runs` returns
    // 400 JOB_NOT_FOUND when `GET /jobs/{id}` returns 404. Declared as debt (R2.5b (f)), not fixed.
    refusedOrDebt('get_run', await app.call('get_run', { job_id: 'missing-live-suite' }), [404], {
      status: 400,
      code: 'JOB_NOT_FOUND',
      ref: 'GET /jobs/{id}/runs returns 400 instead of 404',
    });
  });

  it('unknown bucket → 403 or 404; never an empty list', async () => {
    // Authorization is evaluated before existence: 403 since backend debt 13 (closed on
    // 2026-10-02; it was a 400 UNAUTHORIZED). An empty list would suggest an empty bucket.
    const result = await app.call('list_bucket_files', { bucket_id: 'missing-live-suite' });
    expect(result.isError).toBe(true);
    const payload = result.payload ?? {};
    expect([403, 404]).toContain(payload.status);
    expect(JSON.stringify(payload)).toMatch(/bucket/i);
  });

  it.todo('debt: get_run on an unknown job must return 404 (returns 400 JOB_NOT_FOUND as of 2026-09-29)');

  // --- "presented token" mode: a user -------------------------------------------------------

  it.skipIf(!LIVE_USER)(
    'with a presented (user) token, create_job sends no owner and the backend accepts it',
    async () => {
      const user = await open(config, new PresentedToken(await userToken(), KEYCLOAK));
      try {
        const payload = ok(
          'create_job',
          await user.call('create_job', {
            project_id: PROJECT,
            name: `live-suite-user-${Date.now()}`,
            type: 'bash',
            lines: ['echo "suite live"'],
          }),
        );
        created.jobs.push(payload.job_id);
        green(
          'create_job',
          'presented token',
          `job ${payload.job_id}, notified → ${payload.notified_users.join(',')}`,
        );
      } finally {
        await user.close();
      }
    },
  );

  it.skipIf(!LIVE_USER)(
    'the "Agent" notifications are readable by their recipient (GET /notifications)',
    async (context) => {
      const token = await userToken();
      const me = await raw(token, 'GET', '/me', 'application/vnd.graal.systems.v1.user+json');
      expect(me.status).toBe(200);
      const myId = (me.payload as { id: string }).id;
      const project = await raw(token, 'GET', `/projects/${PROJECT}`, MEDIA.project);
      // Skipped, not green: nothing can be concluded if the user is not the recipient.
      if ((project.payload as { owner?: string }).owner !== myId) {
        context.skip(`${LIVE_USER} is not the owner of ${PROJECT}`);
      }
      const list = await raw(token, 'GET', '/notifications', MEDIA.notification);
      expect(list.status).toBe(200);
      const mine = (
        list.payload as Array<{ to?: string; vars?: { actor?: string; action?: string } }>
      ).filter((n) => n.vars?.actor === 'agent-mcp');
      expect(mine.length).toBeGreaterThan(0);
      green(
        '(notifications)',
        'GET /notifications',
        `${mine.length} agent-mcp notification(s) for ${LIVE_USER}`,
      );
    },
  );
});
