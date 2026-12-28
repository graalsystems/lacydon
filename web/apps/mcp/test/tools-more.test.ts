// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { readZip } from '../src/api/zip.ts';
import { fake, handleApi } from '../src/testing/fake-api.ts';
import { fakeData } from '../src/testing/fake-data.ts';
import { fakeExtra, PLANTED_IBAN, PLANTED_SECRETS } from '../src/testing/fake-extra.ts';
import { fakeOrchestration, PLANTED_TRIGGER_SECRET } from '../src/testing/fake-orchestration.ts';
import { REDACTED, redactSecrets, RevealedSecret } from '../src/api/redact.ts';
import { CATALOG_TOOL_NAMES } from '../src/tools/catalog.ts';
import { WORKFLOW_TOOL_NAMES } from '../src/tools/workflows.ts';
import { DATASTORE_TOOL_NAMES } from '../src/tools/datastores.ts';
import { TOOLS } from '../src/tools/index.ts';
import { IA_TOOLS } from './ai-tools.ts';
import { LIVE_TOOLS } from './live-tools.ts';
import {
  connect,
  FAKE_API_URL,
  FAKE_CLIENT_ID,
  FAKE_CLIENT_SECRET,
  FAKE_PROJECT,
  FAKE_REALM,
  FAKE_TENANT,
  msw,
  testConfig,
  type Harness,
} from './harness.ts';

/**
 * The tools added by ADR 0022, (at least) one test per tool, through a real MCP client against
 * the fake `graal-api` (`fake-api.ts` + `fake-extra.ts`, served by MSW).
 *
 * ⚠️ Nothing here has been exercised against the real backend: the live suite only covers the 13 original
 * tools (`live-tools.ts`).
 */

let harness: Harness;
/** Session with GRAAL_MCP_ALLOW_DESTRUCTIVE=1, for the four destructive tools. */
let destructive: Harness;
const exercised = new Set<string>();

async function call(session: Harness, name: string, args: Record<string, unknown> = {}) {
  exercised.add(name);
  return session.call(name, args);
}

/** The query parameters received by the fake during `run`, by path (the last call wins). */
async function capturedQueries(run: () => Promise<void>): Promise<Record<string, Record<string, string>>> {
  const seen: Record<string, Record<string, string>> = {};
  const listener = ({ request }: { request: Request }) => {
    const url = new URL(request.url);
    if (!url.href.startsWith(FAKE_API_URL)) return;
    const prefix = new URL(FAKE_API_URL).pathname.replace(/\/$/, '');
    seen[url.pathname.slice(prefix.length)] = Object.fromEntries(url.searchParams);
  };
  msw.events.on('request:start', listener);
  try {
    await run();
  } finally {
    msw.events.removeListener('request:start', listener);
  }
  return seen;
}

beforeAll(() => msw.listen({ onUnhandledRequest: 'error' }));
afterEach(() => msw.resetHandlers());
afterAll(() => msw.close());

beforeEach(async () => {
  fake.reset();
  harness = await connect();
  destructive = await connect(testConfig({ GRAAL_MCP_ALLOW_DESTRUCTIVE: '1' }));
});
afterEach(async () => {
  await harness.close();
  await destructive.close();
});

const DAG = {
  name: 'pipeline',
  tasks: [
    { id: 'read', type: 'read_file', params: { path: 's3://raw/eco2mix.csv' } },
    { id: 'write', type: 'write_file', depends: ['read'], params: { path: 's3://gold/out.parquet' } },
  ],
};

describe('read — projects, jobs, runs', () => {
  it('get_project returns the project, and its counters with include_stats', async () => {
    const plain = await call(harness, 'get_project', { project_id: FAKE_PROJECT });
    expect(plain.payload.project.name).toBe('conso-energie');
    expect(plain.payload.stats).toBeUndefined();
    const withStats = await call(harness, 'get_project', { project_id: FAKE_PROJECT, include_stats: true });
    expect(withStats.payload.stats).toMatchObject({ total: 2, running: 1 });
  });

  it('get_job include_stats adds the run counters', async () => {
    const { payload } = await call(harness, 'get_job', { job_id: 'job_8f2c', include_stats: true });
    expect(payload.job.id).toBe('job_8f2c');
    expect(payload.stats.completed).toBe(1);
  });

  it('get_run include_events returns the run events, and requires run_id', async () => {
    const { payload } = await call(harness, 'get_run', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      include_events: true,
    });
    expect(payload.events.map((event: { type: string }) => event.type)).toEqual(['SCHEDULED', 'STARTED']);
    const refused = await call(harness, 'get_run', { job_id: 'job_1a7e', include_events: true });
    expect(refused.isError).toBe(true);
    expect(refused.payload.message).toContain('run_id');
  });

  it('list_runs: by job, by project (with the job), and of the tenant filtered by status', async () => {
    const byJob = await call(harness, 'list_runs', { job_id: 'job_8f2c' });
    expect(byJob.payload.runs[0]).toMatchObject({ id: 'run_8f2c_1284', status: 'running' });
    const byProject = await call(harness, 'list_runs', { project_id: FAKE_PROJECT, limit: 5 });
    expect(byProject.payload.runs[0].job.name).toBeTruthy();
    const succeeded = await call(harness, 'list_runs', { status: 'succeeded' });
    expect(succeeded.payload.runs.map((run: { id: string }) => run.id)).toEqual(['run_1a7e_3310']);
    const both = await call(harness, 'list_runs', { job_id: 'job_8f2c', project_id: FAKE_PROJECT });
    expect(both.isError).toBe(true);
  });

  it('list_run_files then read_run_file: text in clear, binary in base64', async () => {
    const files = await call(harness, 'list_run_files', { job_id: 'job_1a7e', run_id: 'run_1a7e_3310' });
    expect(files.payload.files).toEqual(['report.csv', 'model.bin']);
    const text = await call(harness, 'read_run_file', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      filename: 'report.csv',
    });
    expect(text.payload).toMatchObject({ encoding: 'utf-8', truncated: false });
    expect(text.payload.content).toContain('region;mw');
    const binary = await call(harness, 'read_run_file', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      filename: 'model.bin',
    });
    expect(binary.payload).toMatchObject({ encoding: 'base64', content: 'AAEC/w==' });
  });

  it('read_run_file refuses a path instead of a file name, before any call', async () => {
    const result = await harness.client.callTool({
      name: 'read_run_file',
      arguments: { job_id: 'job_1a7e', run_id: 'run_1a7e_3310', filename: '../../etc/passwd' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('Input validation error');
  });
});

describe('read — workflows', () => {
  it('list_workflows summarizes each workflow (number of tasks), by project or tenant', async () => {
    const tenant = await call(harness, 'list_workflows');
    expect(tenant.payload.workflows[0]).toMatchObject({ id: 'wf_daily', tasks: 3 });
    const project = await call(harness, 'list_workflows', { project_id: FAKE_PROJECT, page: 0, size: 5 });
    expect(project.payload).toMatchObject({ project_id: FAKE_PROJECT, total: 1, size: 5 });
  });

  it('get_workflow returns the definition, and the counters with include_stats', async () => {
    const { payload } = await call(harness, 'get_workflow', { workflow_id: 'wf_daily', include_stats: true });
    expect(payload.workflow.tasks).toHaveLength(3);
    expect(payload.stats.total).toBe(2);
  });

  it('get_workflow_run: the most recent without run_id, the detail and its events with it', async () => {
    const latest = await call(harness, 'get_workflow_run', { workflow_id: 'wf_daily' });
    expect(latest.payload).toMatchObject({ total_runs: 2, run: { id: 'wfr_0002' } });
    expect(latest.payload.recent).toHaveLength(2);
    const detail = await call(harness, 'get_workflow_run', { workflow_id: 'wf_daily', run_id: 'wfr_0001' });
    expect(detail.payload.run.status).toBe('succeeded');
    expect(detail.payload.events).toHaveLength(2);
  });
});

describe('read — data', () => {
  it('read_bucket_file reads a text file, and truncates at max_bytes', async () => {
    const full = await call(harness, 'read_bucket_file', {
      bucket_id: 'bkt_conso',
      path: '/raw/eco2mix-2026-09.csv',
    });
    expect(full.payload.content.split('\n')[0]).toBe('code_insee_region;date;consommation_mw;eolien');
    const cut = await call(harness, 'read_bucket_file', {
      bucket_id: 'bkt_conso',
      path: '/README.md',
      max_bytes: 10,
    });
    expect(cut.payload).toMatchObject({ truncated: true, returned_bytes: 10 });
  });

  it('read_bucket_file refuses a path with `..` before any call', async () => {
    const result = await harness.client.callTool({
      name: 'read_bucket_file',
      arguments: { bucket_id: 'bkt_conso', path: '/raw/../../secret' },
    });
    expect(result.isError).toBe(true);
  });

  it('get_table returns the metadata of a catalog table', async () => {
    const { payload } = await call(harness, 'get_table', {
      layer: 'bronze',
      database: 'eco2mix',
      table: 'conso_regionale',
    });
    expect(payload.table).toMatchObject({ format: 'iceberg', technical_name: 'conso_regionale' });
  });

  it('list_datawarehouses returns neither login nor password', async () => {
    const { payload } = await call(harness, 'list_datawarehouses');
    expect(payload.datawarehouses[0]).toMatchObject({ id: 'dwh_trino', type: 'trino', status: 'running' });
    expect(payload.datawarehouses[0].password).toBeUndefined();
    expect(payload.datawarehouses[0].username).toBeUndefined();
  });

  it('get_datawarehouse and its tables, without a password even in the options', async () => {
    const { payload } = await call(harness, 'get_datawarehouse', {
      datawarehouse_id: 'dwh_trino',
      include_tables: true,
    });
    expect(payload.datawarehouse.options).toEqual({ type: 'trino' });
    expect(payload.tables.map((table: { name: string }) => table.name)).toContain('conso_regionale');
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.warehousePassword);
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.optionsPassword);
  });

  it('verify_lowcode: valid, or refused with the engine’s reason (without isError)', async () => {
    const valid = await call(harness, 'verify_lowcode', { dag: DAG, language: 'pandas' });
    expect(valid.payload).toEqual({ valid: true, language: 'pandas' });
    expect(fakeExtra.lastCodeRequest()).toMatchObject({ action: 'verify', destination: 'pandas', dag: DAG });
    const invalid = await call(harness, 'verify_lowcode', {
      dag: { tasks: [{ id: 'x', type: 'unknown' }] },
      language: 'pyspark',
    });
    expect(invalid.isError).toBe(false);
    expect(invalid.payload).toMatchObject({ valid: false, code: 'INVALID_DEFINITION' });
    expect(invalid.payload.reason).toContain('unknown');
  });

  it('verify_lowcode refuses a DAG without `tasks` before any call', async () => {
    const { payload, isError } = await call(harness, 'verify_lowcode', {
      dag: { nodes: [] },
      language: 'pandas',
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain('dag.tasks');
    expect(fakeExtra.lastCodeRequest()).toBeUndefined();
  });

  it('generate_lowcode_code returns the files of the archive, in clear', async () => {
    const { payload } = await call(harness, 'generate_lowcode_code', { dag: DAG, language: 'pandas' });
    expect(payload.archive).toBe('etl_code_archive.zip');
    expect(payload.files.map((file: { name: string }) => file.name)).toEqual(['main.py', 'requirements.txt']);
    expect(payload.files[0].content).toContain('import pandas');
  });

  it('generate_lowcode_code: a 501 feature_disabled is returned as such', async () => {
    fake.disable('downloadCode');
    const { payload, isError } = await call(harness, 'generate_lowcode_code', {
      dag: DAG,
      language: 'pyspark',
    });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ kind: 'feature_disabled', status: 501 });
    expect(payload.hint).toBeTruthy();
  });
});

