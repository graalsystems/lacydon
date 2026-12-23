// SPDX-License-Identifier: Apache-2.0
import { createHmac } from 'node:crypto';
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { assertIssuedForRealm, principalOf, type TokenSource } from '../src/auth/token.ts';
import type { TenantConfig } from '../src/config.ts';
import { MEDIA } from '../src/api/media.ts';
import { loadConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';

/**
 * **Live** suite of the 9 orchestration tools (ADR 0046, 0049) and of the fixed `schedule_job`,
 * against the REAL `graal-api` and the REAL Keycloak — in practice, the stack of the
 * `dev/smoke/orchestration.sh` smoke test (API on 8183, database `graal_orch`, tenant `orch-demo`, k3d
 * cluster `graal-orch`). The runs REALLY go all the way on k3d.
 *
 * Skipped without `GRAAL_MCP_LIVE_ORCH=1`. PRESENTED token ("user token" mode): that
 * of the realm user `GRAAL_MCP_LIVE_USER`, owner of the project — it is they who have
 * `/run/create` on the project, the permission that `BackfillManager` and `TriggerManager` check.
 * **It writes** (jobs, workflow, schedules, backfills, triggers), then deletes what
 * it created, outside the tools, unless `GRAAL_MCP_LIVE_KEEP=1`.
 *
 * Variables (all mandatory unless stated): `GRAAL_API_URL` (…/api/v1), `GRAAL_KEYCLOAK_URL`,
 * `GRAAL_MCP_TENANT`, `GRAAL_MCP_REALM`, `GRAAL_MCP_LIVE_USER`, `GRAAL_MCP_LIVE_PASSWORD` (never
 * in git: `GRAAL_DEMO_PASSWORD` of `dev/.env`), `GRAAL_MCP_LIVE_PROJECT_ID`,
 * `GRAAL_MCP_LIVE_INFRA_ID` (the k3d infrastructure), `GRAAL_MCP_LIVE_IDENTITY_ID` (the identity of the
 * workflows), `GRAAL_MCP_LIVE_IMAGE` (optional: image of the bash jobs).
 *
 * Replayable launch: `dev/smoke/orchestration-mcp.sh` (under `dev/lock.sh stack-a`).
 */
const LIVE = process.env['GRAAL_MCP_LIVE_ORCH'] === '1';
const env = process.env;
const API = (env['GRAAL_API_URL'] ?? 'http://localhost:8183/api/v1').replace(/\/+$/, '');
const KEYCLOAK = (env['GRAAL_KEYCLOAK_URL'] ?? 'http://localhost:8089').replace(/\/+$/, '');
const TENANT = env['GRAAL_MCP_TENANT'] ?? 'orch-demo';
const REALM = env['GRAAL_MCP_REALM'] ?? '';
const PROJECT = env['GRAAL_MCP_LIVE_PROJECT_ID'] ?? '';
const INFRA = env['GRAAL_MCP_LIVE_INFRA_ID'] ?? '';
const IDENTITY = env['GRAAL_MCP_LIVE_IDENTITY_ID'] ?? '';
const IMAGE = env['GRAAL_MCP_LIVE_IMAGE'] ?? 'registry.example.com/graal-runtime/python:3.11';
const PREFIX = `mcp-orch-${Date.now()}`;
const FINAL = new Set(['complete', 'failed', 'killed', 'cancelled']);

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- tool payloads: free-form JSON
type Payload = any;
type Result = { payload: Payload; isError: boolean };

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));
const outcomes: Array<{ tool: string; detail: string }> = [];
const green = (tool: string, detail: string) => outcomes.push({ tool, detail });
const TOOLS = [
  'schedule_workflow',
  'create_backfill',
  'get_backfill',
  'cancel_backfill',
  'get_workflow_run_steps',
  'list_triggers',
  'create_trigger',
  'list_trigger_events',
  'delete_trigger',
  'schedule_job',
  // ADR 0102 (2026-11-05): outputs, templates, locked fan-out, approval, revisions.
  'validate_workflow',
  'create_workflow',
  'run_workflow',
  'decide_workflow_step',
  'update_workflow',
  'get_workflow_revisions',
  'cancel_workflow_run',
] as const;

