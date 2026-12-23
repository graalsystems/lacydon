// SPDX-License-Identifier: Apache-2.0
import { spawn } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { createRequire } from 'node:module';
import { tmpdir } from 'node:os';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { fake, handleApi, type FakeResponse } from '../src/testing/fake-api.ts';
import { startFakeApi, type FakeApiHandle } from '../src/testing/serve-fake-api.ts';
import { LIVE_TOOLS } from './live-tools.ts';

/**
 * The live suite no longer lies: proof by failure.
 *
 * Review of 2026-09-27 (C15, finding CW-09): `test/live.test.ts` counted as green `search` →
 * 501, `list_bucket_files` → 400, `get_costs` → €0, `upload_code` → 500, `run_job` → 500 and a
 * `schedule_job` without effect. This file RUNS the real live suite (`GRAAL_MCP_LIVE=1`, in a
 * child vitest process) against the fake `graal-api` served on a free port, and checks:
 *
 * - control: healthy fake → the suite passes, 12/12 tools green. Without this control, a suite that
 *   always failed would "prove" everything;
 * - for each false green of the review, a single injected failure → the suite FAILS (exit code
 *   1), and it is the faulty tool's test that fails, with the HTTP code in the message.
 *
 * The fake API runs in THIS process (its state is a singleton): so the cases are played one
 * after the other, each on a fake reset to new.
 */

const here = dirname(fileURLToPath(import.meta.url));
const appDir = resolve(here, '..');
const vitestCli = join(dirname(createRequire(import.meta.url).resolve('vitest/package.json')), 'vitest.mjs');

type AssertionResult = { title: string; fullName: string; status: string; failureMessages: string[] };
type Report = {
  success: boolean;
  numFailedTests: number;
  numPassedTests: number;
  testResults: Array<{ message?: string; assertionResults: AssertionResult[] }>;
};
type SuiteRun = { code: number | null; stdout: string; report: Report; tests: AssertionResult[] };

let api: FakeApiHandle;
let work: string;

beforeAll(async () => {
  api = await startFakeApi(0);
  work = mkdtempSync(join(tmpdir(), 'graal-mcp-live-strict-'));
});

afterAll(async () => {
  await api.close();
  rmSync(work, { recursive: true, force: true });
});

beforeEach(() => {
  fake.reset();
  // A run completes in 150 ms, and a cron schedule fires at the next read.
  fake.setRunTimings(50, 100);
  fake.simulateScheduler(true);
});

let runs = 0;