describe('read — platform', () => {
  it('list_workspaces paginates the workspaces', async () => {
    const { payload } = await call(harness, 'list_workspaces', { page: 0, size: 10 });
    expect(payload).toMatchObject({ total: 1, page: 0, size: 10 });
    expect(payload.workspaces[0]).toMatchObject({ id: 'wks_jupyter', type: 'jupyter', status: 'running' });
  });

  it('get_workspace and its last log lines', async () => {
    const { payload } = await call(harness, 'get_workspace', {
      workspace_id: 'wks_jupyter',
      include_logs: true,
      log_limit: 5,
    });
    expect(payload.workspace.public_url).toContain('https://');
    expect(payload.logs).toHaveLength(5);
    expect(payload.logs_truncated).toBe(true);
    expect(payload.logs[4].message).toBe('jupyter line 150');
  });

  it('list_experiments filters by name', async () => {
    const { payload } = await call(harness, 'list_experiments', {
      project_id: FAKE_PROJECT,
      name: 'prevision',
    });
    expect(payload.experiments.map((experiment: { id: string }) => experiment.id)).toEqual(['exp_prev']);
  });

  it('get_experiment returns the experiment and the metrics of all its runs', async () => {
    const { payload, isError } = await call(harness, 'get_experiment', {
      project_id: FAKE_PROJECT,
      experiment_id: 'exp_prev',
    });
    expect(isError).toBe(false);
    expect(payload.experiment).toMatchObject({ id: 'exp_prev', name: 'prevision-conso' });
    expect(payload.metrics.map((metric: { run_id: string }) => metric.run_id)).toEqual([
      'exr_xgb',
      'exr_lin',
    ]);
    const missing = await call(harness, 'get_experiment', {
      project_id: FAKE_PROJECT,
      experiment_id: 'exp_x',
    });
    expect(missing.payload.kind).toBe('not_found');
  });

  it('list_experiment_runs returns the runs of an experiment', async () => {
    const { payload } = await call(harness, 'list_experiment_runs', {
      project_id: FAKE_PROJECT,
      experiment_id: 'exp_prev',
    });
    expect(payload.runs.map((run: { name: string }) => run.name)).toEqual(['xgboost', 'lineaire']);
  });

  it('get_experiment_run returns metrics and parameters', async () => {
    const { payload } = await call(harness, 'get_experiment_run', {
      project_id: FAKE_PROJECT,
      experiment_id: 'exp_prev',
      run_id: 'exr_xgb',
    });
    expect(payload.run.status).toBe('FINISHED');
    expect(payload.metrics.find((metric: { key: string }) => metric.key === 'rmse').value).toBe(412.3);
    expect(payload.params).toContainEqual({ key: 'max_depth', value: 6 });
  });

  it('list_models: the models, then the versions of a model', async () => {
    const models = await call(harness, 'list_models');
    expect(models.payload.models[0].id).toBe('mdl_prev');
    const versions = await call(harness, 'list_models', { model_id: 'mdl_prev' });
    expect(versions.payload.versions.map((version: { name: string }) => version.name)).toEqual(['1', '2']);
  });

  it('list_libraries returns the keys usable as code_key', async () => {
    const { payload } = await call(harness, 'list_libraries');
    expect(payload.libraries[0]).toMatchObject({ key: 'lib_seed', filename: 'ingest.py' });
    const filtered = await call(harness, 'list_libraries', { ids: ['missing'] });
    expect(filtered.payload.total).toBe(0);
  });

  it('list_secrets returns the NAMES, never the value', async () => {
    const { payload } = await call(harness, 'list_secrets');
    expect(payload.secrets).toEqual([
      { id: 'sec_s3', name: 's3-conso', description: 'Access to the raw bucket' },
    ]);
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.secretValue);
  });

  it('list_infrastructures does not return the kubeconfig, only the target type', async () => {
    const { payload } = await call(harness, 'list_infrastructures');
    expect(payload.infrastructures[0]).toMatchObject({ id: 'inf_k3d', target_type: 'kubernetes' });
    expect(JSON.stringify(payload)).not.toContain('kubeconfig');
    expect(JSON.stringify(payload)).not.toContain('apiVersion');
  });

  it('list_runtimes: the runtimes without their Dockerfile, then the versions', async () => {
    const runtimes = await call(harness, 'list_runtimes');
    expect(runtimes.payload.runtimes[0]).toEqual({
      id: 'rt_python',
      name: 'Python 3.12',
      technical_name: 'python',
      status: 'ready',
      enabled: true,
    });
    const versions = await call(harness, 'list_runtimes', { runtime_id: 'rt_python' });
    expect(versions.payload.versions[0].name).toBe('3.12.7');
  });

  it('list_instance_types returns the sizing reference data', async () => {
    const { payload } = await call(harness, 'list_instance_types');
    expect(payload.instance_types.map((type: { id: string }) => type.id)).toContain('standard-2');
  });

  it('list_instance_types returns the guardrail’s price per minute, and null (never 0) without a price', async () => {
    const { payload } = await call(harness, 'list_instance_types');
    const byId = Object.fromEntries(
      payload.instance_types.map((type: { id: string }) => [type.id, type]),
    ) as Record<string, { price_per_minute: number | null; price_currency: string | null }>;
    expect(byId['standard-2']).toMatchObject({ price_per_minute: 0.0023148148, price_currency: 'EUR' });
    expect(byId['standard-4']).toMatchObject({ price_per_minute: null, price_currency: null });
    expect(payload.pricing).toMatchObject({
      unit: 'per instance per minute',
      vat: 'excluded',
      worst_case: 'price_per_minute × instances × max minutes',
    });
    expect(payload.pricing.null_price).toContain('AGENT_RUN_COST_UNKNOWN');
  });

  it('list_instance_types says how to compute the worst case, and what a null price means', async () => {
    const tools = await harness.client.listTools();
    const tool = tools.tools.find((candidate) => candidate.name === 'list_instance_types');
    expect(tool?.description).toContain('price_per_minute × instances');
    expect(tool?.description).toContain('excluding VAT');
    expect(tool?.description).toContain('AGENT_RUN_COST_UNKNOWN');
  });

  it('list_quotas computes what remains', async () => {
    const { payload } = await call(harness, 'list_quotas');
    expect(payload.quotas[0]).toMatchObject({ key: 'workspaces.max', limit: 3, current: 1, remaining: 2 });
  });

  it('list_usages totals the quantities by type', async () => {
    const { payload } = await call(harness, 'list_usages', { from: '2026-09-01', to: '2026-09-30' });
    expect(payload.quantity_by_type).toEqual({ INSTANCE: 15.5, EGRESS: 1.2 });
  });

  it('list_usages and get_costs of a project send for=project&project=<id>, never for=<id>', async () => {
    const queries = await capturedQueries(async () => {
      const usages = await call(harness, 'list_usages', { for: FAKE_PROJECT });
      expect(usages.isError, JSON.stringify(usages.payload)).toBe(false);
      expect(usages.payload).toMatchObject({ scope: FAKE_PROJECT, quantity_by_type: { INSTANCE: 12.5 } });
      const costs = await call(harness, 'get_costs', { for: FAKE_PROJECT, from: '2026-09-01' });
      expect(costs.isError, JSON.stringify(costs.payload)).toBe(false);
      expect(costs.payload).toMatchObject({ scope: FAKE_PROJECT, amount: 412.2, currency: 'EUR' });
    });
    expect(queries['/usages']).toEqual({ for: 'project', project: FAKE_PROJECT });
    expect(queries['/costs']).toEqual({ from: '2026-09-01', for: 'project', project: FAKE_PROJECT });
  });

  it('without a project, list_usages and get_costs send no for (tenant dimension)', async () => {
    const queries = await capturedQueries(async () => {
      await call(harness, 'list_usages');
      await call(harness, 'get_costs');
    });
    expect(queries['/usages']).toEqual({});
    expect(queries['/costs']).toEqual({});
  });

  it('the fake refuses like the backend the old form for=<id> (400 WRONG_TYPE_PARAMETER) and for=project without project', () => {
    const request = (path: string, query: string) => ({
      method: 'GET',
      path,
      query: new URLSearchParams(query),
      headers: { 'x-tenant': FAKE_TENANT, authorization: 'Bearer x' },
      body: undefined,
    });
    for (const path of ['/costs', '/usages']) {
      const legacy = handleApi(request(path, `for=${FAKE_PROJECT}`));
      expect(legacy.status, path).toBe(400);
      expect(legacy.body).toMatchObject({ code: 'WRONG_TYPE_PARAMETER' });
      const missing = handleApi(request(path, 'for=project'));
      expect(missing.status, path).toBe(400);
      expect(missing.body).toMatchObject({ code: 'MISSING_PARAMETER' });
      expect(handleApi(request(path, `for=project&project=${FAKE_PROJECT}`)).status, path).toBe(200);
    }
  });

  it('list_usages refuses a date that is not ISO 8601', async () => {
    const result = await harness.client.callTool({ name: 'list_usages', arguments: { from: 'hier' } });
    expect(result.isError).toBe(true);
  });

  it('list_activity: the audit, newest first, without password', async () => {
    const { payload } = await call(harness, 'list_activity');
    expect(payload.kind).toBe('audit');
    expect(payload.entries[0].created).toBe('2026-09-24T08:00:00Z');
    expect(payload.entries[0].user).toEqual({ id: 'usr_camille', username: 'camille' });
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.auditPassword);
  });

  it('list_activity / list_audit_actions without /audit/read (9a9b9a95): forbidden, and the hint names the role', async () => {
    const refusal = () =>
      HttpResponse.json(
        {
          code: 'UNAUTHORIZED',
          message: 'You need at one of the following action: /tenant/admin, /audit/read',
        },
        { status: 403, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
      );
    msw.use(http.get(/\/auditlogs$/u, refusal), http.get(/\/audit\/actions$/u, refusal));
    for (const tool of ['list_activity', 'list_audit_actions']) {
      const { payload, isError } = await call(harness, tool);
      expect(isError).toBe(true);
      expect(payload.kind).toBe('forbidden');
      expect(payload.status).toBe(403);
      expect(payload.code).toBe('UNAUTHORIZED');
      expect(payload.hint).toContain('/audit/read');
      expect(payload.hint).not.toContain('per-project RBAC');
    }
  });

  it('list_usages / get_costs without /tenant/admin: forbidden, and the hint names the role and the per-project route', async () => {
    const refusal = () =>
      HttpResponse.json(
        { code: 'UNAUTHORIZED', message: 'You need at one of the following action: /tenant/admin' },
        { status: 403, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
      );
    msw.use(http.get(/\/usages$/u, refusal), http.get(/\/costs$/u, refusal));
    for (const tool of ['list_usages', 'get_costs']) {
      const { payload, isError } = await call(harness, tool);
      expect(isError).toBe(true);
      expect(payload.kind).toBe('forbidden');
      expect(payload.hint).toContain('/tenant/admin');
      expect(payload.hint).toContain('`for`');
      expect(payload.hint).not.toContain('per-project RBAC');
    }
  });

  it('list_audit_actions: the action log, newest first, paginated by X-Cursor, without IP', async () => {
    const first = await call(harness, 'list_audit_actions', { limit: 2 });
    expect(first.isError).toBe(false);
    expect(first.payload.returned).toBe(2);
    expect(first.payload.entries[0]).toMatchObject({
      principal_type: 'CLIENT',
      action: '/job/create',
      result: 'DENIED',
      http_status: 403,
    });
    expect(first.payload.entries[0].ip).toBeUndefined();
    expect(first.payload.next_cursor).toBe('2');
    const second = await call(harness, 'list_audit_actions', { limit: 2, cursor: first.payload.next_cursor });
    expect(second.payload.entries.map((entry: { id: string }) => entry.id)).toEqual(['aud_0001', 'aud_0000']);
    expect(second.payload.next_cursor).toBeNull();
  });

  it('list_audit_actions filters by actor and by kind (F8.10), API side, and returns actor and kind', async () => {
    const queries = await capturedQueries(async () => {
      const reads = await call(harness, 'list_audit_actions', { actor: 'HUMAN', kind: 'READ' });
      expect(reads.isError).toBe(false);
      expect(reads.payload.entries).toEqual([
        expect.objectContaining({ id: 'aud_0000', actor: 'HUMAN', kind: 'READ', method: 'GET' }),
      ]);
      expect(reads.payload.entries[0].ip).toBeUndefined();
    });
    expect(queries['/audit/actions']).toMatchObject({ actor: 'HUMAN', kind: 'READ', limit: '50' });
    const agentWrites = await call(harness, 'list_audit_actions', { actor: 'AGENT', kind: 'WRITE' });
    expect(agentWrites.payload.entries.map((entry: { id: string }) => entry.id)).toEqual([
      'aud_0003',
      'aud_0002',
    ]);
    expect(agentWrites.payload.entries[0]).toMatchObject({ actor: 'AGENT', kind: 'WRITE' });
  });

  it('list_audit_actions refuses an actor or kind outside the contract, before any call', async () => {
    for (const args of [{ actor: 'ROBOT' }, { kind: 'DELETE' }]) {
      const result = await harness.client.callTool({ name: 'list_audit_actions', arguments: args });
      expect(result.isError).toBe(true);
      expect(JSON.stringify(result.content)).toContain('Input validation error');
    }
  });

  it('export_audit_actions: the whole period in one call, counted, truncated at limit, without IP', async () => {
    const queries = await capturedQueries(async () => {
      const { payload, isError } = await call(harness, 'export_audit_actions', { limit: 2 });
      expect(isError).toBe(false);
      expect(payload).toMatchObject({
        total: 4,
        returned: 2,
        truncated: true,
        server_capped: false,
        by_result: { ALLOWED: 3, DENIED: 1 },
        by_actor: { AGENT: 2, HUMAN: 2 },
        by_kind: { WRITE: 3, READ: 1 },
      });
      expect(payload.entries.map((entry: { id: string }) => entry.id)).toEqual(['aud_0003', 'aud_0002']);
      expect(payload.entries[0]).toMatchObject({ actor: 'AGENT', kind: 'WRITE', result: 'DENIED' });
      expect(JSON.stringify(payload)).not.toContain('10.0.0.');
    });
    // The format is requested explicitly: without it, the backend chooses according to the Accept.
    expect(queries['/audit/actions/export']).toEqual({ format: 'json' });
  });

  it('export_audit_actions passes the same filters as list_audit_actions (without cursor or limit)', async () => {
    const queries = await capturedQueries(async () => {
      const { payload } = await call(harness, 'export_audit_actions', {
        from: '2026-09-30T08:00:00Z',
        to: '2026-10-01T00:00:00Z',
        principal_type: 'CLIENT',
        result: 'ALLOWED',
        actor: 'AGENT',
        kind: 'WRITE',
      });
      expect(payload).toMatchObject({ total: 1, returned: 1, truncated: false });
      expect(payload.entries[0].id).toBe('aud_0002');
    });
    expect(queries['/audit/actions/export']).toEqual({
      from: '2026-09-30T08:00:00Z',
      to: '2026-10-01T00:00:00Z',
      principal_type: 'CLIENT',
      result: 'ALLOWED',
      actor: 'AGENT',
      kind: 'WRITE',
      format: 'json',
    });
  });

  it('export_audit_actions: the default limit is 500, and 2000 at most (refusal before the network)', async () => {
    const all = await call(harness, 'export_audit_actions');
    expect(all.payload).toMatchObject({ total: 4, returned: 4, truncated: false });
    const result = await harness.client.callTool({
      name: 'export_audit_actions',
      arguments: { limit: 2001 },
    });
    expect(result.isError).toBe(true);
  });

  it('export_audit_actions: an agent limited to one project exports only that project, and no other', async () => {
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: FAKE_PROJECT,
          },
        ]),
      }),
    );
    exercised.add('export_audit_actions');
    const own = await restricted.call('export_audit_actions');
    expect(own.payload).toMatchObject({ project_id: FAKE_PROJECT, total: 3 });
    const other = await restricted.call('export_audit_actions', { project_id: 'prj_meteo' });
    expect(other.payload.kind).toBe('out_of_scope');
    await restricted.close();
  });

  it('export_audit_actions without /audit/read: forbidden, and the hint names the role', async () => {
    fake.respond('exportAuditActions', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: {
        code: 'UNAUTHORIZED',
        message: 'You need at one of the following action: /tenant/admin, /audit/read',
      },
    });
    const { payload, isError } = await call(harness, 'export_audit_actions');
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ status: 403, kind: 'forbidden', code: 'UNAUTHORIZED' });
    expect(payload.hint).toContain('/audit/read');
  });

  it('get_costs_by_project: each project, most expensive first, null for usage without a project', async () => {
    const queries = await capturedQueries(async () => {
      const { payload, isError } = await call(harness, 'get_costs_by_project', {
        from: '2026-09-01T00:00:00Z',
        to: '2026-10-01T00:00:00Z',
      });
      expect(isError).toBe(false);
      expect(payload.total).toBe(3);
      expect(payload.projects[0]).toEqual({
        project_id: 'prj_conso',
        amount: 412.2,
        currency: 'EUR',
        by_type: { INSTANCE: 400.2, EGRESS: 12 },
        unpriced: [],
      });
      expect(payload.projects[1].unpriced).toEqual(['INSTANCE/gpu-a100']);
      expect(payload.projects[2]).toMatchObject({ project_id: null, amount: 3 });
    });
    expect(queries['/costs/projects']).toEqual({ from: '2026-09-01T00:00:00Z', to: '2026-10-01T00:00:00Z' });
  });

  it('get_costs_by_project: an amount returned as a string (BigDecimal) is read as a number', async () => {
    fake.respond('getCostsByProject', {
      status: 200,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.costs+json' },
      body: [{ project_id: 'prj_conso', amount: '50.00', currency: 'EUR', by_type: { INSTANCE: '40' } }],
    });
    const { payload } = await call(harness, 'get_costs_by_project');
    expect(payload.projects).toEqual([
      { project_id: 'prj_conso', amount: 50, currency: 'EUR', by_type: { INSTANCE: 40 }, unpriced: [] },
    ]);
  });

  it('get_costs_by_project: the utilization rate (ADR 0089) when the API carries it; unknown = null, never 0', async () => {
    fake.respond('getCostsByProject', {
      status: 200,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.costs+json' },
      body: [
        {
          project_id: 'prj_conso',
          amount: 10,
          currency: 'EUR',
          cpu_allocated_core_hours: 120,
          cpu_used_core_hours: 18,
          cpu_utilization: 0.25,
          memory_allocated_gb_hours: 480,
          memory_used_gb_hours: 300,
          memory_utilization: 0.7,
          utilization_coverage: 0.6,
        },
        { project_id: 'prj_meteo', amount: 2, cpu_allocated_core_hours: '4.000', utilization_coverage: 0 },
        { project_id: 'prj_egress', amount: 1, by_type: { EGRESS: 1 } },
      ],
    });
    const { payload } = await call(harness, 'get_costs_by_project');
    expect(payload.projects[0]).toMatchObject({
      cpu_allocated_core_hours: 120,
      cpu_used_core_hours: 18,
      cpu_utilization: 0.25,
      memory_utilization: 0.7,
      utilization_coverage: 0.6,
    });
    expect(payload.projects[1]).toMatchObject({
      cpu_allocated_core_hours: 4,
      cpu_used_core_hours: null,
      cpu_utilization: null,
      utilization_coverage: 0,
    });
    expect(payload.projects[2]).not.toHaveProperty('cpu_utilization');
  });

  it('get_costs_by_project: an agent limited to one project sees only the row of that project', async () => {
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: FAKE_PROJECT,
          },
        ]),
      }),
    );
    exercised.add('get_costs_by_project');
    const { payload } = await restricted.call('get_costs_by_project');
    expect(payload.restricted_to_project).toBe(FAKE_PROJECT);
    expect(payload.projects.map((cost: { project_id: string }) => cost.project_id)).toEqual([FAKE_PROJECT]);
    await restricted.close();
  });

  it('get_costs_by_project without /tenant/admin: forbidden, and the hint points to get_costs by project', async () => {
    fake.respond('getCostsByProject', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNAUTHORIZED', message: 'You need at one of the following action: /tenant/admin' },
    });
    const { payload, isError } = await call(harness, 'get_costs_by_project');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('forbidden');
    expect(payload.hint).toContain('/tenant/admin');
    expect(payload.hint).toContain('get_costs');
  });

  it('list_identity_providers: the configuration of each provider, NEVER its secret', async () => {
    const { payload, isError } = await call(harness, 'list_identity_providers');
    expect(isError).toBe(false);
    expect(payload.total).toBe(2);
    expect(payload.identity_providers[0]).toEqual({
      id: 'idp_entra',
      name: 'entra-id',
      type: 'oidc',
      client_id: 'graal-energie-demo',
      description: 'Group directory',
      metadata: {
        discovery_url: 'https://login.example.test/energie/v2.0/.well-known/openid-configuration',
        default_scope: 'openid profile email',
      },
      created: '2026-10-10T08:00:00Z',
      updated: '2026-10-10T08:00:00Z',
    });
    const ad = payload.identity_providers[1];
    expect(ad).toMatchObject({
      type: 'active-directory',
      client_id: 'CN=graal-bind,OU=Services,DC=energie,DC=test',
    });
    expect(ad.metadata.users_dn).toBe('OU=Users,DC=energie,DC=test');
    // Projection: `client_secret` is not copied; safety net: a secret key in `metadata` is masked.
    for (const provider of payload.identity_providers) expect(provider).not.toHaveProperty('client_secret');
    expect(ad.metadata.bind_credential).toBe('[redacted]');
    const text = JSON.stringify(payload);
    expect(text).not.toContain(PLANTED_SECRETS.identityProviderSecret);
    expect(text).not.toContain(PLANTED_SECRETS.bindCredential);
  });

  it('get_mfa_policy: the two-factor policy read back from the realm (F8.8)', async () => {
    const { payload, isError } = await call(harness, 'get_mfa_policy');
    expect(isError).toBe(false);
    expect(payload).toEqual({ policy: 'ADMINS', method: 'OTP', administrators: 2 });
  });

  it('get_secret_store (ADR 0095): where the values live, the NAMES of the credentials, never their values', async () => {
    const { payload, isError } = await call(harness, 'get_secret_store');
    expect(isError).toBe(false);
    expect(payload).toMatchObject({
      provider: 'azure-key-vault',
      writes: 'external',
      credentials_set: ['client_secret'],
      values: { database: 1, external: 4 },
    });
    // The fake ALSO returns `credentials` (worst case): the projection does not copy it.
    expect(payload).not.toHaveProperty('credentials');
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.secretStoreCredential);
  });

  it('check_secret_store (ADR 0095): ok, or the explicit code of the failure', async () => {
    const { payload, isError } = await call(harness, 'check_secret_store');
    expect(isError).toBe(false);
    expect(payload).toEqual({ ok: true, provider: 'azure-key-vault', duration_ms: 84 });
    fake.respond('checkSecretStore', {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
      body: { ok: false, provider: 'azure-key-vault', code: 'SECRET_STORE_DENIED', message: 'denied (403)' },
    });
    const denied = await call(harness, 'check_secret_store');
    expect(denied.payload).toMatchObject({ ok: false, code: 'SECRET_STORE_DENIED' });
  });

  it('kerberos_client_config (ADR 0114, KG2e): the workstation configuration, never a key or certificate', async () => {
    const { payload, isError } = await call(harness, 'kerberos_client_config');
    expect(isError).toBe(false);
    expect(payload).toEqual({
      realm: 'ENERGIE-DEMO.GRAAL',
      principal: 'camille.martin@ENERGIE-DEMO.GRAAL',
      kdc: 'graal-kdc.graal-kerberos.svc.cluster.local:88',
      ca_pem: 'realm-pkinit-public-anchor',
      krb5_conf: expect.stringContaining('pkinit_anchors = FILE:@GRAAL_PKINIT_ANCHORS@'),
    });
    const text = JSON.stringify(payload);
    expect(text).not.toContain('pkinit-private-key-must-not-leak');
    expect(text).not.toContain(PLANTED_SECRETS.kerberosCertificate);
  });

  it('safety net (review of 2026-11-09): a PEM private key is masked by its value, keytab and root_secret_id by their name', () => {
    const key = PLANTED_SECRETS.kerberosPrivateKey;
    expect(
      redactSecrets({
        ca_pem: 'public-anchor',
        anything: key,
        nested: [{ note: key }],
        keytab: 'BQIAAA',
        root_secret_id: 'sec_1',
      }),
    ).toEqual({
      ca_pem: 'public-anchor',
      anything: REDACTED,
      nested: [{ note: REDACTED }],
      keytab: REDACTED,
      root_secret_id: REDACTED,
    });
  });

  it('kerberos_client_config under an agent token: forbidden, the hint sends the user back to their workstation', async () => {
    fake.respond('getKerberosClientConfig', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNAUTHORIZED', message: 'Unauthorized' },
    });
    const { payload, isError } = await call(harness, 'kerberos_client_config');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('forbidden');
    expect(payload.hint).toContain('graal kinit');
  });

  it('kerberos_client_config, tickets via SSO closed: explicit 409, the hint says who opens them', async () => {
    fake.respond('getKerberosClientConfig', {
      status: 409,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'KERBEROS_SSO_USERS_DISABLED', message: 'sso_users is false' },
    });
    const { payload, isError } = await call(harness, 'kerberos_client_config');
    expect(isError).toBe(true);
    expect(payload.code).toBe('KERBEROS_SSO_USERS_DISABLED');
    expect(payload.hint).toContain('Settings > Kerberos');
  });

  it('kerberos_kdc_status (ADR 0114, KG2e): the KDC state, never the identifier of its root key', async () => {
    const { payload, isError } = await call(harness, 'kerberos_kdc_status');
    expect(isError).toBe(false);
    expect(payload).toEqual({
      realm: 'ENERGIE-DEMO.GRAAL',
      state: 'running',
      sso_users: true,
      infrastructure_id: 'inf_kerberos',
      host: 'graal-kdc.graal-kerberos.svc.cluster.local',
      port: 88,
      created: '2026-11-08T08:00:00Z',
    });
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.kerberosRootSecret);
    fake.respond('getManagedKdc', {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
      body: { realm: 'ENERGIE-DEMO.GRAAL', state: 'starting' },
    });
    // `sso_users` absent = false (contract): the agent does not have to guess it.
    expect((await call(harness, 'kerberos_kdc_status')).payload.sso_users).toBe(false);
    fake.respond('getManagedKdc', {
      status: 404,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'KERBEROS_KDC_NOT_FOUND', message: 'The tenant has no managed Kerberos KDC' },
    });
    const missing = await call(harness, 'kerberos_kdc_status');
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'KERBEROS_KDC_NOT_FOUND' });
  });

  /** The 501 that graal-api returns as long as lot K2 is not served (`FeatureDisabledException#getError`). */
  const k2Disabled = (feature: string) => ({
    status: 501,
    headers: { 'Content-Type': 'application/json' },
    body: {
      code: 'feature_disabled',
      message: `The "${feature}" feature is not enabled on this installation.`,
    },
  });

  it('list_kerberos_realms (ADR 0114, K2): name, KDC, enctypes, managed or declared — nothing else', async () => {
    const { payload, isError } = await call(harness, 'list_kerberos_realms');
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toEqual({
      total: 3,
      realms: [
        {
          id: 'krb_ad',
          name: 'AD.ACME.FR',
          kdcs: ['dc1.ad.acme.fr', 'dc2.ad.acme.fr:88'],
          enctypes: ['aes256-cts-hmac-sha1-96'],
          managed: false,
        },
        // `enctypes` absent: the contract default, told to the agent.
        {
          id: 'krb_mit',
          name: 'MIT.ACME.FR',
          kdcs: ['kdc.mit.acme.fr'],
          enctypes: ['aes256-cts-hmac-sha1-96', 'aes128-cts-hmac-sha1-96'],
          managed: false,
        },
        {
          id: 'kdc_energie',
          name: 'ENERGIE-DEMO.GRAAL',
          kdcs: ['graal-kdc.graal-kerberos.svc.cluster.local:88'],
          enctypes: ['aes256-cts-hmac-sha1-96', 'aes128-cts-hmac-sha1-96'],
          managed: true,
        },
      ],
    });
  });

  it('list_kerberos_realms: the 501 of the unserved lot K2 is an EXPLICIT error, without retry', async () => {
    fake.respond('findKerberosRealms', k2Disabled('kerberos.realms'));
    const { payload, isError } = await call(harness, 'list_kerberos_realms');
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ kind: 'feature_disabled', status: 501, code: 'feature_disabled' });
    expect(payload.message).toContain('kerberos.realms');
    expect(payload.hint).toContain('reason kerberos.realms');
    expect(payload.hint).toContain('do not retry');
  });

  it('list_kerberos_identities (ADR 0114, K2): name, principal, realm, source, kvno, expiry, state — never where the key lives', async () => {
    const { payload, isError } = await call(harness, 'list_kerberos_identities', {
      project_id: FAKE_PROJECT,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.project_id).toBe(FAKE_PROJECT);
    expect(payload.total).toBe(4);
    const identities = payload.identities as Array<Record<string, unknown>>;
    for (const identity of identities) {
      expect(Object.keys(identity).sort()).toEqual(
        ['expires_at', 'id', 'kvno', 'name', 'principal', 'realm', 'source', 'state'].sort(),
      );
    }
    expect(
      identities.map((identity) => [
        identity['name'],
        identity['realm'],
        identity['source'],
        identity['state'],
      ]),
    ).toEqual([
      ['svc-graal', 'AD.ACME.FR', 'keytab', 'valid'],
      ['svc-password', 'AD.ACME.FR', 'password', 'expiring_soon'],
      ['hdfs-client', 'MIT.ACME.FR', 'cluster-secret', 'expired'],
      ['run', 'ENERGIE-DEMO.GRAAL', 'managed', 'no_expiry_declared'],
    ]);
    expect(identities[0]).toMatchObject({ id: 'kid_svc', principal: 'svc-graal@AD.ACME.FR', kvno: 3 });
    expect(identities[3]).toMatchObject({ kvno: null, expires_at: null });
    const text = JSON.stringify(payload);
    for (const planted of [
      PLANTED_SECRETS.kerberosIdentitySecretId,
      PLANTED_SECRETS.kerberosClusterSecretName,
      PLANTED_SECRETS.kerberosClusterSecretKey,
    ])
      expect(text).not.toContain(planted);
    for (const absent of ['secret_id', 'secret_name', 'secret_key', 'infrastructure_id', 'realm_id', 'owner'])
      expect(text).not.toContain(`"${absent}"`);
  });

  it('list_kerberos_identities: explicit 501, 403 and 404 explained, project guard before the network', async () => {
    fake.respond('findKerberosIdentities', k2Disabled('kerberos.identities'));
    const disabled = await call(harness, 'list_kerberos_identities', { project_id: FAKE_PROJECT });
    expect(disabled.isError).toBe(true);
    expect(disabled.payload).toMatchObject({ kind: 'feature_disabled', status: 501 });
    expect(disabled.payload.hint).toContain('reason kerberos.identities');
    fake.respond('findKerberosIdentities', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNAUTHORIZED', message: 'Unauthorized' },
    });
    const denied = await call(harness, 'list_kerberos_identities', { project_id: FAKE_PROJECT });
    expect(denied.payload.kind).toBe('forbidden');
    expect(denied.payload.hint).toContain('/project/read');
    fake.reset();
    const missing = await call(harness, 'list_kerberos_identities', { project_id: 'prj_absent' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'PROJECT_NOT_FOUND' });
    const restricted = await restrictedTo('prj_meteo');
    try {
      const { payload } = await restricted.call('list_kerberos_identities', { project_id: FAKE_PROJECT });
      expect(payload.kind).toBe('out_of_scope');
    } finally {
      await restricted.close();
    }
  });

  it('get_mfa_policy without /tenant/admin: forbidden, the hint names the role', async () => {
    fake.respond('getMfaPolicy', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNAUTHORIZED', message: 'You need at one of the following action: /tenant/admin' },
    });
    const { payload, isError } = await call(harness, 'get_mfa_policy');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('forbidden');
  });

  it('list_audit_actions filters by caller type and by result, API side', async () => {
    const { payload } = await call(harness, 'list_audit_actions', {
      principal_type: 'CLIENT',
      result: 'ALLOWED',
    });
    expect(payload.entries.map((entry: { id: string }) => entry.id)).toEqual(['aud_0002']);
  });

  it('list_audit_actions: an agent limited to one project reads only that project, and no other', async () => {
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: FAKE_PROJECT,
          },
        ]),
      }),
    );
    exercised.add('list_audit_actions');
    const own = await restricted.call('list_audit_actions');
    expect(own.payload.project_id).toBe(FAKE_PROJECT);
    expect(
      own.payload.entries.every((entry: { project_id: string }) => entry.project_id === FAKE_PROJECT),
    ).toBe(true);
    const other = await restricted.call('list_audit_actions', { project_id: 'prj_meteo' });
    expect(other.payload.kind).toBe('out_of_scope');
    await restricted.close();
  });

  it('list_audit_actions without the /audit/read role: the backend refusal is returned as is', async () => {
    fake.respond('findAuditActions', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNAUTHORIZED', message: 'Not authorized' },
    });
    const { payload, isError } = await call(harness, 'list_audit_actions');
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ status: 403, kind: 'forbidden', code: 'UNAUTHORIZED' });
  });

  it('list_activity notifications: a machine token is refused by the backend, and it is said', async () => {
    const { payload, isError } = await call(harness, 'list_activity', { kind: 'notifications' });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ status: 403, kind: 'forbidden', code: 'UNAUTHORIZED' });
  });
});