function ok(tool: string, result: Result): Payload {
  if (result.isError) {
    const p = result.payload ?? {};
    throw new Error(
      `${tool}: error — HTTP ${p.status ?? '?'} ${p.code ?? ''}: ${p.message ?? JSON.stringify(p)}`,
    );
  }
  return result.payload;
}

/**
 * The user token, RENEWED before expiry (`password` grant of `graal-ui`): waiting for a
 * run exceeds the lifetime of a Keycloak token (5 min), and a frozen token gave 401 to everything that
 * followed (measured on 2026-10-11). Same checks as `PresentedToken` (realm, `owner` omitted).
 */
class UserTokens implements TokenSource {
  #token = '';
  #expires = 0;

  async fresh(): Promise<string> {
    if (this.#token && Date.now() < this.#expires - 60_000) return this.#token;
    const response = await fetch(`${KEYCLOAK}/realms/${REALM}/protocol/openid-connect/token`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({
        grant_type: 'password',
        client_id: 'graal-ui',
        username: env['GRAAL_MCP_LIVE_USER'] ?? '',
        password: env['GRAAL_MCP_LIVE_PASSWORD'] ?? '',
      }),
    });
    if (!response.ok) throw new Error(`user token refused (HTTP ${response.status})`);
    const body = (await response.json()) as { access_token: string; expires_in?: number };
    this.#token = body.access_token;
    this.#expires = Date.now() + (Number(body.expires_in) || 60) * 1000;
    return this.#token;
  }

  async accessToken(tenant: TenantConfig): Promise<string> {
    const token = await this.fresh();
    assertIssuedForRealm(token, tenant, KEYCLOAK);
    return token;
  }

  invalidate(): void {
    this.#expires = 0;
  }