/** Runs `test/live.test.ts` against the fake, in a child vitest, and returns its JSON report. */
async function runLiveSuite(): Promise<SuiteRun> {
  runs += 1;
  const outputFile = join(work, `report-${runs}.json`);
  // Nothing from the shell must leak into the child: neither an exported `dev/.env` (GRAAL_*), nor the state
  // of the parent vitest (VITEST_*).
  const inherited = Object.fromEntries(
    Object.entries(process.env).filter(([key]) => !/^(GRAAL_|VITEST)/.test(key)),
  );
  const child = spawn(
    process.execPath,
    [vitestCli, 'run', 'test/live.test.ts', '--reporter=json', `--outputFile=${outputFile}`],
    {
      cwd: appDir,
      env: {
        ...inherited,
        GRAAL_MCP_LIVE: '1',
        GRAAL_API_URL: api.url,
        GRAAL_KEYCLOAK_URL: api.url,
        GRAAL_MCP_TENANT: 'energie-demo',
        GRAAL_MCP_REALM: 'energie-demo',
        GRAAL_MCP_CLIENT_ID: 'agent-mcp',
        GRAAL_MCP_CLIENT_SECRET: 'not-a-real-test-secret',
        GRAAL_MCP_LIVE_PROJECT_ID: 'prj_conso',
        GRAAL_MCP_LIVE_POLL_MS: '50',
        GRAAL_MCP_LIVE_RUN_TIMEOUT_S: '5',
        GRAAL_MCP_LIVE_SCHEDULE_TIMEOUT_S: '1',
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    },
  );
  let stdout = '';
  child.stdout.on('data', (chunk: Buffer) => {
    stdout += chunk.toString('utf8');
  });
  child.stderr.resume();
  const code = await new Promise<number | null>((done) => child.on('close', done));
  const report = JSON.parse(readFileSync(outputFile, 'utf8')) as Report;
  return { code, stdout, report, tests: report.testResults.flatMap((file) => file.assertionResults) };
}

const failed = (run: SuiteRun) => run.tests.filter((test) => test.status === 'failed');

/** The test that carries this tool name in its title, and its status. */
function testOf(run: SuiteRun, prefix: string): AssertionResult {
  const test = run.tests.find((item) => item.title.startsWith(prefix));
  if (!test) throw new Error(`no test "${prefix}…" in the report`);
  return test;
}

const error = (status: number, code: string, message: string): FakeResponse => ({
  status,
  headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
  body: { code, message },
});

describe('the live suite fails on every false green found by the review', () => {
  it('control: against a healthy fake, the suite passes and the 12 tools are green', async () => {
    const run = await runLiveSuite();
    expect(failed(run).map((test) => `${test.title}: ${test.failureMessages.join(' ')}`)).toEqual([]);
    expect(run.code).toBe(0);
    expect(run.report.success).toBe(true);
    expect(run.stdout).toContain(
      `${LIVE_TOOLS.length}/${LIVE_TOOLS.length} tools green with a business result`,
    );
    for (const tool of LIVE_TOOLS)
      expect(run.stdout, tool).toMatch(new RegExp(`^  ${tool} +Application +green`, 'm'));
  }, 60_000);

  // The historical case was `search` → 501; the tool has been removed (ADR 0026). The property remains
  // proven on a tool that exists: a 501 is never a green.
  it('list_jobs → 501 feature_disabled: the suite fails, on the list_jobs test', async () => {
    fake.disable('findJobs');
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'list_jobs');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/HTTP 501 feature_disabled/);
    expect(run.stdout).toContain('missing: list_jobs');
  }, 60_000);

  it('list_bucket_files → 403 UNAUTHORIZED (agent without Bucket Reader): the suite fails', async () => {
    fake.respond(
      'getDataFiles',
      error(403, 'UNAUTHORIZED', 'Missing permission /bucket/read on bucket bkt_conso'),
    );
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'list_bucket_files');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/HTTP 403 forbidden UNAUTHORIZED/);
  }, 60_000);

  it('get_costs → 200 at €0 (no price seeded): the suite fails', async () => {
    fake.respond('getCosts', {
      status: 200,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.costs+json' },
      body: { amount: 0, currency: 'EUR', cumulative: [], by_type: {} },
    });
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'get_costs');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/zero cost/);
  }, 60_000);

  it('schedule_job → PATCH 200 but no run is triggered: the suite fails', async () => {
    fake.simulateScheduler(false);
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'schedule_job');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/deadline exceeded/);
  }, 60_000);

  it('run_job → 500 ("Need at least an infrastructure"): the suite fails', async () => {
    fake.respond('createRunForJob', error(500, 'UNKNOWN', 'Unknown error'));
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    expect(testOf(run, 'run_job').failureMessages.join(' ')).toMatch(/HTTP 500 api_error UNKNOWN/);
  }, 60_000);

  it('upload_code → 500 (tenant without storage): the suite fails', async () => {
    fake.respond('uploadLibrary', error(500, 'TENANT_CONFIGURATION_ERROR', 'no blob storage'));
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    expect(testOf(run, 'upload_code').failureMessages.join(' ')).toMatch(/HTTP 500/);
  }, 60_000);

  it('an unknown identifier returned as 400 where no debt is declared: the suite fails', async () => {
    // `get_job` has no debt: its 404 is measured on the real graal-api. A 400 stays red there.
    fake.respond('findJobByJobId', error(400, 'JOB_NOT_FOUND', 'Job missing-live-suite not found'));
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    expect(testOf(run, 'unknown identifiers').failureMessages.join(' ')).toMatch(
      /refusal expected with HTTP 404, got HTTP 400/,
    );
  }, 60_000);

  it('the declared debt (get_run → 400 JOB_NOT_FOUND) passes its test, and is shown in the final table', async () => {
    // R2.5b (f): known and dated gap, declared rather than silently red. (The fake returns this 400 to
    // ALL `GET /jobs/{id}/runs`: other tests fail, only the debt one is read here.)
    fake.respond('findRunsByJobId', error(400, 'JOB_NOT_FOUND', 'Job missing-live-suite not found'));
    const run = await runLiveSuite();
    expect(testOf(run, 'get_run on an unknown job').status).toBe('passed');
    expect(run.stdout).toMatch(/declared debts[\s\S]*get_run: contract 404, got 400 JOB_NOT_FOUND/);
  }, 60_000);

  it('a declared debt only covers its exact code: 400 with another code → the suite fails', async () => {
    fake.respond('findRunsByJobId', error(400, 'BAD_REQUEST', 'something else'));
    const run = await runLiveSuite();
    expect(run.code).toBe(1);
    const test = testOf(run, 'get_run on an unknown job');
    expect(test.status).toBe('failed');
    expect(test.failureMessages.join(' ')).toMatch(/got HTTP 400 api_error BAD_REQUEST/);
  }, 60_000);
});