describe('writes', () => {
  it('rerun_run reruns with the infrastructure and parameters of the source run', async () => {
    const first = await call(harness, 'run_job', { job_id: 'job_1a7e', parameters: ['--region', '44'] });
    const { payload } = await call(harness, 'rerun_run', {
      job_id: 'job_1a7e',
      run_id: first.payload.run_id,
    });
    expect(payload.run_id).not.toBe(first.payload.run_id);
    expect(payload.run.parameters).toEqual(['--region', '44']);
    expect(payload.infrastructure_id).toBe('inf_k3d');
    expect(payload.notified).toBe(true);
    expect(fake.notifications().at(-1)?.['vars']).toMatchObject({ action: 'rerun_run', actor: 'agent-mcp' });
  });

  it('run_workflow carries the project and infrastructure in the run', async () => {
    const { payload } = await call(harness, 'run_workflow', { workflow_id: 'wf_daily' });
    expect(payload.run).toMatchObject({
      workflow_id: 'wf_daily',
      project_id: FAKE_PROJECT,
      infrastructure_id: 'inf_k3d',
    });
    expect(payload.run.parameters).toBeUndefined();
    expect(payload.notified).toBe(true);
  });

  it('run_workflow passes the parameters as "name=value", object or list, and refuses a secret name before the network', async () => {
    const asObject = await call(harness, 'run_workflow', {
      workflow_id: 'wf_daily',
      parameters: { region: '44', full: true, depth: 3 },
    });
    expect(asObject.payload.run.parameters).toEqual(['region=44', 'full=true', 'depth=3']);
    const asList = await call(harness, 'run_workflow', {
      workflow_id: 'wf_daily',
      parameters: ['region=11'],
    });
    expect(asList.payload.run.parameters).toEqual(['region=11']);
    const before = fakeExtra.workflowRuns().length;
    for (const parameters of [{ api_token: 'x' }, ['region'], { '1bad': 'x' }]) {
      const refused = await call(harness, 'run_workflow', { workflow_id: 'wf_daily', parameters });
      expect(refused.payload.kind, JSON.stringify(parameters)).toBe('precondition_failed');
    }
    expect(fakeExtra.workflowRuns()).toHaveLength(before);
  });

  it('upload_bucket_file uploads a file that read_bucket_file reads back', async () => {
    const content = Buffer.from('a;b\n1;2\n').toString('base64');
    const upload = await call(harness, 'upload_bucket_file', {
      bucket_id: 'bkt_conso',
      directory: '/raw',
      filename: 'sample.csv',
      content,
    });
    expect(upload.payload).toMatchObject({ path: '/raw/sample.csv', size_bytes: 8 });
    const listed = await call(harness, 'list_bucket_files', { bucket_id: 'bkt_conso', path: '/raw' });
    expect(listed.payload.files.map((file: { name: string }) => file.name)).toContain('sample.csv');
    const read = await call(harness, 'read_bucket_file', {
      bucket_id: 'bkt_conso',
      path: '/raw/sample.csv',
    });
    expect(read.payload.content).toBe('a;b\n1;2\n');
  });

  it('set_table_description: `add` then `replace`, and nothing if it is already the same', async () => {
    const table = { layer: 'gold', database: 'previsions', table: 'conso_temp_daily' };
    const first = await call(harness, 'set_table_description', {
      ...table,
      description: 'Consumption × temperature',
    });
    expect(first.payload.patch[0].op).toBe('add');
    expect(first.payload.table.description).toBe('Consumption × temperature');
    const second = await call(harness, 'set_table_description', {
      ...table,
      description: 'Jointure quotidienne',
    });
    expect(second.payload.patch[0].op).toBe('replace');
    const same = await call(harness, 'set_table_description', {
      ...table,
      description: 'Jointure quotidienne',
    });
    expect(same.payload.kind).toBe('out_of_scope');
  });

  it('create_workspace starts a workspace with the defaults and the machine token owner', async () => {
    const { payload, isError } = await call(harness, 'create_workspace', { name: 'analyse', type: 'vscode' });
    expect(isError).toBe(false);
    expect(payload).toMatchObject({ instance_type: 'standard-2', infrastructure_id: 'inf_k3d' });
    expect(payload.workspace.status).toBe('pending');
    const created = fakeExtra.workspaces().find((workspace) => workspace.id === payload.workspace_id);
    expect(created?.['owner']).toBe(FAKE_CLIENT_ID);
    expect(created?.['labels']).toMatchObject({ 'graal.systems/agent': 'agent-mcp' });
  });

  it('create_workspace refuses, before the network, a type whose image is not pinned (docker.io, debt C13)', async () => {
    const before = fakeExtra.workspaces().length;
    const result = await harness.client.callTool({
      name: 'create_workspace',
      arguments: { name: 'tableau', type: 'superset' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('Input validation error');
    expect(fakeExtra.workspaces()).toHaveLength(before);
  });

  it('create_workspace returns the backend’s quota refusal as is', async () => {
    await call(harness, 'create_workspace', { name: 'a', type: 'jupyter' });
    await call(harness, 'create_workspace', { name: 'b', type: 'jupyter' });
    const { payload, isError } = await call(harness, 'create_workspace', { name: 'c', type: 'jupyter' });
    expect(isError).toBe(true);
    expect(payload.code).toBe('QUOTA_EXCEEDED');
  });
});

describe('endpoints de serving (F7.4, ADR 0063)', () => {
  it('list_endpoints and get_endpoint: the served version, replicas, status; metadata on request', async () => {
    const list = await call(harness, 'list_endpoints', { project_id: FAKE_PROJECT });
    expect(list.payload.endpoints).toEqual([
      expect.objectContaining({
        id: 'ept_prevision',
        model_id: 'prj_conso.prevision',
        model_version: '3',
        replicas: 1,
      }),
    ]);
    expect(list.payload.endpoints[0].owner).toBeUndefined();
    const one = await call(harness, 'get_endpoint', {
      project_id: FAKE_PROJECT,
      endpoint_id: 'ept_prevision',
      include_metadata: true,
    });
    expect(one.payload.endpoint.status).toBe('running');
    expect(one.payload.metadata).toMatchObject({ name: 'model', platform: 'mlflow' });
  });

  it('predict relays the body as is and returns the model’s answer; a refused input returns the model’s 400', async () => {
    const payload = { dataframe_split: { columns: ['x'], data: [[1], [10]] } };
    const ok = await call(harness, 'predict', {
      project_id: FAKE_PROJECT,
      endpoint_id: 'ept_prevision',
      payload,
    });
    expect(ok.isError).toBe(false);
    expect(ok.payload.response).toEqual({ predictions: [5, 32] });
    expect(fakeExtra.inferences()).toEqual([payload]);
    const refused = await call(harness, 'predict', {
      project_id: FAKE_PROJECT,
      endpoint_id: 'ept_prevision',
      payload: { dataframe_split: { columns: ['x'], data: [] } },
    });
    expect(refused.isError).toBe(true);
    expect(refused.payload.code).toBe('ENDPOINT_INFERENCE_INVALID');
  });

  it('create_endpoint serves a registry version, with the defaults and the machine token owner', async () => {
    const { payload, isError } = await call(harness, 'create_endpoint', {
      project_id: FAKE_PROJECT,
      name: 'prevision-v4',
      model_id: 'prj_conso.prevision',
      model_version: '4',
    });
    expect(isError).toBe(false);
    expect(payload.notified).toBe(true);
    const created = fakeExtra.endpoints().find((endpoint) => endpoint.id === payload.endpoint_id);
    expect(created).toMatchObject({
      type: 'mlflow',
      replicas: 1,
      instance_type: 'standard-2',
      owner: FAKE_CLIENT_ID,
    });
    expect(created?.['labels']).toMatchObject({ 'graal.systems/agent': 'agent-mcp' });
    // Another project's model: the backend's refusal, as is.
    const foreign = await call(harness, 'create_endpoint', {
      project_id: FAKE_PROJECT,
      name: 'other',
      model_id: 'prj_meteo.prevision',
      model_version: '1',
    });
    expect(foreign.payload.code).toBe('ENDPOINT_INVALID');
  });

  it('scale_endpoint: 0 stops it (predict then returns 503), a bound outside 0..10 is refused before the network', async () => {
    const stopped = await call(harness, 'scale_endpoint', {
      project_id: FAKE_PROJECT,
      endpoint_id: 'ept_prevision',
      replicas: 0,
    });
    expect(stopped.payload.endpoint).toMatchObject({ replicas: 0, status: 'stopped' });
    expect(stopped.payload.notified).toBe(true);
    const call503 = await call(harness, 'predict', {
      project_id: FAKE_PROJECT,
      endpoint_id: 'ept_prevision',
      payload: { dataframe_split: { columns: ['x'], data: [[1]] } },
    });
    expect(call503.isError).toBe(true);
    const tooMany = await harness.client.callTool({
      name: 'scale_endpoint',
      arguments: { project_id: FAKE_PROJECT, endpoint_id: 'ept_prevision', replicas: 11 },
    });
    expect(tooMany.isError).toBe(true);
    expect(JSON.stringify(tooMany.content)).toContain('Input validation error');
  });
});

describe('destructifs (GRAAL_MCP_ALLOW_DESTRUCTIVE=1)', () => {
  it('cancel_run stops a running run, and leaves a finished run as is', async () => {
    const { payload } = await call(destructive, 'cancel_run', {
      job_id: 'job_8f2c',
      run_id: 'run_8f2c_1284',
    });
    expect(payload.cancelled).toBe(true);
    expect(payload.notified).toBe(true);
    expect(fake.runs().find((run) => run.id === 'run_8f2c_1284')?.status).toBe('killed');
    const again = await call(destructive, 'cancel_run', { job_id: 'job_8f2c', run_id: 'run_8f2c_1284' });
    expect(again.payload).toMatchObject({ cancelled: false, status: 'killed' });
    const done = await call(destructive, 'cancel_run', { job_id: 'job_1a7e', run_id: 'run_1a7e_3310' });
    expect(done.payload).toMatchObject({ cancelled: false, status: 'succeeded' });
  });

  it('cancel_workflow_run stops a workflow run', async () => {
    const { payload } = await call(destructive, 'cancel_workflow_run', {
      workflow_id: 'wf_daily',
      run_id: 'wfr_0002',
    });
    expect(payload.cancelled).toBe(true);
    expect(fakeExtra.workflowRuns().find((run) => run.id === 'wfr_0002')?.status).toBe('killed');
  });

  it('delete_workspace stops and deletes, and notifies', async () => {
    const { payload } = await call(destructive, 'delete_workspace', { workspace_id: 'wks_jupyter' });
    expect(payload).toMatchObject({ deleted: true, name: 'exploration' });
    expect(fakeExtra.workspaces()).toHaveLength(0);
    const missing = await call(destructive, 'delete_workspace', { workspace_id: 'wks_jupyter' });
    expect(missing.payload.kind).toBe('not_found');
  });

  it('delete_bucket_file deletes files, and refuses a directory before any call', async () => {
    const { payload } = await call(destructive, 'delete_bucket_file', {
      bucket_id: 'bkt_conso',
      paths: ['/README.md'],
    });
    expect(payload.deleted).toEqual(['/README.md']);
    const root = await call(destructive, 'list_bucket_files', { bucket_id: 'bkt_conso', path: '/' });
    expect(root.payload.files.map((file: { name: string }) => file.name)).not.toContain('README.md');
    const dir = await call(destructive, 'delete_bucket_file', { bucket_id: 'bkt_conso', paths: ['/raw/'] });
    expect(dir.isError).toBe(true);
    expect(dir.payload.message).toContain('Directories');
  });

  it('a destructive tool goes through the same project guard as the writes', async () => {
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_ALLOW_DESTRUCTIVE: '1',
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: 'prj_meteo',
          },
        ]),
      }),
    );
    const { payload } = await restricted.call('cancel_run', { job_id: 'job_8f2c', run_id: 'run_8f2c_1284' });
    expect(payload.kind).toBe('out_of_scope');
    expect(fake.runs().find((run) => run.id === 'run_8f2c_1284')?.status).not.toBe('killed');
    await restricted.close();
  });
});