  principal(): Promise<string | undefined> {
    return Promise.resolve(principalOf(this.#token));
  }
}

describe.skipIf(!LIVE)('the orchestration tools against the real graal-api', () => {
  const tokens = new UserTokens();
  let token = '';
  let call: (name: string, args?: Record<string, unknown>) => Promise<Result>;
  let close: () => Promise<void> = async () => {};
  const created: { jobs: string[]; workflows: string[]; triggers: string[] } = {
    jobs: [],
    workflows: [],
    triggers: [],
  };
  const st: Record<string, string> = {};

  async function raw(method: string, path: string, accept: string, body?: unknown, contentType?: string) {
    token = await tokens.fresh();
    const response = await fetch(`${API}${path}`, {
      method,
      headers: {
        Authorization: `Bearer ${token}`,
        'X-Tenant': TENANT,
        Accept: accept,
        ...(body === undefined ? {} : { 'Content-Type': contentType ?? accept }),
      },
      ...(body === undefined ? {} : { body: JSON.stringify(body) }),
    });
    const text = await response.text();
    let payload: Payload = text;
    try {
      payload = text ? JSON.parse(text) : undefined;
    } catch {
      /* non-JSON body */
    }
    return { status: response.status, payload };
  }

  async function bashJob(name: string, line: string): Promise<string> {
    const { status, payload } = await raw('POST', `/projects/${PROJECT}/jobs`, MEDIA.job, {
      name: `${PREFIX}-${name}`,
      description: 'web/apps/mcp/test/live-orchestration.test.ts',
      timeout_seconds: 900,
      max_retries: 0,
      options: {
        type: 'bash',
        docker_image: IMAGE,
        instance_type: 'Standard_Development_D0_v1',
        lines: [line],
      },
    });
    if (status >= 300) throw new Error(`creation of job ${name}: HTTP ${status} ${JSON.stringify(payload)}`);
    created.jobs.push(payload.id);
    return payload.id;
  }

  async function waitFor<T>(what: string, timeoutMs: number, read: () => Promise<T | undefined>): Promise<T> {
    const deadline = Date.now() + timeoutMs;
    for (;;) {
      const value = await read();
      if (value !== undefined) return value;
      if (Date.now() > deadline) throw new Error(`${what}: deadline exceeded`);
      await sleep(5000);
    }
  }

  const jobRuns = async (jobId: string): Promise<Payload[]> => {
    const { payload } = await raw('GET', `/jobs/${jobId}/runs?page=0&size=50`, MEDIA.jobrun);
    return payload?.content ?? payload ?? [];
  };

  beforeAll(async () => {
    const missing = [
      'GRAAL_MCP_REALM',
      'GRAAL_MCP_LIVE_USER',
      'GRAAL_MCP_LIVE_PASSWORD',
      'GRAAL_MCP_LIVE_PROJECT_ID',
      'GRAAL_MCP_LIVE_INFRA_ID',
      'GRAAL_MCP_LIVE_IDENTITY_ID',
    ].filter((name) => !env[name]);
    if (missing.length > 0) throw new Error(`missing variables: ${missing.join(', ')}`);
    token = await tokens.fresh();
    const config = loadConfig({
      GRAAL_API_URL: API,
      GRAAL_KEYCLOAK_URL: KEYCLOAK,
      GRAAL_MCP_TENANT: TENANT,
      GRAAL_MCP_REALM: REALM,
      GRAAL_MCP_CLIENT_ID: 'graal-ui',
      GRAAL_MCP_CLIENT_SECRET: 'token-presented',
      GRAAL_MCP_ALLOW_DESTRUCTIVE: '1', // cancel_backfill, delete_trigger, cancel_workflow_run
    } as NodeJS.ProcessEnv);
    const server = openSession(config, tokens, TENANT);
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    const client = new Client({ name: 'suite-live-orchestration', version: '0.0.0' });
    await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
    call = async (name, args = {}) => {
      const result = await client.callTool({ name, arguments: args });
      const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
      let payload: Payload = text;
      try {
        payload = text ? JSON.parse(text) : undefined;
      } catch {
        /* free text */
      }
      return { payload, isError: result.isError === true };
    };
    close = async () => {
      await client.close();
      await server.close();
    };

    // The setup, outside the tools: three bash jobs and a workflow a → b, where b fails on its 1st attempt.
    st['a'] = await bashJob(
      'a',
      `python3 -c "import os; print('a, logical date', os.environ.get('GRAAL_LOGICAL_DATE'))"`,
    );
    st['b'] = await bashJob(
      'b',
      `python3 -c "import os, sys; t = os.environ.get('GRAAL_ATTEMPT'); print('b attempt', t); sys.exit(1 if t == '1' else 0)"`,
    );
    st['c'] = await bashJob(
      'c',
      `python3 -c "import os; print('c, event', os.environ.get('GRAAL_TRIGGER_EVENT'))"`,
    );
    const wf = await raw('POST', `/projects/${PROJECT}/workflows`, MEDIA.workflow, {
      name: `${PREFIX}-wf`,
      description: 'web/apps/mcp/test/live-orchestration.test.ts',
      identity_id: IDENTITY,
      tasks: [
        { type: 'job', name: 'a', ref: st['a'] },
        { type: 'job', name: 'b', ref: st['b'], depends: ['a'], retries: 1, retry_delay_seconds: 5 },
      ],
    });
    if (wf.status >= 300)
      throw new Error(`creation of the workflow: HTTP ${wf.status} ${JSON.stringify(wf.payload)}`);
    created.workflows.push(wf.payload.id);
    st['wf'] = wf.payload.id;
  }, 120_000);

  afterAll(async () => {
    await close();
    const cleanup: string[] = [];
    if (token && env['GRAAL_MCP_LIVE_KEEP'] !== '1') {
      for (const id of created.triggers) await raw('DELETE', `/triggers/${id}`, 'application/json');
      for (const id of created.workflows) {
        const { status } = await raw('DELETE', `/workflows/${id}`, MEDIA.error);
        if (status >= 300) cleanup.push(`workflow ${id} → ${status}`);
      }
      for (const id of created.jobs) {
        const { status } = await raw('DELETE', `/jobs/${id}`, MEDIA.error);
        if (status >= 300) cleanup.push(`job ${id} → ${status}`);
      }
    }
    const seen = new Set(outcomes.map((o) => o.tool));
    const missing = TOOLS.filter((tool) => !seen.has(tool));
    process.stdout.write(
      `\nlive orchestration suite — ${API} (tenant ${TENANT}, ${new Date().toISOString()})\n` +
        outcomes.map((o) => `  ${o.tool.padEnd(24)} green  ${o.detail}`).join('\n') +
        `\n  ${TOOLS.length - missing.length}/${TOOLS.length} tools green${missing.length ? ` — missing: ${missing.join(', ')}` : ''}\n\n`,
    );
    if (cleanup.length > 0) throw new Error(`incomplete cleanup: ${cleanup.join(' ; ')}`);
    if (missing.length > 0) throw new Error(`tools without a green result: ${missing.join(', ')}`);
  }, 120_000);

  it('schedule_workflow sets then REPLACES the cron schedule of a workflow (PATCH /schedule)', async () => {
    const first = ok(
      'schedule_workflow',
      await call('schedule_workflow', {
        workflow_id: st['wf'],
        cron_expression: '15 3 * * *',
        timezone: 'UTC',
        infrastructure_id: INFRA,
        catch_up: 'none',
      }),
    );
    expect(first.schedule.cron_expression).toBe('15 3 * * *');
    // The replacement: only the expression changes, timezone, infrastructure and backfill are kept.
    const second = ok(
      'schedule_workflow',
      await call('schedule_workflow', { workflow_id: st['wf'], cron_expression: '30 4 * * *' }),
    );
    expect(second.kept_from_current).toEqual(
      expect.arrayContaining(['timezone', 'infrastructure_id', 'catch_up']),
    );
    const { payload: lu } = await raw('GET', `/workflows/${st['wf']}`, MEDIA.workflow);
    expect(lu.schedule).toMatchObject({
      type: 'cron',
      cron_expression: '30 4 * * *',
      timezone: 'UTC',
      infrastructure_id: INFRA,
      catch_up: 'none',
    });
    green(
      'schedule_workflow',
      `${st['wf']}: 15 3 * * * then 30 4 * * * (kept: ${second.kept_from_current.join(', ')})`,
    );
  });

  it('schedule_job really schedules a job (read back through the API)', async () => {
    const payload = ok(
      'schedule_job',
      await call('schedule_job', {
        job_id: st['a'],
        cron_expression: '45 2 * * *',
        timezone: 'UTC',
        infrastructure_id: INFRA,
        catch_up: 'none',
      }),
    );
    expect(payload).toBeTruthy();
    const { payload: lu } = await raw('GET', `/jobs/${st['a']}`, MEDIA.job);
    expect(lu.schedule).toMatchObject({
      type: 'cron',
      cron_expression: '45 2 * * *',
      infrastructure_id: INFRA,
    });
    green('schedule_job', `${st['a']} : 45 2 * * * read back on GET /jobs`);
  });

  it('get_workflow_run_steps shows the retry of a step (b: failure then success)', async () => {
    const run = await raw('POST', `/workflows/${st['wf']}/runs`, MEDIA.workflowrun, {
      name: 'mcp-live',
      infrastructure_id: INFRA,
    });
    expect(run.status).toBeLessThan(300);
    st['wfr'] = run.payload.id;
    const finished = await waitFor('workflow run', 480_000, async () => {
      const { payload } = await raw('GET', `/workflows/${st['wf']}/runs/${st['wfr']}`, MEDIA.workflowrun);
      return FINAL.has(payload?.status) ? payload : undefined;
    });
    expect(finished.status).toBe('complete');
    const steps = ok(
      'get_workflow_run_steps',
      await call('get_workflow_run_steps', { workflow_id: st['wf'], run_id: st['wfr'] }),
    );
    const seen = steps.steps.map((s: Payload) => `${s.task_name}#${s.attempt}:${s.status}`);
    expect(seen).toEqual(expect.arrayContaining(['a#1:succeeded', 'b#1:failed', 'b#2:succeeded']));
    expect(steps.tasks.find((t: Payload) => t.task_name === 'b')).toMatchObject({
      attempts: 2,
      status: 'succeeded',
    });
    green('get_workflow_run_steps', `${st['wfr']}: ${seen.join(' ')}`);
  }, 540_000);

  it('create_backfill + get_backfill replay two past scheduled times of the workflow, to the end', async () => {
    const day = 86_400_000;
    const today = new Date(new Date().toISOString().slice(0, 10) + 'T00:00:00Z').getTime();
    const start = new Date(today - 2 * day).toISOString();
    const end = new Date(today - 1).toISOString();
    const createdBf = ok(
      'create_backfill',
      await call('create_backfill', { kind: 'workflow', target_id: st['wf'], start, end, max_parallel: 2 }),
    );
    expect(createdBf.backfill.total).toBe(2);
    st['bf'] = createdBf.backfill_id;
    green('create_backfill', `${st['bf']} : workflow, ${start} → ${end}, total 2`);
    const finished = await waitFor('workflow backfill', 600_000, async () => {
      const lu = ok(
        'get_backfill',
        await call('get_backfill', { kind: 'workflow', target_id: st['wf'], backfill_id: st['bf'] }),
      );
      return lu.backfill.status === 'running' ? undefined : lu.backfill;
    });
    expect(finished).toMatchObject({ status: 'complete', succeeded: 2, failed: 0 });
    const listing = ok('get_backfill', await call('get_backfill', { kind: 'workflow', target_id: st['wf'] }));
    expect(listing.backfills.map((b: Payload) => b.id)).toContain(st['bf']);
    green('get_backfill', `${st['bf']} : complete, succeeded 2 ; list of ${listing.total}`);
  }, 660_000);

  it('cancel_backfill stops a running backfill, and leaves a finished backfill alone', async () => {
    const day = 86_400_000;
    const today = new Date(new Date().toISOString().slice(0, 10) + 'T00:00:00Z').getTime();
    const bf = ok(
      'create_backfill',
      await call('create_backfill', {
        kind: 'job',
        target_id: st['a'],
        start: new Date(today - 6 * day).toISOString(),
        end: new Date(today - 1).toISOString(),
        max_parallel: 1,
      }),
    );
    expect(bf.backfill.total).toBe(6);
    const stopped = ok(
      'cancel_backfill',
      await call('cancel_backfill', { kind: 'job', target_id: st['a'], backfill_id: bf.backfill_id }),
    );
    expect(stopped).toMatchObject({ cancelled: true, status: 'cancelled' });
    expect(stopped.backfill.cancelled).toBeGreaterThanOrEqual(5);
    const untouched = ok(
      'cancel_backfill',
      await call('cancel_backfill', { kind: 'workflow', target_id: st['wf'], backfill_id: st['bf'] }),
    );
    expect(untouched).toMatchObject({ cancelled: false, status: 'complete' });
    green(
      'cancel_backfill',
      `${bf.backfill_id}: cancelled (${stopped.backfill.cancelled}/6 not launched); ${st['bf']} left complete`,
    );
  });

  it('create_trigger (webhook) returns secret and public URL once; a signed call launches the target', async () => {
    const hook = ok(
      'create_trigger',
      await call('create_trigger', {
        project_id: PROJECT,
        name: `${PREFIX}-webhook`,
        type: 'webhook',
        target_kind: 'job',
        target_id: st['c'],
        infrastructure_id: INFRA,
      }),
    );
    st['hook'] = hook.trigger_id;
    created.triggers.push(hook.trigger_id);
    expect(hook.webhook.secret).toMatch(/^[0-9a-f]{64}$/);
    expect(hook.webhook.url).toMatch(new RegExp(`/api/v1/triggers/${st['hook']}/hooks$`));
    expect(hook.trigger.secret).toBeUndefined();
    const secret: string = hook.webhook.secret;

    const body = JSON.stringify({ ref: 'main', commit: 'abc123' });
    const post = async (signature: string, delivery?: string) => {
      const ts = String(Math.floor(Date.now() / 1000));
      const sig = signature || `sha256=${createHmac('sha256', secret).update(`${ts}.${body}`).digest('hex')}`;
      return (
        await fetch(`${API}/triggers/${st['hook']}/hooks`, {
          method: 'POST',
          headers: {
            'Content-Type': 'application/json',
            'X-Graal-Timestamp': ts,
            'X-Graal-Signature': sig,
            ...(delivery ? { 'X-Graal-Delivery': delivery } : {}),
          },
          body,
        })
      ).status;
    };
    const delivery = `${PREFIX}-1`;
    expect(await post('', delivery)).toBe(202);
    expect(await post('', delivery)).toBe(200); // same delivery: duplicate, no second run
    expect(await post('sha256=00')).toBe(401);
    st['hookUrl'] = hook.webhook.url;
    green(
      'create_trigger',
      `${st['hook']}: webhook, secret returned once, url ${hook.webhook.url}; signed → 202, duplicate → 200, badly signed → 401`,
    );
  });

  it('create_trigger (run end): the run of a launches c; list_triggers returns no secret', async () => {
    const t = ok(
      'create_trigger',
      await call('create_trigger', {
        project_id: PROJECT,
        name: `${PREFIX}-end-of-a`,
        type: 'run_completed',
        target_kind: 'job',
        target_id: st['c'],
        infrastructure_id: INFRA,
        source_kind: 'job',
        source_id: st['a'],
        statuses: ['complete'],
      }),
    );
    st['onRun'] = t.trigger_id;
    created.triggers.push(t.trigger_id);
    const run = await raw('POST', `/jobs/${st['a']}/runs`, MEDIA.jobrun, {
      name: 'source',
      infrastructure_id: INFRA,
    });
    expect(run.status).toBeLessThan(300);
    st['runA'] = run.payload.id;

    const list = ok('list_triggers', await call('list_triggers', { project_id: PROJECT }));
    const ids = list.triggers.map((x: Payload) => x.id);
    expect(ids).toEqual(expect.arrayContaining([st['hook'], st['onRun']]));
    expect(JSON.stringify(list)).not.toMatch(/"secret"/);
    green('list_triggers', `${list.total} trigger(s), including ${st['hook']} and ${st['onRun']}, no secret`);
  });

  it('list_trigger_events: every trigger has fired, and the runs of c go to the end', async () => {
    const fired = async (id: string) => {
      const ev = ok('list_trigger_events', await call('list_trigger_events', { trigger_id: id }));
      return ev.events.find((e: Payload) => e.status === 'fired' && e.run_id) as Payload | undefined;
    };
    const e1 = await waitFor('webhook event', 240_000, () => fired(st['hook']!));
    const e2 = await waitFor('run end event', 480_000, () => fired(st['onRun']!));
    expect(e1.event_key).toContain(`${PREFIX}-1`);
    expect(e2.event_key).toContain(st['runA']);
    const runs = await waitFor('runs of c', 480_000, async () => {
      const all = await jobRuns(st['c']!);
      return all.length >= 2 && all.every((r) => FINAL.has(r.status)) ? all : undefined;
    });
    expect(runs.map((r) => r.status)).toEqual(['complete', 'complete']);
    green(
      'list_trigger_events',
      `webhook ${e1.event_key} → run ${e1.run_id} ; run end ${e2.event_key} → run ${e2.run_id} ; runs of c: ${runs.map((r) => `${r.id} ${r.status}`).join(', ')}`,
    );
  }, 1_000_000);

  it('delete_trigger deletes; the webhook URL then answers 401', async () => {
    for (const id of [st['hook']!, st['onRun']!]) {
      ok('delete_trigger', await call('delete_trigger', { trigger_id: id }));
      created.triggers = created.triggers.filter((x) => x !== id);
    }
    const ts = String(Math.floor(Date.now() / 1000));
    const status = (
      await fetch(`${API}/triggers/${st['hook']}/hooks`, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          'X-Graal-Timestamp': ts,
          'X-Graal-Signature': 'sha256=00',
        },
        body: '{}',
      })
    ).status;
    expect(status).toBe(401);
    const list = ok('list_triggers', await call('list_triggers', { project_id: PROJECT }));
    expect(list.triggers.map((x: Payload) => x.id)).not.toContain(st['hook']);
    green('delete_trigger', `${st['hook']} and ${st['onRun']} deleted; webhook → 401`);
  });
  // --- ADR 0102: the complete definition of a workflow through the tools, up to the run and the revisions ----

  /** A step of a run, reread by the tool (the last attempt of each step). */
  async function runTasks(workflowId: string, runId: string): Promise<Payload[]> {
    return ok(
      'get_workflow_run_steps',
      await call('get_workflow_run_steps', { workflow_id: workflowId, run_id: runId }),
    ).tasks;
  }

  const definition = (rows: number, message: string) => ({
    inputs: [{ name: 'threshold', type: 'number', default: 2 }],
    tasks: [
      { type: 'job', name: 'produce', ref: st['produce'] },
      {
        type: 'condition',
        name: 'enough',
        expression: `steps.produce.outputs.rows >= ${rows}`,
        depends: ['produce'],
      },
      {
        type: 'job',
        name: 'consume',
        ref: st['consume'],
        depends: ['enough'],
        for_each: '{{ steps.produce.outputs.files }}',
        max_parallel: 1,
        lock: `${PREFIX}-lock`,
        parameters: ['file={{ item }}', 'rank={{ item_index }}', 'threshold={{ params.threshold }}'],
      },
      { type: 'approval', name: 'publish', message, depends: ['consume'] },
    ],
  });

  it('validate_workflow reads the levels without writing anything, and reports an unknown dependency', async () => {
    st['produce'] = await bashJob(
      'produce',
      `python3 -c "import json; print('GRAAL_RUN_RESULTS ' + json.dumps({'files': ['a.parquet', 'b.parquet'], 'rows': 3}))"`,
    );
    st['consume'] = await bashJob(
      'consume',
      `python3 -c "import os; print('param', os.environ.get('GRAAL_WORKFLOW_PARAMETERS'))"`,
    );
    const valid = ok(
      'validate_workflow',
      await call('validate_workflow', {
        project_id: PROJECT,
        name: `${PREFIX}-adr0102`,
        ...definition(3, '{{ steps.produce.outputs.rows }} rows'),
      }),
    );
    expect(valid.valid).toBe(true);
    expect(valid.levels).toEqual([['produce'], ['enough'], ['consume'], ['publish']]);
    const refused = await call('validate_workflow', {
      project_id: PROJECT,
      tasks: [{ type: 'job', name: 'alone', ref: st['produce'], depends: ['absent'] }],
    });
    // The server does not refuse the call: it returns the definition as invalid, naming the missing step.
    expect(refused.isError || refused.payload?.valid === false).toBe(true);
    expect(JSON.stringify(refused.payload)).toContain('absent');
    green('validate_workflow', `levels ${JSON.stringify(valid.levels)}; unknown dependency reported`);
  });

  it('create_workflow, run_workflow, decide_workflow_step: outputs, fan-out under lock, approval', async () => {
    const createdWf = ok(
      'create_workflow',
      await call('create_workflow', {
        project_id: PROJECT,
        name: `${PREFIX}-adr0102`,
        identity_id: IDENTITY,
        ...definition(3, '{{ steps.produce.outputs.rows }} rows'),
      }),
    );
    st['wf2'] = createdWf.workflow_id;
    created.workflows.push(st['wf2']!);
    green('create_workflow', `${st['wf2']} (4 steps, parameter threshold)`);

    const launched = ok(
      'run_workflow',
      await call('run_workflow', {
        workflow_id: st['wf2'],
        infrastructure_id: INFRA,
        name: 'mcp-live-adr0102',
        parameters: { threshold: 3 },
      }),
    );
    st['wf2r'] = launched.run_id;
    green('run_workflow', `${st['wf2r']} (threshold=3)`);

    // The approval is waiting: the tool decides it, on behalf of claire (no four-eyes on this step).
    await waitFor('pending approval', 600_000, async () => {
      const tasks = await runTasks(st['wf2']!, st['wf2r']!);
      return tasks.some((t: Payload) => t.task_name === 'publish' && t.status === 'running')
        ? true
        : undefined;
    });
    const decided = ok(
      'decide_workflow_step',
      await call('decide_workflow_step', {
        workflow_id: st['wf2'],
        run_id: st['wf2r'],
        task_name: 'publish',
        approved: true,
        comment: 'MCP live suite',
      }),
    );
    expect(decided).toBeTruthy();

    const finished = await waitFor('run ADR 0102', 300_000, async () => {
      const { payload } = await raw('GET', `/workflows/${st['wf2']}/runs/${st['wf2r']}`, MEDIA.workflowrun);
      return FINAL.has(payload?.status) ? payload : undefined;
    });
    expect(finished.status).toBe('complete');
    const tasks = await runTasks(st['wf2']!, st['wf2r']!);
    const by = Object.fromEntries(tasks.map((t: Payload) => [t.task_name, t]));
    expect(by['produce']?.outputs).toMatchObject({ rows: 3, files: ['a.parquet', 'b.parquet'] });
    expect(by['enough']?.status).toBe('succeeded');
    expect(by['consume[0]']?.status).toBe('succeeded');
    expect(by['consume[1]']?.status).toBe('succeeded');
    expect(by['publish']?.outputs).toMatchObject({ approved: true });
    green(
      'decide_workflow_step',
      `${st['wf2r']} complete: produce.outputs.rows=3, consume[0..1], publish approved`,
    );
  }, 1_000_000);

  it('update_workflow applies by name, and get_workflow_revisions reads both versions', async () => {
    const applied = ok(
      'update_workflow',
      await call('update_workflow', {
        project_id: PROJECT,
        name: `${PREFIX}-adr0102`,
        ...definition(2, 'publish {{ steps.produce.outputs.rows }} rows'),
      }),
    );
    expect(applied.workflow_id ?? applied.workflow?.id).toBe(st['wf2']);
    green('update_workflow', `${st['wf2']}: condition and message changed, same workflow`);

    const list = ok(
      'get_workflow_revisions',
      await call('get_workflow_revisions', { workflow_id: st['wf2'] }),
    );
    const revisions = (list.revisions ?? list) as Payload[];
    expect(revisions.length).toBeGreaterThanOrEqual(2);
    const first = ok(
      'get_workflow_revisions',
      await call('get_workflow_revisions', { workflow_id: st['wf2'], revision: 1 }),
    );
    const expression = JSON.stringify(first.definition ?? first.revision?.definition ?? first);
    expect(expression).toContain('steps.produce.outputs.rows >= 3');
    green(
      'get_workflow_revisions',
      `${revisions.length} revisions; no. 1 keeps "rows >= 3" (the current one: >= 2)`,
    );
  });

  it('four eyes: the launcher cannot decide (forbid_self_approval); the run is cancelled', async () => {
    const wf = ok(
      'create_workflow',
      await call('create_workflow', {
        project_id: PROJECT,
        name: `${PREFIX}-four-eyes`,
        identity_id: IDENTITY,
        tasks: [{ type: 'approval', name: 'validate', forbid_self_approval: true }],
      }),
    );
    created.workflows.push(wf.workflow_id);
    const run = ok(
      'run_workflow',
      await call('run_workflow', { workflow_id: wf.workflow_id, infrastructure_id: INFRA }),
    );
    await waitFor('pending approval', 120_000, async () => {
      const tasks = await runTasks(wf.workflow_id, run.run_id);
      return tasks.some((t: Payload) => t.task_name === 'validate' && t.status === 'running')
        ? true
        : undefined;
    });
    const refused = await call('decide_workflow_step', {
      workflow_id: wf.workflow_id,
      run_id: run.run_id,
      task_name: 'validate',
      approved: true,
    });
    expect(refused.isError).toBe(true);
    expect(refused.payload?.status).toBe(403);
    // Before 2026-11-05, this cancellation returned 501: the route refused the media type the contract declares.
    ok(
      'cancel_workflow_run',
      await call('cancel_workflow_run', { workflow_id: wf.workflow_id, run_id: run.run_id }),
    );
    const stopped = await waitFor('run cancelled', 120_000, async () => {
      const { payload } = await raw(
        'GET',
        `/workflows/${wf.workflow_id}/runs/${run.run_id}`,
        MEDIA.workflowrun,
      );
      return FINAL.has(payload?.status) ? payload : undefined;
    });
    expect(stopped.status).toBe('killed');
    green(
      'cancel_workflow_run',
      `${run.run_id}: launcher’s decision refused (403, forbid_self_approval), run cancelled → killed`,
    );
  }, 300_000);
});