// --- the fake's responses added for these cases conform to the contract ------------------------

type Schema = {
  type?: string;
  properties?: Record<string, Schema>;
  items?: Schema;
  allOf?: Schema[];
  $ref?: string;
  additionalProperties?: boolean | Schema;
  discriminator?: { propertyName: string; mapping?: Record<string, string> };
};

/** Contract schemas: `merged.yaml`, plus `common-v100.yaml` where it refers to it for `Error`. */
const protocol = resolve(appDir, '../../../backend/protocol/src/main/resources');
const schemas: Record<string, Schema> = Object.assign(
  {},
  ...['common-v100.yaml', 'merged.yaml'].map(
    (file) =>
      (
        parse(readFileSync(join(protocol, file), 'utf8')) as {
          components: { schemas: Record<string, Schema> };
        }
      ).components.schemas,
  ),
);

/** Merges `$ref` and `allOf` into a list of typed properties. */
function flatten(schema: Schema): Schema {
  if (schema.$ref) {
    const name = schema.$ref.split('/').pop() ?? '';
    const target = schemas[name];
    if (!target) throw new Error(`schema ${schema.$ref} not found in the contract`);
    return flatten(target);
  }
  if (!schema.allOf) return schema;
  const parts = schema.allOf.map(flatten);
  return {
    type: 'object',
    properties: Object.assign({}, ...parts.map((part) => part.properties ?? {}), schema.properties ?? {}),
  };
}

/** Differences between a value and a contract schema: unknown property or wrong type. */
function violations(value: unknown, schema: Schema, path = '$'): string[] {
  const base = flatten(schema);
  // Discriminated union (`Options` by `type`, `Schedule`…): the value follows the variant it names.
  const variant =
    base.discriminator && value && typeof value === 'object'
      ? base.discriminator.mapping?.[
          String((value as Record<string, unknown>)[base.discriminator.propertyName])
        ]
      : undefined;
  const flat = variant ? flatten({ $ref: variant }) : base;
  const typeOf = (v: unknown) => (Array.isArray(v) ? 'array' : v === null ? 'null' : typeof v);
  const expected = flat.type ?? (flat.properties ? 'object' : undefined);
  if (!expected) return [];
  const actual = typeOf(value);
  if (expected === 'integer' || expected === 'number') {
    return actual === 'number' ? [] : [`${path}: ${actual} instead of ${expected}`];
  }
  if (actual !== expected) return [`${path}: ${actual} instead of ${expected}`];
  if (expected === 'array') {
    return (value as unknown[]).flatMap((item, index) =>
      violations(item, flat.items ?? {}, `${path}[${index}]`),
    );
  }
  if (expected === 'object' && flat.properties) {
    return Object.entries(value as Record<string, unknown>).flatMap(([key, item]) =>
      flat.properties?.[key]
        ? violations(item, flat.properties[key], `${path}.${key}`)
        : flat.additionalProperties
          ? []
          : [`${path}.${key}: property absent from the schema`],
    );
  }
  return [];
}