describe('project guard on the added reads', () => {
  it('an agent limited to one project sees only its runs and workflows, and not another project', async () => {
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: FAKE_PROJECT,
          },
        ]),
      }),
    );
    const runs = await restricted.call('list_runs');
    expect(runs.payload.project_id).toBe(FAKE_PROJECT);
    const other = await restricted.call('list_experiments', { project_id: 'prj_meteo' });
    expect(other.payload.kind).toBe('out_of_scope');
    await restricted.close();
  });
});

describe('no secret value gets out', () => {
  it('even when a backend error carries one, the safety net masks it', async () => {
    fake.respond('findQuotas', {
      status: 500,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNKNOWN', message: 'boom', password: 'leak', details: { secret_key: 'leak' } },
    });
    const { payload } = await call(harness, 'list_quotas');
    expect(JSON.stringify(payload)).not.toContain('leak');
    expect(payload.details.password).toBe('[redacted]');
  });
});

describe('template gallery and low-code actions (ADR 0033)', () => {
  const VALUES = {
    bucket: 'energie-demo',
    input_path: 'raw/eco2mix/',
    column: 'code_insee_region',
    value: '11',
  };

  it('list_templates: the gallery, then the parameters of the LATEST version of a template', async () => {
    const all = await call(harness, 'list_templates');
    expect(all.isError).toBe(false);
    expect(all.payload.templates).toEqual([
      expect.objectContaining({ name: 'filter-parquet-s3', latest_version: '1.1.0' }),
    ]);
    const one = await call(harness, 'list_templates', { name: 'filter-parquet-s3' });
    expect(one.payload).toMatchObject({ versions: ['1.0.0', '1.1.0'], version: '1.1.0' });
    expect(one.payload.template.parameters.map((p: { name: string }) => p.name)).toEqual([
      'bucket',
      'input_path',
      'column',
      'value',
    ]);
    const missing = await call(harness, 'list_templates', { name: 'unknown' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'TEMPLATE_NOT_FOUND' });
  });

  it('list_templates refuses before the network a name that would change the path', async () => {
    const result = await harness.client.callTool({
      name: 'list_templates',
      arguments: { name: '../secrets' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('Input validation error');
  });

  it('render_template returns the filled DAG (latest version by default), without creating or notifying anything', async () => {
    const before = fake.notifications().length;
    const { payload, isError } = await call(harness, 'render_template', {
      name: 'filter-parquet-s3',
      values: VALUES,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.version).toBe('1.1.0');
    expect(payload.dag.tasks[0].params.connector.options.bucket).toBe('energie-demo');
    expect(fake.notifications()).toHaveLength(before);
  });

  it('render_template returns the backend’s refusal of values as is (400 TEMPLATE_INVALID_VALUES)', async () => {
    const { payload, isError } = await call(harness, 'render_template', {
      name: 'filter-parquet-s3',
      version: '1.0.0',
      values: { bucket: 'b' },
    });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ kind: 'api_error', status: 400, code: 'TEMPLATE_INVALID_VALUES' });
  });

  it('without /lowcode/execute, the 403 names the missing role', async () => {
    fake.respond('GenerateTemplate', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNAUTHORIZED', message: 'Not authorized, /lowcode/execute required' },
    });
    const { payload } = await call(harness, 'render_template', {
      name: 'filter-parquet-s3',
      values: VALUES,
    });
    expect(payload.kind).toBe('forbidden');
    expect(payload.hint).toContain('/lowcode/execute');
  });

  it('verify_dag returns the engine report (schema per task, frameworks), then a refusal as valid: false', async () => {
    const dag = { id: 'd', tasks: [{ id: 'read', type: 'read' }] };
    const ok = await call(harness, 'verify_dag', { dag, language: 'pandas' });
    expect(ok.payload).toMatchObject({ valid: true, frameworks: ['pandas', 'pyspark'] });
    expect(ok.payload.schema.read).toEqual([{ name: 'c', type: 'str' }]);
    expect(fakeExtra.taskActions().at(-1)).toEqual({ type: 'verify', language: 'pandas', dag });
    const refused = await call(harness, 'verify_dag', {
      dag: { id: 'd', tasks: [{ id: 'x', type: 'unknown' }] },
      language: 'pyspark',
    });
    expect(refused.payload).toMatchObject({ valid: false, code: 'INVALID_DEFINITION' });
    const malformed = await call(harness, 'verify_dag', { dag: { id: 'd' }, language: 'pandas' });
    expect(malformed.isError).toBe(true);
    expect(fakeExtra.taskActions()).toHaveLength(2);
  });
});

describe('workspaces: start, stop (ADR 0033)', () => {
  it('stop_workspace then start_workspace: 202, notification signed by the agent, files kept', async () => {
    const stop = await call(harness, 'stop_workspace', { workspace_id: 'wks_jupyter' });
    expect(stop.isError, JSON.stringify(stop.payload)).toBe(false);
    expect(stop.payload).toMatchObject({ accepted: true, previous_status: 'running', notified: true });
    const start = await call(harness, 'start_workspace', { workspace_id: 'wks_jupyter' });
    expect(start.payload.previous_status).toBe('stopped');
    expect(fakeExtra.workspaceActions()).toEqual([
      { workspace_id: 'wks_jupyter', action: 'stop' },
      { workspace_id: 'wks_jupyter', action: 'start' },
    ]);
    // The workspace is not deleted: stopping is not destroying.
    expect(fakeExtra.workspaces().some((workspace) => workspace.id === 'wks_jupyter')).toBe(true);
    const last = fake.notifications().at(-1) as { vars?: Record<string, string> };
    expect(last.vars).toMatchObject({ action: 'start_workspace', actor_kind: 'agent', actor: 'agent-mcp' });
  });

  it('an unknown workspace returns the contract’s 404; a workspace of another project is refused before the switchover', async () => {
    const missing = await call(harness, 'start_workspace', { workspace_id: 'wks_absent' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'WORKSPACE_NOT_FOUND' });
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: 'prj_meteo',
          },
        ]),
      }),
    );
    const { payload } = await restricted.call('stop_workspace', { workspace_id: 'wks_jupyter' });
    expect(payload.kind).toBe('out_of_scope');
    expect(fakeExtra.workspaceActions()).toEqual([]);
    await restricted.close();
  });
});

describe('social panel: timeline, comment, subscription (ADR 0033)', () => {
  it('list_activity kind project: the project timeline, paginated by X-Cursor', async () => {
    const first = await call(harness, 'list_activity', {
      kind: 'project',
      project_id: FAKE_PROJECT,
      limit: 2,
    });
    expect(first.isError, JSON.stringify(first.payload)).toBe(false);
    expect(first.payload.entries.map((entry: { id: string }) => entry.id)).toEqual(['act_0003', 'act_0002']);
    expect(first.payload.next_cursor).toBe('2');
    const second = await call(harness, 'list_activity', {
      kind: 'project',
      project_id: FAKE_PROJECT,
      limit: 2,
      cursor: first.payload.next_cursor,
    });
    expect(second.payload.entries.map((entry: { id: string }) => entry.id)).toEqual(['act_0001']);
    expect(second.payload.next_cursor).toBeNull();
  });

  it('list_activity kind project: an agent limited to one project does not read the timeline of another', async () => {
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: FAKE_PROJECT,
          },
        ]),
      }),
    );
    const other = await restricted.call('list_activity', { kind: 'project', project_id: 'prj_meteo' });
    expect(other.payload.kind).toBe('out_of_scope');
    const own = await restricted.call('list_activity', { kind: 'project' });
    expect(own.payload.project_id).toBe(FAKE_PROJECT);
    await restricted.close();
  });

  it('comment_activity adds the comment and notifies; unknown activity → 404', async () => {
    const { payload, isError } = await call(harness, 'comment_activity', {
      activity_id: 'act_0003',
      comment: 'Run reviewed: the ND values are expected.',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.total).toBe(1);
    expect(fakeExtra.comments('act_0003')[0]).toMatchObject({
      comment: 'Run reviewed: the ND values are expected.',
    });
    // With no configured project and no GRAAL_MCP_NOTIFY_TO, nobody to notify: the write goes through, and says so.
    expect(payload).toMatchObject({ notified: false, notified_users: [] });
    const missing = await call(harness, 'comment_activity', { activity_id: 'act_absent', comment: 'x' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'ACTIVITY_NOT_FOUND' });
    const empty = await call(harness, 'comment_activity', { activity_id: 'act_0003', comment: '   ' });
    expect(empty.isError).toBe(true);
    expect(fakeExtra.comments('act_0003')).toHaveLength(1);
  });

  it('follow_resource: 201 then idempotent (already_following), on the right path per type', async () => {
    const first = await call(harness, 'follow_resource', {
      resource_type: 'project',
      resource_id: FAKE_PROJECT,
    });
    expect(first.payload).toMatchObject({
      following: true,
      already_following: false,
      follow: { id: `fol_project_${FAKE_PROJECT}` },
    });
    const again = await call(harness, 'follow_resource', {
      resource_type: 'project',
      resource_id: FAKE_PROJECT,
    });
    expect(again.payload.already_following).toBe(true);
    await call(harness, 'follow_resource', { resource_type: 'table', resource_id: 'tbl_conso_regionale' });
    expect([...fakeExtra.follows()].sort()).toEqual([`project:${FAKE_PROJECT}`, 'table:tbl_conso_regionale']);
  });
});

describe('rate limit: 429 and Retry-After (debt 4)', () => {
  it('a 429 with a short Retry-After is replayed ONCE, and the call succeeds', async () => {
    let hits = 0;
    msw.use(
      http.get(
        `${FAKE_API_URL}/templates`,
        () => {
          hits += 1;
          return HttpResponse.json(
            { code: 'TOO_MANY_REQUESTS', message: 'slow down' },
            { status: 429, headers: { 'Retry-After': '0' } },
          );
        },
        { once: true },
      ),
    );
    const { payload, isError } = await call(harness, 'list_templates');
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(hits).toBe(1);
    expect(payload.total).toBe(1);
  });

  it('a second 429, or a too long Retry-After, comes back as rate_limited with the delay', async () => {
    let hits = 0;
    msw.use(
      http.get(`${FAKE_API_URL}/templates`, () => {
        hits += 1;
        return HttpResponse.json(
          { code: 'TOO_MANY_REQUESTS' },
          { status: 429, headers: { 'Retry-After': '0' } },
        );
      }),
    );
    const twice = await call(harness, 'list_templates');
    expect(twice.payload).toMatchObject({ kind: 'rate_limited', status: 429, retry_after_seconds: 0 });
    expect(hits).toBe(2);

    msw.use(
      http.get(`${FAKE_API_URL}/templates`, () => {
        hits += 1;
        return HttpResponse.json(
          { code: 'TOO_MANY_REQUESTS' },
          { status: 429, headers: { 'Retry-After': '120' } },
        );
      }),
    );
    hits = 0;
    const long = await call(harness, 'list_templates');
    expect(long.payload).toMatchObject({ kind: 'rate_limited', retry_after_seconds: 120 });
    expect(long.payload.hint).toContain('120 s');
    expect(hits).toBe(1);
  });
});