const schema = (name: string): Schema => ({ $ref: `#/components/schemas/${name}` });

describe('contract conformance of the responses added to the fake', () => {
  const call = (method: string, path: string, body?: unknown) =>
    handleApi({
      method,
      path,
      query: new URLSearchParams(),
      headers: { 'x-tenant': 'energie-demo', authorization: 'Bearer x' },
      body,
    });

  it('the run triggered by the fake scheduler is a JobRun of the contract', () => {
    const patched = call('PATCH', '/jobs/job_1a7e', [
      {
        op: 'replace',
        path: '/schedule',
        value: { type: 'cron', cron_expression: '0 7 * * *', infrastructure_id: 'inf_k3d' },
      },
    ]);
    expect(patched.status).toBe(200);
    const runs = call('GET', '/jobs/job_1a7e/runs').body as Array<Record<string, unknown>>;
    const fired = runs.find((run) => run['initiator'] === 'scheduler');
    expect(fired).toBeTruthy();
    expect(violations(runs, { type: 'array', items: schema('JobRun') })).toEqual([]);
  });

  it('the logs (script output included) are LogEntry, and the bash job remains a Job', () => {
    fake.setRunTimings(0, 0);
    const job = call('POST', '/projects/prj_conso/jobs', {
      name: 'compliant',
      owner: 'agent-mcp',
      identity_id: 'idn_conso',
      options: { type: 'bash', instance_type: 'standard-2', lines: ['echo "marker"'] },
    }).body as { id: string };
    expect(violations(job, schema('Job'))).toEqual([]);
    const run = call('POST', `/jobs/${job.id}/runs`, {
      name: 'r',
      owner: 'agent-mcp',
      infrastructure_id: 'inf_k3d',
    }).body as { id: string };
    const logs = call('GET', `/jobs/${job.id}/runs/${run.id}/logs`).body as Array<{ message: string }>;
    expect(logs.some((entry) => entry.message === 'marker')).toBe(true);
    expect(violations(logs, { type: 'array', items: schema('LogEntry') })).toEqual([]);
  });

  it('the responses added on 2026-10-10 follow AuditAction, ProjectCost and IdentityProvider', () => {
    const actions = call('GET', '/audit/actions').body;
    expect(violations(actions, { type: 'array', items: schema('AuditAction') })).toEqual([]);
    const exported = call('GET', '/audit/actions/export').body;
    expect(violations(exported, { type: 'array', items: schema('AuditAction') })).toEqual([]);
    const costs = call('GET', '/costs/projects').body;
    expect(violations(costs, { type: 'array', items: schema('ProjectCost') })).toEqual([]);
    const providers = call('GET', '/identity-providers').body;
    expect(violations(providers, { type: 'array', items: schema('IdentityProvider') })).toEqual([]);
  });

  it('the injected responses (costs at €0, 400 refusal) follow CostStats and Error', () => {
    expect(violations({ total: 0, type: 'EUR', cumulative: [], by_type: {} }, schema('CostStats'))).toEqual(
      [],
    );
    expect(violations(error(400, 'UNAUTHORIZED', 'x').body, schema('Error'))).toEqual([]);
  });
});