describe('query_sql: read SQL on a warehouse (ADR 0020 §5)', () => {
  it('without a named warehouse, takes the trino one; returns typed columns, bounded rows and next page', async () => {
    const { payload, isError } = await call(harness, 'query_sql', {
      sql: '-- the regions\nSELECT code_insee_region, libelle, consommation FROM conso_regionale',
      max_rows: 10,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datawarehouse).toMatchObject({ id: 'dwh_trino', type: 'trino' });
    expect(payload.columns).toEqual([
      { name: 'code_insee_region', type: 'varchar' },
      { name: 'libelle', type: 'varchar' },
      { name: 'consommation', type: 'double' },
    ]);
    expect(payload.row_count).toBe(10);
    expect(payload).toMatchObject({ has_more: true, next_page: 1, page: 0 });
    // The first cell is 5,000 characters long: cut at 1,000 for the model's context.
    expect(payload.rows[0][1]).toHaveLength(1001);
    expect(payload).toMatchObject({ cells_cut: 1, cell_limit_chars: 1000 });
    expect(fakeExtra.queries().at(-1)).toMatchObject({ limit: 10, page: 0 });
    // No sensitive value of the warehouse comes out.
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.warehousePassword);
  });

  it('the next page, then the last one (has_more false)', async () => {
    const { payload } = await call(harness, 'query_sql', {
      sql: 'SELECT * FROM conso_regionale',
      datawarehouse_id: 'dwh_trino',
      max_rows: 100,
      page: 1,
    });
    expect(payload).toMatchObject({ row_count: 20, has_more: false, page: 1 });
    expect(payload.next_page).toBeUndefined();
  });

  it.each([
    ['INSERT INTO t VALUES (1)', 'only SELECT'],
    ['DROP TABLE conso_regionale', 'only SELECT'],
    ['SELECT 1; DELETE FROM conso_regionale', 'one statement'],
    ['EXPLAIN ANALYZE SELECT * FROM conso_regionale', 'EXPLAIN ANALYZE'],
    ['/* comment */ CREATE TABLE x (a int)', 'only SELECT'],
  ])('refuses before the network: %s', async (sql, reason) => {
    const result = await harness.client.callTool({ name: 'query_sql', arguments: { sql } });
    exercised.add('query_sql');
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain(reason);
    expect(fakeExtra.queries()).toHaveLength(0);
  });

  it('accepts SELECT, WITH, SHOW, DESCRIBE, EXPLAIN and a final semicolon', async () => {
    for (const sql of [
      'WITH r AS (SELECT 1) SELECT * FROM r;',
      'show tables',
      'DESCRIBE conso_regionale',
      'EXPLAIN SELECT 1',
    ]) {
      const { isError, payload } = await call(harness, 'query_sql', { sql, datawarehouse_id: 'dwh_trino' });
      expect(isError, `${sql} : ${JSON.stringify(payload)}`).toBe(false);
    }
  });

  it('a refusal outside the warehouse and an engine error are explicit kinds, not outages', async () => {
    const forbidden = await call(harness, 'query_sql', { sql: 'SELECT * FROM t_other.conso' });
    expect(forbidden.payload).toMatchObject({
      kind: 'query_refused',
      status: 400,
      code: 'DATAWAREHOUSE_QUERY_FORBIDDEN',
    });
    expect(forbidden.payload.hint).toContain('SHOW TABLES');
    const failed = await call(harness, 'query_sql', { sql: 'SELECT unknown_column FROM conso_regionale' });
    expect(failed.payload).toMatchObject({ kind: 'query_failed', code: 'DATAWAREHOUSE_QUERY_FAILED' });
    const unknown = await call(harness, 'query_sql', { sql: 'SELECT 1', datawarehouse_id: 'dwh_absent' });
    expect(unknown.payload.kind).toBe('not_found');
  });

  const warehouses = (content: unknown[]) => ({
    status: 200,
    headers: { 'Content-Type': 'application/vnd.graal.systems.v1.datawarehouse+json' },
    body: { content, number: 0, size: 200, total: content.length, pages: 1 },
  });

  it('dev shape (2026-10-15): `type: managed`, engine in `options.type` — that is the one taken', async () => {
    // `dev-warehouse`: the platform's Trino warehouse, as GET /datawarehouses returns it on dev.
    // An external PostgreSQL warehouse precedes it in the list: it must not be chosen.
    fake.respond(
      'findDataWarehouses',
      warehouses([
        { id: 'dwh_pg', name: 'pg-external', type: 'external', options: { type: 'postgresql' } },
        { id: 'dwh_trino', name: 'dev-warehouse', type: 'managed', options: { type: 'trino' } },
      ]),
    );
    const { payload, isError } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datawarehouse).toEqual({
      id: 'dwh_trino',
      name: 'dev-warehouse',
      type: 'managed',
      engine: 'trino',
    });
    expect(fakeExtra.queries()).toHaveLength(1);
  });

  it('several Trino: the `managed` one (the platform’s) comes before another, then the old shape', async () => {
    fake.respond(
      'findDataWarehouses',
      warehouses([
        { id: 'dwh_old', type: 'trino' },
        { id: 'dwh_ext', type: 'external', options: { type: 'trino' } },
        { id: 'dwh_trino', type: 'managed', options: { type: 'trino' } },
      ]),
    );
    const { payload, isError } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datawarehouse).toMatchObject({ id: 'dwh_trino', type: 'managed' });
  });

  it('several dedicated Trino, newest first as the API lists them: the oldest one that runs', async () => {
    const trino = (id: string, status: string, created: string) => ({
      id,
      type: 'managed',
      infrastructure_id: 'inf_1',
      status,
      created,
      options: { type: 'trino', host: `${id}.graal-dw.svc` },
    });
    // A schema of the platform's former Trino: older, and always `running`.
    const schema = {
      id: 'dwh_schema',
      type: 'managed',
      status: 'running',
      created: '2026-08-01T08:00:00Z',
      options: { type: 'trino' },
    };
    fake.respond(
      'findDataWarehouses',
      warehouses([
        trino('dwh_new', 'starting', '2026-12-28T08:00:00Z'),
        trino('dwh_second', 'running', '2026-11-02T08:00:00.5Z'),
        trino('dwh_trino', 'running', '2026-10-15T08:00:00Z'),
        trino('dwh_first', 'stopped', '2026-10-01T08:00:00Z'),
        schema,
      ]),
    );
    const { payload, isError } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datawarehouse).toMatchObject({ id: 'dwh_trino' });
  });

  it('looks for it beyond the first page: it is among the oldest', async () => {
    for (let n = 0; n < 200; n += 1)
      fakeExtra
        .newerWarehouses()
        .push({ id: `dwh_pg_${n}`, type: 'external', options: { type: 'postgresql' } });
    const { payload, isError } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datawarehouse).toMatchObject({ id: 'dwh_trino' });
  });

  it('old shape alone (`type: trino`, without `options.type`): still accepted', async () => {
    fake.respond('findDataWarehouses', warehouses([{ id: 'dwh_trino', name: 'trino-conso', type: 'trino' }]));
    const { payload, isError } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datawarehouse).toMatchObject({ id: 'dwh_trino', type: 'trino', engine: 'trino' });
  });

  it('a `managed` whose engine is not Trino (Starburst) is not a default: precondition_failed', async () => {
    fake.respond(
      'findDataWarehouses',
      warehouses([{ id: 'dwh_sb', type: 'managed', options: { type: 'starburst' } }]),
    );
    const { payload } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(payload.kind).toBe('precondition_failed');
    expect(fakeExtra.queries()).toHaveLength(0);
  });

  it('without a readable trino warehouse: precondition_failed, without a query', async () => {
    fake.respond('findDataWarehouses', {
      status: 200,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.datawarehouse+json' },
      body: { content: [{ id: 'dwh_pg', type: 'postgresql' }], number: 0, size: 200, total: 1, pages: 1 },
    });
    const { payload } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(payload.kind).toBe('precondition_failed');
    expect(fakeExtra.queries()).toHaveLength(0);
  });

  it('a warehouse whose engine is missing returns the 501 feature_disabled as is', async () => {
    fake.disable('queryDataWarehouse');
    const { payload } = await call(harness, 'query_sql', { sql: 'SELECT 1', datawarehouse_id: 'dwh_trino' });
    expect(payload.kind).toBe('feature_disabled');
  });
});

describe('search: global search filtered by permission (ADR 0043)', () => {
  it('GET /search: typed results, type filter; an empty term is refused before the network', async () => {
    const { payload, isError } = await call(harness, 'search', { query: 'conso' });
    expect(isError).toBe(false);
    expect(payload.query).toBe('conso');
    const ids = payload.results.map((result: { type: string; id: string }) => `${result.type}:${result.id}`);
    expect(ids).toContain(`project:${FAKE_PROJECT}`);
    expect(ids).toContain('job:job_8f2c');

    const onlyJobs = await call(harness, 'search', { query: 'conso', types: ['job'] });
    expect(onlyJobs.payload.count).toBeGreaterThan(0);
    expect(onlyJobs.payload.results.every((result: { type: string }) => result.type === 'job')).toBe(true);

    const blank = await harness.client.callTool({ name: 'search', arguments: { query: '   ' } });
    expect(blank.isError).toBe(true);
  });

  it('an agent limited to one project receives nothing from another project', async () => {
    const limited = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: 'prj_meteo',
          },
        ]),
      }),
    );
    try {
      const { payload } = await call(limited, 'search', { query: 'e' });
      const ids = payload.results.map(
        (result: { type: string; id: string }) => `${result.type}:${result.id}`,
      );
      expect(ids).toContain('project:prj_meteo');
      expect(ids).not.toContain(`project:${FAKE_PROJECT}`);
      expect(ids).not.toContain('job:job_8f2c');
    } finally {
      await limited.close();
    }
  });
});

describe('get_usage_metrics: CPU and memory usage (ADR 0053)', () => {
  it('a run: summary (last, min, max, average) and points; an incomplete scope is refused before the network', async () => {
    const { payload, isError } = await call(harness, 'get_usage_metrics', {
      scope: 'run',
      metric: 'cpu',
      job_id: 'job_8f2c',
      run_id: 'run_8f2c_1284',
    });
    expect(isError).toBe(false);
    expect(payload).toMatchObject({
      scope: 'run',
      unit: 'cores',
      count: 4,
      last: 1,
      min: 0.5,
      max: 1.5,
      mean: 1,
    });
    const memory = await call(harness, 'get_usage_metrics', {
      scope: 'workspace',
      metric: 'memory',
      workspace_id: 'ws_1',
    });
    expect(memory.payload).toMatchObject({ unit: 'MiB', max: 768 });
    const endpoint = await call(harness, 'get_usage_metrics', {
      scope: 'endpoint',
      metric: 'cpu',
      project_id: FAKE_PROJECT,
      endpoint_id: 'ep_1',
    });
    expect(endpoint.payload.count).toBe(4);
    const missing = await harness.client.callTool({
      name: 'get_usage_metrics',
      arguments: { scope: 'run', metric: 'cpu', job_id: 'job_8f2c' },
    });
    expect(missing.isError).toBe(true);
  });
});

describe('interactive sessions and model registry (ADR 0042)', () => {
  it('list_sessions lists, then reads a session by its identifier', async () => {
    const all = await call(harness, 'list_sessions');
    expect(all.isError).toBe(false);
    expect(all.payload.total).toBe(1);
    const one = await call(harness, 'list_sessions', { session_id: 'ses_analyse' });
    expect(one.payload.session).toMatchObject({ id: 'ses_analyse', kernel: 'python3', status: 'running' });
  });

  it('create_session starts a session (infrastructure and type resolved), then run_session_cell runs code in it', async () => {
    const created = await call(harness, 'create_session', { name: 'exploration', project_id: FAKE_PROJECT });
    expect(created.isError, JSON.stringify(created.payload)).toBe(false);
    const session = created.payload.session as { id: string; kernel: string };
    expect(session.kernel).toBe('python3');
    expect(created.payload.notified).toBe(true);
    const ran = await call(harness, 'run_session_cell', {
      session_id: session.id,
      code: 'print(6 * 7)',
      timeout_seconds: 30,
    });
    expect(ran.isError, JSON.stringify(ran.payload)).toBe(false);
    expect((ran.payload.result as { status: string }).status).toBe('ok');
    expect(fakeExtra.cells()).toEqual([{ session_id: session.id, code: 'print(6 * 7)' }]);
  });

  it('run_session_cell on an unknown session returns the backend’s 404', async () => {
    const { isError, payload } = await call(harness, 'run_session_cell', {
      session_id: 'ses_absent',
      code: '1',
    });
    expect(isError).toBe(true);
    expect(payload.code).toBe('SESSION_NOT_FOUND');
  });

  it('register_model_version creates the project’s model if needed, then the version from the run', async () => {
    const first = await call(harness, 'register_model_version', {
      project_id: FAKE_PROJECT,
      name: 'new',
      source: 'runs:/abc123/model',
      run_id: 'abc123',
    });
    expect(first.isError, JSON.stringify(first.payload)).toBe(false);
    expect(first.payload).toMatchObject({
      model_id: `${FAKE_PROJECT}.new`,
      model_created: true,
      version: { id: '1' },
    });
    const second = await call(harness, 'register_model_version', {
      project_id: FAKE_PROJECT,
      name: 'new',
      source: 'runs:/def456/model',
    });
    expect(second.payload).toMatchObject({ model_created: false, version: { id: '2' } });
    // A source outside the project (s3://) is refused BEFORE the network (tool schema).
    const refused = await harness.client.callTool({
      name: 'register_model_version',
      arguments: { project_id: FAKE_PROJECT, name: 'new', source: 's3://bucket/poids' },
    });
    expect(refused.isError).toBe(true);
  });

  it('set_model_version_stage moves a version to Production with an alias', async () => {
    const { isError, payload } = await call(harness, 'set_model_version_stage', {
      model_id: `${FAKE_PROJECT}.prevision`,
      version_id: '1',
      stage: 'Production',
      aliases: ['champion'],
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.version).toMatchObject({ stage: 'Production', aliases: ['champion'] });
  });

  it('delete_session (destructive) deletes the session and its kernel', async () => {
    const { isError, payload } = await call(destructive, 'delete_session', { session_id: 'ses_analyse' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.deleted).toBe(true);
    expect(fakeExtra.sessions()).toHaveLength(0);
  });
});

describe('billing (lot L01): read-only', () => {
  it('list_invoices: the page, filtered by status server side', async () => {
    const all = await call(harness, 'list_invoices');
    expect(all.isError).toBe(false);
    expect(all.payload.invoices.map((invoice: { id: string }) => invoice.id)).toEqual([
      'GS41',
      'GS40',
      'GS39',
      'GS42',
    ]);
    expect(all.payload.invoices[0]).toMatchObject({
      status: 'UNPAID',
      total: { amount: '1445.40', currency: 'EUR' },
    });
    // `metadata` (internal rows) does not enter the projection.
    expect(all.payload.invoices[0].metadata).toBeUndefined();
    const unpaid = await call(harness, 'list_invoices', { status: 'UNPAID' });
    expect(unpaid.payload.invoices.map((invoice: { id: string }) => invoice.id)).toEqual(['GS41']);
  });

  it('a credit note shows: kind credit_note, the invoice it cancels, and the invoice points to its credit note', async () => {
    const credits = await call(harness, 'list_invoices', { status: 'ISSUED' });
    expect(credits.payload.invoices).toEqual([
      expect.objectContaining({
        id: 'GS42',
        kind: 'credit_note',
        credited_invoice_id: 'GS39',
        total: { amount: '-495.12', currency: 'EUR' },
      }),
    ]);
    const cancelled = await call(harness, 'get_invoice', { invoice_id: 'GS39' });
    expect(cancelled.payload.invoice).toMatchObject({ status: 'CANCELLED', credit_note_id: 'GS42' });
  });

  it('list_invoices refuses an unknown status before the network', async () => {
    const result = await harness.client.callTool({ name: 'list_invoices', arguments: { status: 'DRAFT' } });
    expect(result.isError).toBe(true);
  });

  it('get_invoice: the invoice; with include_pdf, the PDF in base64', async () => {
    const plain = await call(harness, 'get_invoice', { invoice_id: 'GS41' });
    expect(plain.payload.invoice).toMatchObject({ id: 'GS41', status: 'UNPAID' });
    expect(plain.payload.pdf).toBeUndefined();
    const withPdf = await call(harness, 'get_invoice', { invoice_id: 'GS41', include_pdf: true });
    expect(withPdf.payload.pdf.size_bytes).toBeGreaterThan(0);
    expect(
      Buffer.from(
        withPdf.payload.pdf.content,
        withPdf.payload.pdf.encoding === 'base64' ? 'base64' : 'utf8',
      ).toString('utf8'),
    ).toContain('%PDF-1.4');
  });

  it('get_invoice: a disabled PDF rendering returns the 501 feature_disabled as is', async () => {
    fake.disable('downloadInvoiceById');
    const { payload } = await call(harness, 'get_invoice', { invoice_id: 'GS41', include_pdf: true });
    expect(payload.kind).toBe('feature_disabled');
  });

  it('list_transactions / get_transaction: status, payment reference, without remote identifier', async () => {
    const pending = await call(harness, 'list_transactions', { status: 'pending' });
    expect(pending.payload.transactions).toEqual([
      expect.objectContaining({ id: 'txn_gs41', invoice_id: 'GS41', payment_reference: 'GS41' }),
    ]);
    const one = await call(harness, 'get_transaction', { transaction_id: 'txn_gs40' });
    expect(one.payload.transaction).toMatchObject({ status: 'succeeded', invoice_id: 'GS40' });
    expect(JSON.stringify(pending.payload)).not.toContain('remote-must-not-leak');
  });

  it('list_payment_methods: the favorite named, the IBAN masked even if the server returned it in clear', async () => {
    const { payload } = await call(harness, 'list_payment_methods');
    expect(payload.favorite).toBe('pm_sepa');
    expect(payload.payment_methods[0].details).toMatchObject({
      type: 'sepa',
      iban: 'FR76 •••• •••• 0189',
      mandate_reference: 'GRAAL-K7MW3QX9PZ4TB2HD',
    });
    expect(JSON.stringify(payload)).not.toContain(PLANTED_IBAN);
  });

  it('get_payment_provider: manual by default, the operator’s bank transfer details', async () => {
    const { payload } = await call(harness, 'get_payment_provider');
    expect(payload).toMatchObject({ provider: 'manual', sepa_creditor_identifier: 'FR12ZZZ123456' });
    expect(payload.bank_transfer.bic).toBe('GRALFRPPXXX');
  });

  it('without /tenant/admin: forbidden, and the hint names the role', async () => {
    msw.use(
      http.get(`${FAKE_API_URL}/invoices`, () =>
        HttpResponse.json(
          { code: 'UNAUTHORIZED', message: 'You need at one of the following action: /tenant/admin' },
          { status: 403, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
        ),
      ),
    );
    const { payload } = await call(harness, 'list_invoices');
    expect(payload.kind).toBe('forbidden');
    expect(payload.hint).toContain('/tenant/admin');
  });
});

/** Call whose response may be a zod schema refusal ("MCP error …" text, not JSON). */
async function raw(session: Harness, name: string, args: Record<string, unknown>) {
  exercised.add(name);
  const result = await session.client.callTool({ name, arguments: args });
  const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
  return { isError: result.isError === true, text };
}

describe('orchestration: schedule a workflow, backfills, step attempts (2026-10-10)', () => {
  it('schedule_workflow replaces the cron of a workflow, resolves the missing infrastructure and sets catch_up', async () => {
    const { payload, isError } = await call(harness, 'schedule_workflow', {
      workflow_id: 'wf_daily',
      cron_expression: '0 4 * * *',
      catch_up: 'none',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.patch).toEqual([
      {
        op: 'replace',
        path: '/schedule',
        value: { type: 'cron', cron_expression: '0 4 * * *', infrastructure_id: 'inf_k3d', catch_up: 'none' },
      },
    ]);
    expect(fakeExtra.workflows().find((workflow) => workflow.id === 'wf_daily')?.schedule).toMatchObject({
      cron_expression: '0 4 * * *',
      catch_up: 'none',
    });
    expect(payload.notified).toBe(true);
    expect(fake.notifications().at(-1)?.['vars']).toMatchObject({
      action: 'schedule_workflow',
      catch_up: 'none',
    });
    // Replaying the same schedule sends nothing.
    const again = await call(harness, 'schedule_workflow', {
      workflow_id: 'wf_daily',
      cron_expression: '0 4 * * *',
    });
    expect(again.payload.kind).toBe('out_of_scope');
  });

  it('create_backfill replays a past cron, as application/json, and notifies', async () => {
    const { payload, isError } = await call(harness, 'create_backfill', {
      kind: 'job',
      target_id: 'job_8f2c',
      start: '2026-09-01T00:00:00Z',
      end: '2026-09-03T00:00:00+02:00',
      max_parallel: 2,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.backfill).toMatchObject({
      kind: 'job',
      target_id: 'job_8f2c',
      status: 'running',
      total: 2,
    });
    // The dates go out normalized to UTC (the backend reads an Instant).
    expect(fakeOrchestration.backfills().at(-1)).toMatchObject({
      start: '2026-09-01T00:00:00.000Z',
      end: '2026-09-02T22:00:00.000Z',
      max_parallel: 2,
    });
    const post = fakeOrchestration.media().find((request) => request.method === 'POST');
    expect(post).toMatchObject({ accept: 'application/json', contentType: 'application/json' });
    expect(payload.notified).toBe(true);
  });

  it('create_backfill refuses before the network: future end, start ≥ end, parallelism outside 1-5, date without offset', async () => {
    const future = new Date(Date.now() + 86_400_000).toISOString();
    const cases: Array<[Record<string, unknown>, RegExp | undefined]> = [
      [{ start: '2026-09-01T00:00:00Z', end: future }, /futur/],
      [{ start: '2026-09-03T00:00:00Z', end: '2026-09-03T00:00:00Z' }, /must precede/],
      [{ start: '2026-09-01T00:00:00Z', end: '2026-09-03T00:00:00Z', max_parallel: 6 }, undefined],
      [{ start: '2026-09-01', end: '2026-09-03T00:00:00Z' }, undefined],
    ];
    for (const [dates, message] of cases) {
      const { text, isError } = await raw(harness, 'create_backfill', {
        kind: 'job',
        target_id: 'job_8f2c',
        ...dates,
      });
      expect(isError, JSON.stringify(dates)).toBe(true);
      if (message) expect(text).toMatch(message);
    }
    expect(fakeOrchestration.media()).toEqual([]);
    expect(fakeOrchestration.backfills()).toHaveLength(1);
  });

  it('create_backfill: a target without cron is refused, naming the step to take; an overlap returns the backend’s 400', async () => {
    fake.jobs().find((job) => job.id === 'job_1a7e')!.schedule = { type: 'once' };
    const once = await call(harness, 'create_backfill', {
      kind: 'job',
      target_id: 'job_1a7e',
      start: '2026-09-01T00:00:00Z',
      end: '2026-09-03T00:00:00Z',
    });
    expect(once.payload.kind).toBe('precondition_failed');
    expect(once.payload.hint).toContain('schedule_job');
    const overlap = await call(harness, 'create_backfill', {
      kind: 'job',
      target_id: 'job_8f2c',
      start: '2026-08-05T00:00:00Z',
      end: '2026-08-20T00:00:00Z',
    });
    expect(overlap.isError).toBe(true);
    expect(overlap.payload).toMatchObject({ status: 400, code: 'BACKFILL_OVERLAP' });
  });

  it('get_backfill returns a backfill, or the list of the target without backfill_id', async () => {
    const one = await call(harness, 'get_backfill', {
      kind: 'job',
      target_id: 'job_8f2c',
      backfill_id: 'bkf_august',
    });
    expect(one.payload.backfill).toMatchObject({
      id: 'bkf_august',
      status: 'running',
      pending: 6,
      launched: 4,
    });
    const list = await call(harness, 'get_backfill', { kind: 'job', target_id: 'job_8f2c' });
    expect(list.payload).toMatchObject({ kind: 'job', target_id: 'job_8f2c', total: 1 });
    const none = await call(harness, 'get_backfill', { kind: 'workflow', target_id: 'wf_daily' });
    expect(none.payload.total).toBe(0);
    expect(fakeOrchestration.media().every((request) => request.accept === 'application/json')).toBe(true);
  });

  it('cancel_backfill (destructive) stops, READS the backfill AGAIN (202 not read by the client), and leaves a finished backfill as is', async () => {
    const absent = await harness.client
      .callTool({
        name: 'cancel_backfill',
        arguments: { kind: 'job', target_id: 'job_8f2c', backfill_id: 'bkf_august' },
      })
      .then(
        (result) => result.isError === true,
        () => true,
      );
    expect(absent).toBe(true);
    const { payload, isError } = await call(destructive, 'cancel_backfill', {
      kind: 'job',
      target_id: 'job_8f2c',
      backfill_id: 'bkf_august',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ cancelled: true, status: 'cancelled' });
    expect(payload.backfill).toMatchObject({ pending: 0, cancelled: 6 });
    expect(payload.notified).toBe(true);
    // The reread after the DELETE: GET, DELETE, GET on the backfill.
    expect(
      fakeOrchestration
        .media()
        .filter((request) => request.path.endsWith('/bkf_august'))
        .map((request) => request.method),
    ).toEqual(['GET', 'DELETE', 'GET']);
    const again = await call(destructive, 'cancel_backfill', {
      kind: 'job',
      target_id: 'job_8f2c',
      backfill_id: 'bkf_august',
    });
    expect(again.payload).toMatchObject({ cancelled: false, status: 'cancelled' });
  });

  it('get_workflow_run_steps returns every attempt and, per task, the last one with its outputs (shortened) and progress', async () => {
    const { payload, isError } = await call(harness, 'get_workflow_run_steps', {
      workflow_id: 'wf_daily',
      run_id: 'wfr_0002',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.total_attempts).toBe(4);
    expect(payload.tasks).toEqual([
      expect.objectContaining({
        task_name: 'ingest',
        attempts: 2,
        status: 'succeeded',
        job_run_id: 'run_ingest_2',
        outputs_truncated: true,
      }),
      expect.objectContaining({ task_name: 'aggregate', attempts: 1, status: 'running' }),
      expect.objectContaining({ task_name: 'publish', status: 'running', progress: 'waiting for approval' }),
    ]);
    // Outputs shortened while keeping their shape: number intact, list and string cut and counted.
    const outputs = payload.tasks[0].outputs;
    expect(outputs.rows).toBe(1284);
    expect(outputs.files).toHaveLength(11);
    expect(outputs.files.at(-1)).toBe('… +30 more items');
    expect(outputs.summary).toMatch(/… \(\+2744 chars\)$/u);
    expect(JSON.stringify(outputs).length).toBeLessThanOrEqual(1500);
    expect(payload.tasks[1].outputs).toBeUndefined();
    expect(payload.steps[0]).toMatchObject({
      task_name: 'ingest',
      attempt: 1,
      status: 'failed',
      error: 'exit code 1',
    });
    expect(payload.steps[0].outputs).toBeUndefined();
    const roomy = await call(harness, 'get_workflow_run_steps', {
      workflow_id: 'wf_daily',
      run_id: 'wfr_0002',
      max_output_chars: 20_000,
    });
    expect(roomy.payload.tasks[0].outputs_truncated).toBeUndefined();
    expect(roomy.payload.tasks[0].outputs.files).toHaveLength(40);
    const missing = await call(harness, 'get_workflow_run_steps', {
      workflow_id: 'wf_daily',
      run_id: 'wfr_absent',
    });
    expect(missing.payload.kind).toBe('not_found');
  });
});

describe('orchestration: triggers (2026-10-10)', () => {
  it('list_triggers returns the project’s triggers, the webhook URLs, and never a secret', async () => {
    const result = await harness.client.callTool({
      name: 'list_triggers',
      arguments: { project_id: FAKE_PROJECT },
    });
    exercised.add('list_triggers');
    const text = (result.content as Array<{ text: string }>)[0]!.text;
    const payload = JSON.parse(text);
    expect(payload.total).toBe(2);
    const hook = payload.triggers.find((trigger: { id: string }) => trigger.id === 'trg_hook');
    expect(hook.hook_url).toBe(`${FAKE_API_URL}/triggers/trg_hook/hooks`);
    expect(hook.secret).toBeUndefined();
    // The fake PLANTS a secret in the list (simulated backend regression): nothing comes out.
    expect(text).not.toContain(PLANTED_TRIGGER_SECRET);
  });

  it('create_trigger webhook: the secret comes out ONCE, explicitly, with the URL and signature', async () => {
    const result = await destructive.client.callTool({
      name: 'create_trigger',
      arguments: {
        project_id: FAKE_PROJECT,
        name: 'signed rerun',
        type: 'webhook',
        target_kind: 'job',
        target_id: 'job_8f2c',
      },
    });
    exercised.add('create_trigger');
    const text = (result.content as Array<{ text: string }>)[0]!.text;
    const payload = JSON.parse(text);
    expect(result.isError, text).not.toBe(true);
    const secret = fakeOrchestration.secretOf(payload.trigger_id);
    expect(secret).toMatch(/^whsec_/);
    expect(payload.webhook.secret).toBe(secret);
    // A single occurrence in the whole output: the wrapped copy, not the trigger's field.
    expect(text.split(secret!).length - 1).toBe(1);
    expect(payload.trigger.secret).toBeUndefined();
    expect(payload.webhook.url).toBe(`${FAKE_API_URL}/triggers/${payload.trigger_id}/hooks`);
    expect(payload.webhook.signature.headers['X-Graal-Signature']).toContain('HMAC-SHA256');
    expect(payload.webhook.secret_notice).toMatch(/ONCE/);
    // The notification never carries the secret.
    expect(JSON.stringify(fake.notifications())).not.toContain(secret);
    // Read again afterwards by any tool, it no longer exists.
    const listed = await call(harness, 'list_triggers', { project_id: FAKE_PROJECT });
    expect(JSON.stringify(listed.payload)).not.toContain(secret);
  });

  it('create_trigger run_completed and object_created: no webhook in the response, sources passed on', async () => {
    const chained = await call(harness, 'create_trigger', {
      project_id: FAKE_PROJECT,
      name: 'after ingestion',
      type: 'run_completed',
      target_kind: 'job',
      target_id: 'job_8f2c',
      source_kind: 'job',
      source_id: 'job_1a7e',
      statuses: ['complete', 'failed'],
    });
    expect(chained.isError, JSON.stringify(chained.payload)).toBe(false);
    expect(chained.payload.webhook).toBeUndefined();
    expect(chained.payload.trigger).toMatchObject({
      source_id: 'job_1a7e',
      statuses: ['complete', 'failed'],
    });
    const dropped = await call(harness, 'create_trigger', {
      project_id: FAKE_PROJECT,
      name: 'raw upload',
      type: 'object_created',
      target_kind: 'job',
      target_id: 'job_8f2c',
      source_id: 'bkt_conso',
      prefix: 'raw/',
    });
    expect(dropped.isError, JSON.stringify(dropped.payload)).toBe(false);
    expect(dropped.payload.trigger).toMatchObject({
      source_kind: 'bucket',
      source_id: 'bkt_conso',
      prefix: 'raw/',
    });
  });

  it('create_trigger validates each type before the network', async () => {
    const base = { project_id: FAKE_PROJECT, name: 't', target_kind: 'job', target_id: 'job_8f2c' };
    const refused: Array<[Record<string, unknown>, string | undefined]> = [
      [{ type: 'run_completed', source_id: 'job_1a7e' }, 'source_kind'],
      [{ type: 'run_completed', source_kind: 'job' }, 'source_id'],
      [{ type: 'run_completed', source_kind: 'job', source_id: 'job_8f2c' }, 'loop'],
      [{ type: 'object_created', source_id: 'bkt_conso' }, 'prefix'],
      [{ type: 'object_created', source_kind: 'job', source_id: 'bkt_conso', prefix: '' }, 'bucket'],
      [{ type: 'object_created', source_id: 'bkt_conso', prefix: 'raw/../secret' }, undefined],
      [{ type: 'webhook', source_kind: 'job', source_id: 'job_1a7e' }, 'webhook'],
    ];
    for (const [args, message] of refused) {
      const { text, isError } = await raw(harness, 'create_trigger', { ...base, ...args });
      expect(isError, JSON.stringify(args)).toBe(true);
      if (message) expect(text, JSON.stringify(args)).toContain(message);
    }
    expect(fakeOrchestration.media()).toEqual([]);
    expect(fakeOrchestration.triggers()).toHaveLength(3);
  });

  it('list_trigger_events returns the events, newest first', async () => {
    const { payload } = await call(harness, 'list_trigger_events', { trigger_id: 'trg_chain' });
    expect(payload.trigger).toMatchObject({ id: 'trg_chain', type: 'run_completed' });
    expect(payload.events.map((event: { status: string }) => event.status)).toEqual(['fired', 'failed']);
    expect(payload.events[0]).toMatchObject({ run_id: 'wfr_0001' });
  });

  it('delete_trigger (destructive) deletes the trigger and notifies', async () => {
    const { payload, isError } = await call(destructive, 'delete_trigger', { trigger_id: 'trg_hook' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ deleted: true, name: 'external rerun', notified: true });
    expect(fakeOrchestration.triggers().map((trigger) => trigger.id)).not.toContain('trg_hook');
    const missing = await call(destructive, 'delete_trigger', { trigger_id: 'trg_hook' });
    expect(missing.payload.kind).toBe('not_found');
  });

  it('project guard: an agent limited to prj_meteo neither reads nor creates anything in prj_conso', async () => {
    const restricted = await connect(
      testConfig({
        GRAAL_MCP_ALLOW_DESTRUCTIVE: '1',
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            projectId: 'prj_meteo',
          },
        ]),
      }),
    );
    for (const [name, args] of [
      ['list_triggers', { project_id: FAKE_PROJECT }],
      ['list_trigger_events', { trigger_id: 'trg_chain' }],
      ['delete_trigger', { trigger_id: 'trg_chain' }],
      [
        'create_trigger',
        { project_id: FAKE_PROJECT, name: 'x', type: 'webhook', target_kind: 'job', target_id: 'job_8f2c' },
      ],
      ['schedule_workflow', { workflow_id: 'wf_daily', cron_expression: '0 4 * * *' }],
      [
        'create_backfill',
        { kind: 'job', target_id: 'job_8f2c', start: '2026-09-01T00:00:00Z', end: '2026-09-02T00:00:00Z' },
      ],
      ['cancel_backfill', { kind: 'job', target_id: 'job_8f2c', backfill_id: 'bkf_august' }],
    ] as const) {
      const { payload } = await restricted.call(name, args);
      expect(payload.kind, name).toBe('out_of_scope');
    }
    expect(fakeOrchestration.triggers().map((trigger) => trigger.id)).toContain('trg_chain');
    expect(fakeOrchestration.backfills()[0]?.status).toBe('running');
    await restricted.close();
  });

  it('the safety net: a RevealedSecret is only honored as an option, and only the envelope passes', () => {
    const payload = {
      trigger: { secret: 'raw' },
      webhook: { secret: new RevealedSecret('montre', 'test') },
    };
    expect(redactSecrets(payload)).toEqual({ trigger: { secret: REDACTED }, webhook: { secret: REDACTED } });
    expect(redactSecrets(payload, 0, { allowReveal: true })).toEqual({
      trigger: { secret: REDACTED },
      webhook: { secret: 'montre' },
    });
  });
});

/** A session limited to a project (GRAAL_MCP_PROJECT_ID), like the demo's Application. */
function restrictedTo(projectId: string) {
  return connect(
    testConfig({
      GRAAL_MCP_TENANTS: JSON.stringify([
        {
          tenant: FAKE_TENANT,
          realm: FAKE_REALM,
          clientId: FAKE_CLIENT_ID,
          clientSecret: FAKE_CLIENT_SECRET,
          projectId,
        },
      ]),
    }),
  );
}

describe('data connections (lot L07)', () => {
  it('list_connections: the project’s connections, reduced to the contract fields, without any secret value', async () => {
    const { payload, isError } = await call(harness, 'list_connections', { project_id: FAKE_PROJECT });
    expect(isError).toBe(false);
    expect(payload).toMatchObject({ project_id: FAKE_PROJECT, total: 2 });
    expect(payload.connections[0]).toEqual({
      id: 'cnx_pg',
      name: 'pg-ventes',
      description: 'Sales database (read).',
      type: 'postgresql',
      project_id: FAKE_PROJECT,
      host: 'pg.ventes.internal',
      port: 5432,
      database: 'ventes',
      schema: 'public',
      username: 'reader',
      secret_id: 'pg-ventes',
      ssl_mode: 'require',
      owner: 'usr_camille',
      created: '2026-10-09T08:00:00Z',
      updated: '2026-10-09T08:00:00Z',
    });
    const text = JSON.stringify(payload);
    expect(text).not.toContain(PLANTED_SECRETS.connectionPassword);
    expect(text).not.toContain(PLANTED_SECRETS.jdbcPassword);
    expect(text).not.toContain('jdbc_url');
  });

  it('list_connections: a single one by connection_id; unknown → not_found with the contract code and a hint', async () => {
    const one = await call(harness, 'list_connections', {
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_sftp',
    });
    expect(one.payload.connection).toMatchObject({
      id: 'cnx_sftp',
      type: 'sftp',
      host_key: expect.stringMatching(/^SHA256:/),
    });
    const missing = await call(harness, 'list_connections', {
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_absent',
    });
    expect(missing.isError).toBe(true);
    expect(missing.payload).toMatchObject({ kind: 'not_found', status: 404, code: 'CONNECTION_NOT_FOUND' });
    expect(missing.payload.hint).toContain('list_connections');
  });

  it('list_connections without a project: refused before the network; a limited agent takes its project, and no other', async () => {
    const bare = await call(harness, 'list_connections');
    expect(bare.isError).toBe(true);
    expect(bare.payload.message).toContain('project_id');
    const restricted = await restrictedTo(FAKE_PROJECT);
    const own = await restricted.call('list_connections');
    expect(own.payload).toMatchObject({ project_id: FAKE_PROJECT, total: 2 });
    const other = await restricted.call('list_connections', { project_id: 'prj_meteo' });
    expect(other.payload.kind).toBe('out_of_scope');
    await restricted.close();
  });

  it('test_connection returns ok, latency, server (and the SFTP fingerprint), the notification, nothing else', async () => {
    const pg = await call(harness, 'test_connection', { project_id: FAKE_PROJECT, connection_id: 'cnx_pg' });
    expect(pg.payload).toEqual({
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_pg',
      ok: true,
      latency_ms: 12,
      message: 'Connected',
      server: 'PostgreSQL 16.4',
      // A write (2026-11-26): it notifies, like any write.
      notified: true,
      notified_users: ['usr_camille'],
    });
    expect(JSON.stringify(pg.payload)).not.toContain(PLANTED_SECRETS.jdbcPassword);
    const sftp = await call(harness, 'test_connection', {
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_sftp',
    });
    expect(sftp.payload.host_key).toMatch(/^SHA256:/);
    const missing = await call(harness, 'test_connection', {
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_absent',
    });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'CONNECTION_NOT_FOUND' });
  });

  it('test_connection is a write that says so: readOnlyHint false, "starts a test run", infrastructure_id passed on', async () => {
    // Testing a kerberized (ADR 0114 K4) or http-in-run (ADR 0071) connection LAUNCHES A RUN: quota, pod, 10 to 60 s.
    const { tools } = await harness.client.listTools();
    const tool = tools.find((item) => item.name === 'test_connection')!;
    expect(tool.annotations?.readOnlyHint).toBe(false);
    expect(tool.annotations?.destructiveHint).toBe(false);
    expect(tool.description).toContain('STARTS A TEST RUN');
    expect(tool.description).toContain('quota');
    expect(Object.keys(tool.inputSchema.properties ?? {})).toEqual(
      expect.arrayContaining(['infrastructure_id', 'approval_id']),
    );
    const path = `/projects/${FAKE_PROJECT}/connections/cnx_pg/test`;
    const named = await capturedQueries(async () => {
      await call(harness, 'test_connection', {
        project_id: FAKE_PROJECT,
        connection_id: 'cnx_pg',
        infrastructure_id: 'inf_k8s',
      });
    });
    expect(named[path]).toEqual({ infrastructure_id: 'inf_k8s' });
    const omitted = await capturedQueries(async () => {
      await call(harness, 'test_connection', { project_id: FAKE_PROJECT, connection_id: 'cnx_pg' });
    });
    expect(omitted[path]).toEqual({});
    // Notified like any write.
    expect(fake.notifications().some((n) => JSON.stringify(n).includes('test_connection'))).toBe(true);
  });

  it('inspect_connection: the database, then an object (bounded columns and rows), without the driver properties', async () => {
    const base = await call(harness, 'inspect_connection', {
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_pg',
    });
    expect(base.payload.objects).toEqual([
      { name: 'public.orders', kind: 'table' },
      { name: 'public.v_orders_2026', kind: 'view' },
    ]);
    const table = await call(harness, 'inspect_connection', {
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_pg',
      object: 'public.orders',
      limit: 2,
    });
    expect(table.payload).toMatchObject({ object: 'public.orders', format: 'table', truncated: true });
    expect(table.payload.columns).toEqual([
      { name: 'region', type: 'text', nullable: false },
      { name: 'amount', type: 'numeric', nullable: true },
    ]);
    expect(table.payload.rows).toHaveLength(2);
    expect(fakeData.inspections().at(-1)).toEqual({ object: 'public.orders', limit: 2 });
    const text = JSON.stringify([base.payload, table.payload]);
    expect(text).not.toContain(PLANTED_SECRETS.inspectionPassword);
    expect(text).not.toContain('driver_properties');
  });

  it.each<[Record<string, unknown>, string]>([
    [{ limit: 0 }, 'limit out of bounds'],
    [{ limit: 101 }, 'limit out of bounds'],
    [{ object: '../../etc/passwd' }, 'object with ..'],
    [{ connection_id: 'cnx/../x' }, 'identifier that changes the path'],
  ])('inspect_connection refuses before the network: %o (%s)', async (override) => {
    const result = await harness.client.callTool({
      name: 'inspect_connection',
      arguments: { project_id: FAKE_PROJECT, connection_id: 'cnx_pg', ...override },
    });
    expect(result.isError).toBe(true);
    expect(fakeData.inspections()).toHaveLength(0);
  });

  it('create_connection declares the connection with a secret_id, notifies, and returns only the contract fields', async () => {
    const { payload, isError } = await call(harness, 'create_connection', {
      project_id: FAKE_PROJECT,
      name: 'mysql-crm',
      type: 'mysql',
      host: 'mysql.crm.internal',
      database: 'crm',
      username: 'reader',
      secret_id: 'mysql-crm',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.connection).toMatchObject({
      name: 'mysql-crm',
      type: 'mysql',
      project_id: FAKE_PROJECT,
      secret_id: 'mysql-crm',
      owner: 'agent-mcp',
    });
    expect(payload.connection_id).toMatch(/^cnx_/);
    expect(payload.notified).toBe(true);
    expect(fake.notifications().at(-1)?.['vars']).toMatchObject({
      action: 'create_connection',
      type: 'mysql',
      actor: 'agent-mcp',
    });
    // The body sent: the fields provided, neither project (it is in the path) nor owner.
    expect(fakeData.createdBodies().at(-1)).toEqual({
      name: 'mysql-crm',
      type: 'mysql',
      host: 'mysql.crm.internal',
      database: 'crm',
      username: 'reader',
      secret_id: 'mysql-crm',
    });
  });

  it('create_connection with kerberos_identity_id (ADR 0114, K2): the body carries it, the output too', async () => {
    const { payload, isError } = await call(harness, 'create_connection', {
      project_id: FAKE_PROJECT,
      name: 'hdfs-ad',
      type: 'hdfs',
      host: 'nn.ad.acme.fr',
      kerberos_identity_id: 'kid_svc',
      kerberos_service_principal: 'nn/_HOST@AD.ACME.FR',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(fakeData.createdBodies().at(-1)).toEqual({
      name: 'hdfs-ad',
      type: 'hdfs',
      host: 'nn.ad.acme.fr',
      kerberos_identity_id: 'kid_svc',
      kerberos_service_principal: 'nn/_HOST@AD.ACME.FR',
    });
    expect(payload.connection).toMatchObject({ kerberos_identity_id: 'kid_svc' });
  });

  it.each([
    [{ type: 'hdfs', host: 'nn.example', kerberos_principal: 'svc@AD.ACME.FR' }, 'kerberos_principal'],
    [{ type: 'hdfs', host: 'nn.example', kerberos_kdcs: ['dc1.ad.acme.fr'] }, 'kerberos_kdcs'],
    [{ type: 'hive-metastore', host: 'hms.example', secret_id: 'keytab-x' }, 'secret_id'],
    [
      { type: 'postgresql', host: 'pg', database: 'x', username: 'u', secret_id: 'pg-x' },
      'hdfs or hive-metastore',
    ],
  ])(
    'create_connection refuses before the network kerberos_identity_id with %o → %s',
    async (fields, named) => {
      const { payload, isError } = await call(harness, 'create_connection', {
        project_id: FAKE_PROJECT,
        name: 'mixed',
        kerberos_identity_id: 'kid_svc',
        ...fields,
      });
      expect(isError).toBe(true);
      expect(payload.message).toContain(named);
      expect(fakeData.createdBodies()).toHaveLength(0);
    },
  );

  it('create_connection, kerberos_identity_id not served: explicit 501, nothing created, deprecated route indicated', async () => {
    fake.respond('createConnection', {
      status: 501,
      headers: { 'Content-Type': 'application/json' },
      body: {
        code: 'feature_disabled',
        message: 'The "kerberos.identities" feature is not enabled on this installation.',
      },
    });
    const { payload, isError } = await call(harness, 'create_connection', {
      project_id: FAKE_PROJECT,
      name: 'hdfs-ad',
      type: 'hdfs',
      host: 'nn.ad.acme.fr',
      kerberos_identity_id: 'kid_svc',
    });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ kind: 'feature_disabled', status: 501 });
    expect(payload.hint).toContain('reason kerberos.identities');
    expect(payload.hint).toContain('kerberos_principal');
    expect(fake.notifications()).toHaveLength(0);
  });

  it.each([
    ['password', { password: 'p4ss' }],
    ['secret', { secret: 'p4ss' }],
    ['secret_value', { secret_value: 'p4ss' }],
    ['token', { token: 'p4ss' }],
    ['api_key', { api_key: 'p4ss' }],
    ['value', { value: 'p4ss' }],
  ])('create_connection REFUSES a %s field (a secret value) before the network', async (_name, extra) => {
    const result = await harness.client.callTool({
      name: 'create_connection',
      arguments: {
        project_id: FAKE_PROJECT,
        name: 'pg-x',
        type: 'postgresql',
        host: 'pg.internal',
        database: 'x',
        username: 'u',
        secret_id: 'pg-x',
        ...extra,
      },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('Input validation error');
    expect(JSON.stringify(result.content)).not.toContain('p4ss');
    expect(fakeData.createdBodies()).toHaveLength(0);
  });

  it.each([
    [{ type: 'postgresql', database: 'x', username: 'u', secret_id: 'pg-x' }, 'host'],
    [{ type: 's3' }, 'bucket_id'],
    [{ type: 'http' }, 'base_url'],
    [{ type: 'http', base_url: 'https://api.example', auth_type: 'bearer' }, 'secret_id'],
    [{ type: 'sftp', username: 'u', secret_id: 's' }, 'host'],
    [{ type: 'hdfs' }, 'host'],
    [{ type: 'hdfs', host: 'nn.example', secret_id: 'keytab-x' }, 'kerberos_principal'],
    [{ type: 'hdfs', host: 'nn.example', kerberos_principal: 'graal-svc@EXAMPLE.COM' }, 'kerberos_kdcs'],
    [{ type: 'hive-metastore' }, 'host'],
    [{ type: 'hive-metastore', host: 'hms.example', secret_id: 'keytab-x' }, 'kerberos_principal'],
    [{ type: 'hive-metastore', host: 'hms.example', rpc_port: 8020 }, 'rpc_port'],
    [{ type: 'hdfs', host: 'nn.example', catalog_sync: true }, 'catalog_sync'],
    [{ type: 'hdfs', host: 'nn.example', hive_version: '4' }, 'hive_version'],
    [{ type: 's3', bucket_id: 'bkt_conso', secret_id: 'x' }, 'secret_id'],
  ])(
    'create_connection refuses before the network a missing or extra field by type: %o → %s',
    async (fields, named) => {
      const { payload, isError } = await call(harness, 'create_connection', {
        project_id: FAKE_PROJECT,
        name: 'incomplete',
        ...fields,
      });
      expect(isError).toBe(true);
      expect(payload.message).toContain(named);
      expect(fakeData.createdBodies()).toHaveLength(0);
    },
  );

  it.each([
    [{ type: 'oracle-cloud' }],
    [{ base_url: 'https://user:p4ss@api.example' }],
    [{ port: 70000 }],
    [{ secret_id: 'Secret With Spaces' }],
  ])(
    'create_connection refuses in zod a type outside the enum, a URL carrying credentials, a malformed port or secret_id: %o',
    async (override) => {
      const result = await harness.client.callTool({
        name: 'create_connection',
        arguments: {
          project_id: FAKE_PROJECT,
          name: 'http-x',
          type: 'http',
          base_url: 'https://api.example',
          ...override,
        },
      });
      expect(result.isError).toBe(true);
      expect(fakeData.createdBodies()).toHaveLength(0);
    },
  );

  it('create_connection: the project guard refuses another project before the network', async () => {
    const restricted = await restrictedTo('prj_meteo');
    const { payload } = await restricted.call('create_connection', {
      project_id: FAKE_PROJECT,
      name: 's3-gold',
      type: 's3',
      bucket_id: 'bkt_conso',
    });
    expect(payload.kind).toBe('out_of_scope');
    expect(fakeData.createdBodies()).toHaveLength(0);
    await restricted.close();
  });
});

describe('catalog, lineage and quality (lot L07)', () => {
  it('search_catalog: search on table name and fields, bounded by limit', async () => {
    const byField = await call(harness, 'search_catalog', { search: 'temperature' });
    expect(byField.payload.tables.map((table: { table: string }) => table.table).sort()).toEqual([
      'conso_temp_daily',
      'temperature',
    ]);
    expect(byField.payload.tables[0]).toHaveProperty('matched_fields');
    const one = await call(harness, 'search_catalog', { limit: 1 });
    expect(one.payload.total).toBe(1);
    const refused = await harness.client.callTool({ name: 'search_catalog', arguments: { limit: 201 } });
    expect(refused.isError).toBe(true);
  });

  it('list_lineage_datasets filters by search; get_lineage returns nodes, edges, columns, masked URIs', async () => {
    const all = await call(harness, 'list_lineage_datasets');
    expect(all.payload.total).toBe(2);
    const filtered = await call(harness, 'list_lineage_datasets', { search: 'parquet' });
    expect(filtered.payload.datasets).toEqual([
      expect.objectContaining({ name: 'grand-est.parquet', quality_status: 'warning' }),
    ]);
    const { payload, isError } = await call(harness, 'get_lineage', {
      namespace: 's3://gold',
      name: 'grand-est.parquet',
      depth: 2,
    });
    expect(isError).toBe(false);
    expect(payload.nodes.map((node: { kind: string }) => node.kind)).toEqual(['dataset', 'job', 'dataset']);
    expect(payload.edges).toHaveLength(2);
    expect(payload.columns[0]).toMatchObject({ from_field: 'amount', to_field: 'amount' });
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.lineagePassword);
    expect(payload.nodes[0].namespace).toBe('postgres://etl:[redacted]@pg.ventes.internal:5432');
  });

  it('get_lineage: an unknown dataset → not_found LINEAGE_DATASET_NOT_FOUND, with the hint; depth out of bounds refused before the network', async () => {
    const missing = await call(harness, 'get_lineage', { namespace: 's3://gold', name: 'absent' });
    expect(missing.isError).toBe(true);
    expect(missing.payload).toMatchObject({
      kind: 'not_found',
      status: 404,
      code: 'LINEAGE_DATASET_NOT_FOUND',
    });
    expect(missing.payload.hint).toContain('list_lineage_datasets');
    const deep = await harness.client.callTool({
      name: 'get_lineage',
      arguments: { namespace: 's3://gold', name: 'grand-est.parquet', depth: 6 },
    });
    expect(deep.isError).toBe(true);
  });

  it('get_run_lineage returns the raw OpenLineage events, bounded, masked URIs; unknown run → not_found', async () => {
    const { payload } = await call(harness, 'get_run_lineage', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      limit: 1,
    });
    expect(payload).toMatchObject({ total: 2, truncated: true });
    expect(payload.events[0].eventType).toBe('COMPLETE');
    const full = await call(harness, 'get_run_lineage', { job_id: 'job_1a7e', run_id: 'run_1a7e_3310' });
    expect(JSON.stringify(full.payload)).not.toContain(PLANTED_SECRETS.lineagePassword);
    expect(full.payload.events[0].inputs[0].namespace).toContain('[redacted]');
    const missing = await call(harness, 'get_run_lineage', { job_id: 'job_1a7e', run_id: 'run_absent' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'RUN_NOT_FOUND' });
  });

  it('get_run_report: steps with normalized outcome, failures first, masked URIs; without a report → available false', async () => {
    const { payload, isError } = await call(harness, 'get_run_report', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({
      available: true,
      producer: 'extract',
      counts: { failure: 1, warning: 1, success: 1 },
    });
    expect(payload.steps.map((step: { id: string }) => step.id)).toEqual(['source:b', 'check:a', 'source:a']);
    expect(JSON.stringify(payload)).not.toContain('key:secret');
    const failures = await call(harness, 'get_run_report', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      only_failures: true,
      limit: 1,
    });
    expect(failures.payload).toMatchObject({ returned: 1, truncated: true });
    expect(failures.payload.steps[0].outcome).toBe('failure');
    const none = await call(harness, 'get_run_report', { job_id: 'job_8f2c', run_id: 'run_8f2c_1284' });
    expect(none.payload).toMatchObject({ available: false, steps: [], returned: 0 });
  });

  it('get_run_quality returns the status and report; a run without a report → not_found with a hint', async () => {
    const { payload } = await call(harness, 'get_run_quality', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
    });
    expect(payload.quality).toMatchObject({ status: 'warning', project_id: FAKE_PROJECT });
    expect(payload.quality.report.statistics).toMatchObject({ evaluated_expectations: 3 });
    const none = await call(harness, 'get_run_quality', { job_id: 'job_8f2c', run_id: 'run_8f2c_1284' });
    expect(none.isError).toBe(true);
    expect(none.payload).toMatchObject({ kind: 'not_found', status: 404 });
    expect(none.payload.hint).toContain('quality step');
  });
});

describe('preview of a low-code step (lot L07)', () => {
  it('preview_lowcode_step launches the preview (202), notifies; get_preview follows it until complete', async () => {
    const { payload, isError } = await call(harness, 'preview_lowcode_step', {
      job_id: 'job_lc01',
      task: 'filter',
      limit: 2,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ status: 'running', notified: true });
    expect(payload.preview_id).toMatch(/^prv_/);
    expect(payload.run_id).toMatch(/^run_prv_/);
    // Without a named infrastructure or GRAAL_MCP_INFRASTRUCTURE_ID, the backend takes that of the last run.
    expect(fakeData.previewBodies().at(-1)).toEqual({ task: 'filter', limit: 2 });
    expect(fake.notifications().at(-1)?.['vars']).toMatchObject({
      action: 'preview_lowcode_step',
      task: 'filter',
      actor: 'agent-mcp',
    });
    const done = await call(harness, 'get_preview', { job_id: 'job_lc01', preview_id: payload.preview_id });
    expect(done.payload.done).toBe(true);
    expect(done.payload.preview).toMatchObject({ status: 'complete', task_id: 'filter' });
    expect(done.payload.preview.result.rows).toHaveLength(2);
    expect(done.payload.preview.result.truncated).toBe(true);
  });

  it('preview_lowcode_step refuses before the POST: a step absent from the DAG, a job that is not low-code, a limit out of bounds', async () => {
    const unknown = await call(harness, 'preview_lowcode_step', { job_id: 'job_lc01', task: 'unknown' });
    expect(unknown.isError).toBe(true);
    expect(unknown.payload.message).toContain('read, filter, ecrire');
    const spark = await call(harness, 'preview_lowcode_step', { job_id: 'job_8f2c', task: 'read' });
    expect(spark.payload.kind).toBe('precondition_failed');
    const limit = await harness.client.callTool({
      name: 'preview_lowcode_step',
      arguments: { job_id: 'job_lc01', task: 'read', limit: 501 },
    });
    expect(limit.isError).toBe(true);
    const task = await harness.client.callTool({
      name: 'preview_lowcode_step',
      arguments: { job_id: 'job_lc01', task: '../read' },
    });
    expect(task.isError).toBe(true);
    expect(fakeData.previewBodies()).toHaveLength(0);
  });

  it('preview_lowcode_step: the project guard refuses a job of another project; unknown get_preview → not_found', async () => {
    const restricted = await restrictedTo('prj_meteo');
    const { payload } = await restricted.call('preview_lowcode_step', { job_id: 'job_lc01', task: 'read' });
    expect(payload.kind).toBe('out_of_scope');
    expect(fakeData.previewBodies()).toHaveLength(0);
    await restricted.close();
    const missing = await call(harness, 'get_preview', { job_id: 'job_lc01', preview_id: 'prv_absent' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'PREVIEW_NOT_FOUND' });
  });

  it('preview_lowcode_step passes the requested infrastructure to the backend', async () => {
    await call(harness, 'preview_lowcode_step', {
      job_id: 'job_lc01',
      task: 'ecrire',
      infrastructure_id: 'inf_k3d',
    });
    expect(fakeData.previewBodies().at(-1)).toEqual({ task: 'ecrire', infrastructure_id: 'inf_k3d' });
  });
});

describe('alerts of a job (workstream P2, 2026-10-19)', () => {
  it('set_job_notifications: new webhook → id and secret returned ONCE; the stored job has no secret', async () => {
    const result = await harness.client.callTool({
      name: 'set_job_notifications',
      arguments: {
        job_id: 'job_1a7e',
        on_failure: [
          {
            type: 'webhook',
            url: 'https://hooks.example.com/graal?token=dummy-token',
            include_log_tail: true,
          },
          { type: 'mail', to: 'ops@example.com' },
        ],
      },
    });
    exercised.add('set_job_notifications');
    const text = (result.content as Array<{ text: string }>)[0]!.text;
    expect(result.isError, text).not.toBe(true);
    const payload = JSON.parse(text);
    expect(payload.new_webhooks).toHaveLength(1);
    const secret = payload.new_webhooks[0].secret as string;
    expect(secret).toMatch(/^f{56}\d{8}$/u);
    // A single occurrence: the wrapped copy, never the job's field.
    expect(text.split(secret).length - 1).toBe(1);
    expect(payload.secret_notice).toMatch(/ONCE/u);
    expect(payload.signature.header).toContain('t=<unix seconds>,v1=');
    expect(text).not.toContain('dummy-token');
    expect(payload.notifications.on_failure[0]).toMatchObject({ type: 'webhook', include_log_tail: true });
    expect(payload.notifications.on_failure[0].secret).toBeUndefined();
    const stored = fake.jobs().find((job) => job.id === 'job_1a7e')!;
    expect(JSON.stringify(stored.notifications)).not.toContain(secret);
    expect(stored.notifications?.['on_failure']?.[0]?.['id']).toBe(payload.new_webhooks[0].id);
    expect(JSON.stringify(fake.notifications())).not.toContain(secret);
  });

  it('a webhook designated by its id keeps secret and headers; an Event Hub in place is kept; an unknown id counts as a new one', async () => {
    const stored = fake.jobs().find((job) => job.id === 'job_1a7e')!;
    stored.notifications = {
      on_failure: [
        {
          type: 'webhook',
          id: 'ntf_existing',
          url: 'https://old.example.com',
          headers: { Authorization: 'Bearer dummy-token' },
        },
        { type: 'eventhub', connection_string: 'Endpoint=sb://x/;SharedAccessKey=dummy-key' },
      ],
    };
    const { payload, isError } = await call(harness, 'set_job_notifications', {
      job_id: 'job_1a7e',
      on_failure: [{ type: 'webhook', id: 'ntf_existing', url: 'https://new.example.com/hook' }],
      on_success: [{ type: 'webhook', id: 'ntf_of_another_job', url: 'https://other.example.com' }],
    });
    expect(isError).toBe(false);
    const after = fake.jobs().find((job) => job.id === 'job_1a7e')!.notifications!;
    expect(after['on_failure']?.[0]).toMatchObject({
      id: 'ntf_existing',
      url: 'https://new.example.com/hook',
      headers: { Authorization: 'Bearer dummy-token' },
    });
    expect(after['on_failure']?.[1]?.['type']).toBe('eventhub');
    expect(after['on_success']?.[0]?.['id']).not.toBe('ntf_of_another_job');
    expect(payload.new_webhooks.map((item: { event: string }) => item.event)).toEqual(['on_success']);
    expect(JSON.stringify(payload)).not.toContain('dummy-token');
    expect(JSON.stringify(payload)).not.toContain('dummy-key');
  });

  it('a former webhook (without id) sent back as is remains unsigned: no invisible secret created', async () => {
    const stored = fake.jobs().find((job) => job.id === 'job_1a7e')!;
    stored.notifications = {
      on_failure: [{ type: 'webhook', url: 'https://legacy.example.com', method: 'POST' }],
    };
    const { payload, isError } = await call(harness, 'set_job_notifications', {
      job_id: 'job_1a7e',
      on_failure: [{ type: 'webhook', url: 'https://legacy.example.com' }],
    });
    expect(isError).toBe(false);
    expect(payload.new_webhooks).toEqual([]);
    expect(
      fake.jobs().find((job) => job.id === 'job_1a7e')!.notifications?.['on_failure']?.[0]?.['id'],
    ).toBeUndefined();
  });

  it('refusal before the network: log tail outside failure; ai type unknown to the tool', async () => {
    const tail = await harness.client.callTool({
      name: 'set_job_notifications',
      arguments: {
        job_id: 'job_1a7e',
        on_success: [{ type: 'webhook', url: 'https://h.example.com', include_log_tail: true }],
      },
    });
    expect(tail.isError).toBe(true);
    const ai = await harness.client.callTool({
      name: 'set_job_notifications',
      arguments: { job_id: 'job_1a7e', on_failure: [{ type: 'ai', key: 'dummy-key' }] },
    });
    expect(ai.isError).toBe(true);
  });
});

describe('devices edge (ADR 0085, lot E5)', () => {
  const planted = [
    PLANTED_SECRETS.privateKey,
    PLANTED_SECRETS.kubeconfig,
    PLANTED_SECRETS.certificate,
    PLANTED_SECRETS.enrollmentCode,
    PLANTED_SECRETS.installCommand,
    PLANTED_SECRETS.propertyPassword,
  ];

  it('list_devices: name, id, location, mode, presence, version, trusted — and nothing of what the fake planted', async () => {
    const { payload, isError } = await call(harness, 'list_devices');
    expect(isError).toBe(false);
    expect(payload).toMatchObject({ total: 2, page: 0, pages: 1 });
    expect(payload.devices).toEqual([
      {
        id: 'dev_metz01',
        name: 'substation-metz',
        location: 'Metz',
        country: 'FR',
        mode: 'agent',
        online: true,
        last_seen: '2026-10-19T08:59:30Z',
        agent_version: '0.1.0',
        trusted: false,
        labels: { site: 'metz', role: 'sensors' },
      },
      {
        id: 'dev_nancy02',
        name: 'workshop-nancy',
        location: 'Nancy',
        country: 'FR',
        // A device pushed by kubeconfig has no signed presence: `null`, not `false`.
        mode: 'kubeconfig',
        online: null,
        last_seen: null,
        agent_version: null,
        trusted: true,
        labels: { site: 'nancy' },
      },
    ]);
    const text = JSON.stringify(payload);
    for (const value of planted) expect(text).not.toContain(value);
    // `kubeconfig` is also a VALUE of `mode`: we look for the key, followed by its colon.
    for (const key of ['private_key', 'kubeconfig', 'properties', 'metadata', 'context', 'target'])
      expect(text).not.toContain(`"${key}":`);
  });

  it('list_devices passes page and size to the contract', async () => {
    const seen = await capturedQueries(async () => {
      await call(harness, 'list_devices', { page: 0, size: 1 });
    });
    expect(seen['/devices']).toEqual({ page: '0', size: '1' });
  });

  it('get_device: the record, without key, certificate, kubeconfig or install command', async () => {
    const agent = await call(harness, 'get_device', { device_id: 'dev_metz01' });
    expect(agent.isError).toBe(false);
    expect(agent.payload.device).toEqual({
      id: 'dev_metz01',
      name: 'substation-metz',
      type: 'edge',
      description: 'Box of the Metz substation.',
      location: 'Metz',
      country: 'FR',
      mode: 'agent',
      online: true,
      last_seen: '2026-10-19T08:59:30Z',
      agent_version: '0.1.0',
      trusted: false,
      labels: { site: 'metz', role: 'sensors' },
      allowed_instance_types: ['edge-small'],
      created: '2026-10-19T07:00:00Z',
      updated: '2026-10-19T07:00:00Z',
    });
    const pushed = await call(harness, 'get_device', { device_id: 'dev_nancy02' });
    expect(pushed.payload.device).toMatchObject({ mode: 'kubeconfig', target: { type: 'kubernetes' } });
    const text = JSON.stringify([agent.payload, pushed.payload]);
    for (const value of planted) expect(text).not.toContain(value);
  });

  it('unknown get_device → not_found with the contract code and a hint to list_devices', async () => {
    const { payload, isError } = await call(harness, 'get_device', { device_id: 'dev_absent' });
    expect(isError).toBe(true);
    // The net does NOT mask an error's `code`: only an enrollment code (XXXX-XXXX) is.
    expect(payload).toMatchObject({ kind: 'not_found', code: 'DEVICE_NOT_FOUND' });
    expect(payload.hint).toContain('list_devices');
  });

  it('get_device refuses an identifier that would change the path, before the network (zod schema)', async () => {
    const seen = await capturedQueries(async () => {
      // A schema refusal returns a protocol error text ("MCP error …"), not a JSON payload.
      const result = await harness.client.callTool({
        name: 'get_device',
        arguments: { device_id: '../jobs' },
      });
      expect(result.isError).toBe(true);
      expect(JSON.stringify(result.content)).toContain('device_id');
    });
    expect(Object.keys(seen)).toEqual([]);
  });

  it('run_job on a device: device_id goes ALONE (without infrastructure), and both together are refused before the network', async () => {
    const run = await call(harness, 'run_job', { job_id: 'job_1a7e', device_id: 'dev_metz01' });
    expect(run.isError).toBe(false);
    expect(run.payload).toMatchObject({ device_id: 'dev_metz01', status: 'queued' });
    expect(run.payload.infrastructure_id).toBeUndefined();
    expect(run.payload.run.device_id).toBe('dev_metz01');
    expect(run.payload.run.infrastructure_id).toBeUndefined();

    const seen = await capturedQueries(async () => {
      const both = await call(harness, 'run_job', {
        job_id: 'job_1a7e',
        device_id: 'dev_metz01',
        infrastructure_id: 'inf_k3d',
      });
      expect(both.isError).toBe(true);
      expect(both.payload.message).toContain('not both');
    });
    expect(Object.keys(seen)).toEqual([]);

    const unknown = await call(harness, 'run_job', { job_id: 'job_1a7e', device_id: 'dev_absent' });
    expect(unknown.isError).toBe(true);
    expect(unknown.payload.code).toBe('DEVICE_NOT_FOUND');
  });

  it('the safety net masks the secrets of an enrollment (ADR 0085), not the code of an error', () => {
    const enrollment = {
      id: 'enr_1',
      code: 'K7QM-3XRT',
      install_command: 'curl … | sudo sh -s -- --code K7QM-3XRT',
      device_certificate: 'certificate',
      platform_public_key: 'public key',
      device: { private_key: 'key', target: { kubeconfig: 'apiVersion: v1', 'client-key-data': 'abc' } },
    };
    expect(redactSecrets(enrollment)).toEqual({
      id: 'enr_1',
      code: REDACTED,
      install_command: REDACTED,
      device_certificate: REDACTED,
      platform_public_key: 'public key',
      device: { private_key: REDACTED, target: { kubeconfig: REDACTED, 'client-key-data': REDACTED } },
    });
    for (const code of ['DEVICE_NOT_FOUND', 'feature_disabled', 'ENROLLMENT_REFUSED', 'AB1O-2345']) {
      expect(redactSecrets({ code })).toEqual({ code });
    }
  });
});

describe('import Oozie (ADR 0105, H5)', () => {
  it('import_oozie: dry run by default, report returned; applying without an instance type is refused before the network', async () => {
    const dry = await call(harness, 'import_oozie', {
      project_id: FAKE_PROJECT,
      workflow_xml: '<workflow-app name="ventes"><start to="a"/></workflow-app>',
    });
    expect(dry.isError).toBe(false);
    expect(dry.payload.report).toMatchObject({ dry_run: true, translated_actions: 1 });
    expect(dry.payload.report.untranslated[0]).toMatchObject({ type: 'pig' });
    const refused = await call(harness, 'import_oozie', {
      project_id: FAKE_PROJECT,
      workflow_xml: '<workflow-app name="ventes"><start to="a"/></workflow-app>',
      dry_run: false,
    });
    expect(refused.isError).toBe(true);
    expect(refused.payload.message).toContain('instance_type');
  });

  it('import_oozie: an applied coordinator goes out with an infrastructure (a cron without a target is refused)', async () => {
    const applied = await call(harness, 'import_oozie', {
      project_id: FAKE_PROJECT,
      workflow_xml: '<workflow-app name="ventes"><start to="a"/></workflow-app>',
      coordinator_xml: '<coordinator-app name="ventes" frequency="${coord:days(1)}"/>',
      instance_type: 'small',
      dry_run: false,
    });
    expect(applied.isError).toBe(false);
    expect(applied.payload.report).toMatchObject({ dry_run: false });
  });
});

describe('coverage', () => {
  it('every tool added by ADR 0022 has been called by this file', () => {
    // The ADR 0080 tools have their own files (`tools-ai.test.ts`, `agents.test.ts`).
    // Those of the catalog governance layer too (`tools-catalog.test.ts`), and those of
    // workflow writing (`tools-workflows.test.ts`, ADR 0102).
    const added = TOOLS.map((tool) => tool.name).filter(
      (name) =>
        !(LIVE_TOOLS as readonly string[]).includes(name) &&
        !(IA_TOOLS as readonly string[]).includes(name) &&
        !CATALOG_TOOL_NAMES.includes(name) &&
        !WORKFLOW_TOOL_NAMES.includes(name) &&
        // ADR 0120: managed data stores have their own file (`tools-datastores.test.ts`).
        !DATASTORE_TOOL_NAMES.includes(name),
    );
    expect(added.filter((name) => !exercised.has(name))).toEqual([]);
  });
});

describe('reader ZIP', () => {
  it('refuses what is not an archive', () => {
    expect(() => readZip(new Uint8Array(40))).toThrow(/ZIP/);
  });
});
