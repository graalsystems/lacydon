// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { PreconditionError } from '../src/api/errors.ts';
import { fake } from '../src/testing/fake-api.ts';
import { resolveIdentity } from '../src/tools/shared.ts';
import type { ToolContext } from '../src/tools/types.ts';
import { DEFAULT_TOOL_COUNT, TOOL_COUNT } from '../src/tools/index.ts';
import {
  connect,
  FAKE_CLIENT_ID,
  FAKE_CLIENT_SECRET,
  FAKE_KEYCLOAK_URL,
  FAKE_PROJECT,
  FAKE_REALM,
  FAKE_TENANT,
  msw,
  testConfig,
  type Harness,
} from './harness.ts';

/**
 * Each tool is exercised by a **real MCP client** (the SDK's `Client`) connected to the server through
 * an in-memory transport: discovery, input schema, call, reading the result.
 * The API behind is the fake of `src/testing/fake-api.ts`, served by MSW.
 *
 * None of this has been exercised against a real `graal-api`: it has never started.
 */

let harness: Harness;

beforeAll(() => msw.listen({ onUnhandledRequest: 'error' }));
afterEach(() => msw.resetHandlers());
afterAll(() => msw.close());

beforeEach(async () => {
  fake.reset();
  harness = await connect();
});
afterEach(async () => {
  await harness.close();
});

describe('discovery', () => {
  it('exposes the tools without the destructive ones by default, with their annotations', async () => {
    const { tools } = await harness.client.listTools();
    expect(tools).toHaveLength(DEFAULT_TOOL_COUNT);
    const write = tools.filter((tool) => tool.annotations?.readOnlyHint === false);
    expect(write.map((tool) => tool.name).sort()).toEqual([
      'certify_table',
      'comment_activity',
      'create_backfill',
      'create_connection',
      'create_datastore',
      'create_endpoint',
      'create_job',
      'create_session',
      'create_trigger',
      'create_workflow',
      'create_workspace',
      'decide_workflow_step',
      'follow_resource',
      'import_oozie',
      'preview_lowcode_step',
      'register_model_version',
      'rerun_run',
      'run_job',
      'run_session_cell',
      'run_workflow',
      'scale_datastore',
      'scale_endpoint',
      'schedule_job',
      'schedule_workflow',
      'set_column_classification',
      'set_job_notifications',
      'set_model_version_stage',
      'set_table_description',
      'set_table_owner',
      'set_table_tags',
      'start_datastore',
      'start_workspace',
      'stop_datastore',
      'stop_workspace',
      'synchronize_catalog',
      // 2026-11-26: a write — testing a kerberized or http-in-run connection launches a run.
      'test_connection',
      'update_workflow',
      'upload_bucket_file',
      'upload_code',
    ]);
    // Without GRAAL_MCP_ALLOW_DESTRUCTIVE, no destructive tool is even announced.
    expect(tools.every((tool) => tool.annotations?.destructiveHint === false)).toBe(true);
    expect(
      tools
        .filter((tool) => tool.annotations?.readOnlyHint)
        .every((tool) => tool.annotations?.idempotentHint),
    ).toBe(true);
  });

  it('the server instructions announce the right number of tools and the absence of destructive tools', async () => {
    const instructions = harness.client.getInstructions() ?? '';
    expect(instructions).toContain(`${DEFAULT_TOOL_COUNT} tools`);
    expect(instructions).toContain('No destructive tool is exposed');
  });

  it('with GRAAL_MCP_ALLOW_DESTRUCTIVE=1, the 7 destructive tools appear, annotated as such', async () => {
    const session = await connect(testConfig({ GRAAL_MCP_ALLOW_DESTRUCTIVE: '1' }));
    const { tools } = await session.client.listTools();
    expect(tools).toHaveLength(TOOL_COUNT);
    const destructive = tools.filter((tool) => tool.annotations?.destructiveHint === true);
    expect(destructive.map((tool) => tool.name).sort()).toEqual([
      'cancel_backfill',
      'cancel_run',
      'cancel_workflow_run',
      'delete_bucket_file',
      'delete_session',
      'delete_trigger',
      'delete_workspace',
    ]);
    for (const tool of destructive) {
      expect(tool.annotations).toMatchObject({ readOnlyHint: false, idempotentHint: true });
    }
    expect(session.client.getInstructions()).toContain('including 7 destructive');
    await session.close();
  });

  it('an unregistered destructive tool is unknown to the server', async () => {
    const result = await harness.client.callTool({
      name: 'delete_workspace',
      arguments: { workspace_id: 'wks_jupyter' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('delete_workspace');
  });
});

describe('read tools', () => {
  it('list_projects returns the projects of the tenant', async () => {
    const { payload, isError } = await harness.call('list_projects');
    expect(isError).toBe(false);
    expect(payload.tenant).toBe('energie-demo');
    expect(payload.projects.map((project: { id: string }) => project.id)).toContain(FAKE_PROJECT);
  });

  it('list_jobs paginates: page 0 size 1, then page 1', async () => {
    const first = await harness.call('list_jobs', { project_id: FAKE_PROJECT, page: 0, size: 1 });
    expect(first.payload).toMatchObject({ total: 2, page: 0, size: 1, pages: 2 });
    expect(first.payload.jobs).toHaveLength(1);
    const second = await harness.call('list_jobs', { project_id: FAKE_PROJECT, page: 1, size: 1 });
    expect(second.payload.jobs[0].id).not.toBe(first.payload.jobs[0].id);
  });

  it('list_jobs without project_id goes through GET /jobs and filters by type', async () => {
    const { payload } = await harness.call('list_jobs', { type: 'python' });
    expect(payload.jobs.map((job: { name: string }) => job.name)).toEqual(['eco2mix-ingest']);
  });

  it('get_job returns the full definition', async () => {
    const { payload } = await harness.call('get_job', { job_id: 'job_8f2c' });
    expect(payload.job).toMatchObject({ id: 'job_8f2c', options: { type: 'spark' } });
  });

  it('get_run without run_id returns the most recent run', async () => {
    const { payload } = await harness.call('get_run', { job_id: 'job_8f2c' });
    expect(payload.run.id).toBe('run_8f2c_1284');
  });

  it('get_run passes up the explicit reason of a failure (#1048): cut off at max duration, not a code failure', async () => {
    const failure = {
      reason: 'DEADLINE_EXCEEDED',
      message: 'Run stopped: it reached its maximum duration of 120 s (DEADLINE_EXCEEDED).',
      max_duration_seconds: 120,
    };
    fake.runs().push({
      id: 'run_1a7e_3311',
      job_id: 'job_1a7e',
      project_id: FAKE_PROJECT,
      status: 'failed',
      created: new Date().toISOString(),
      updated: new Date().toISOString(),
      metadata: { duration_seconds: 120, failure },
    });
    const { payload } = await harness.call('get_run', { job_id: 'job_1a7e', run_id: 'run_1a7e_3311' });
    expect(payload.failure).toEqual(failure);
    expect(payload.run.metadata.failure).toEqual(failure);

    const plain = await harness.call('get_run', { job_id: 'job_1a7e', run_id: 'run_1a7e_3310' });
    expect(plain.payload.failure).toBeUndefined();
  });

  it('get_run_logs follows the cursor: the second call returns nothing more', async () => {
    const first = await harness.call('get_run_logs', { job_id: 'job_1a7e', run_id: 'run_1a7e_3310' });
    expect(first.payload.returned).toBe(40);
    expect(first.payload.next_cursor).toBe('40');
    const second = await harness.call('get_run_logs', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      cursor: first.payload.next_cursor,
    });
    expect(second.payload.returned).toBe(0);
  });

  it('get_run_logs truncates beyond `limit`, keeping the end', async () => {
    const { payload } = await harness.call('get_run_logs', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      limit: 5,
    });
    expect(payload.truncated).toBe(true);
    expect(payload.entries).toHaveLength(5);
    expect(payload.total_available).toBe(40);
  });

  it('get_run_logs `wait_seconds`: finished run → the whole log via the stream, `ended` and the final status', async () => {
    const { payload } = await harness.call('get_run_logs', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      wait_seconds: 10,
    });
    expect(payload.ended).toBe(true);
    expect(payload.status).toBe('succeeded');
    expect(payload.total_available).toBe(40);
    expect(payload.next_cursor).toBe('40');
    expect(payload.waited_ms).toBeLessThan(5_000);
  });

  it('get_run_logs `wait_seconds`: running run without a new line → returns at the deadline, no end', async () => {
    const { payload } = await harness.call('get_run_logs', {
      job_id: 'job_8f2c',
      run_id: 'run_8f2c_1284',
      cursor: '13',
      wait_seconds: 1,
    });
    expect(payload.ended).toBe(false);
    expect(payload.status).toBe('running');
    expect(payload.returned).toBe(0);
    expect(payload.next_cursor).toBe('13');
  });

  it('get_run_logs `wait_seconds`: stream disabled (501) → a plain cursor read', async () => {
    fake.respond('streamLogs', {
      status: 501,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'feature_disabled', message: 'disabled' },
    });
    const { payload } = await harness.call('get_run_logs', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      wait_seconds: 5,
    });
    expect(payload.streamed).toBe(false);
    expect(payload.total_available).toBe(40);
  });

  it('list_catalog goes down the 4 levels, each designated by the id of the previous level', async () => {
    type Entry = { id: string; name: string; technical_name: string };
    const layers = await harness.call('list_catalog');
    expect(layers.payload.level).toBe('layers');
    expect(layers.payload.layers.map((layer: Entry) => layer.technical_name)).toEqual(['bronze', 'gold']);
    const bronze = (layers.payload.layers as Entry[]).find((layer) => layer.technical_name === 'bronze')!;

    const databases = await harness.call('list_catalog', { layer: bronze.id });
    expect(databases.isError).toBe(false);
    const eco2mix = (databases.payload.databases as Entry[])[0]!;
    expect(eco2mix.technical_name).toBe('eco2mix');

    const tables = await harness.call('list_catalog', { layer: bronze.id, database: eco2mix.id });
    const consumption = (tables.payload.tables as Entry[]).find(
      (table) => table.technical_name === 'conso_regionale',
    )!;
    expect(consumption).toBeTruthy();

    const fields = await harness.call('list_catalog', {
      layer: bronze.id,
      database: eco2mix.id,
      table: consumption.id,
    });
    expect(fields.payload.fields.map((field: { name: string }) => field.name)).toContain('eolien');
  });

  it('list_catalog: the displayed `name` of a layer, refused by the API (404), is resolved by the tool', async () => {
    // Measured on 2026-09-28: `GET /layers/Raw/databases` → 404 LAYER_NOT_FOUND, the "Raw" layer
    // having "raw" as technical_name. The fake reproduces this refusal (id or technical_name); since
    // 2026-10-19 the tool rereads the layers on 404 and replays with the technical_name.
    const layers = await harness.call('list_catalog');
    const bronze = (layers.payload.layers as Array<{ id: string; name: string; technical_name: string }>)[0]!;
    expect(bronze.name).not.toBe(bronze.id);
    expect(bronze.name).not.toBe(bronze.technical_name);
    const { payload, isError } = await harness.call('list_catalog', { layer: bronze.name });
    expect(isError).toBe(false);
    expect(payload.level).toBe('databases');
    expect(payload.resolved).toMatchObject({ layer: bronze.technical_name });
    expect(payload.resolved_from).toMatchObject({ layer: bronze.name });
    expect(payload.databases.length).toBeGreaterThan(0);

    const tables = await harness.call('list_catalog', { layer: 'BRONZE', database: 'Eco2mix' });
    expect(tables.isError).toBe(false);
    expect(tables.payload.resolved).toMatchObject({ layer: 'bronze', database: 'eco2mix' });

    const unknown = await harness.call('list_catalog', { layer: 'Argent' });
    expect(unknown.isError).toBe(true);
    expect(unknown.payload).toMatchObject({ status: 404, code: 'LAYER_NOT_FOUND' });
    expect(unknown.payload.hint).toContain('bronze');
  });

  it('list_catalog refuses an inconsistent combination without calling the API', async () => {
    const { payload, isError } = await harness.call('list_catalog', { database: 'eco2mix' });
    expect(isError).toBe(true);
    expect(payload.message).toContain('`database` requires `layer`');
  });

  it('list_bucket_files lists the buckets then a path', async () => {
    const buckets = await harness.call('list_bucket_files');
    expect(buckets.payload.buckets.map((bucket: { id: string }) => bucket.id)).toContain('bkt_conso');
    const files = await harness.call('list_bucket_files', { bucket_id: 'bkt_conso', path: '/raw' });
    expect(files.payload.files[0].name).toBe('eco2mix-2026-09.csv');
  });

  it('get_costs returns the amount, its currency and the breakdown', async () => {
    const { payload } = await harness.call('get_costs');
    expect(payload.amount).toBe(1284.5);
    expect(payload.currency).toBe('EUR');
    expect(payload.costs.amount).toBe(1284.5);
    expect(payload.costs.by_type.spark).toBeGreaterThan(0);
  });
});

describe('write tools', () => {
  it('upload_code uploads the file and returns its key — without a project, nobody to notify', async () => {
    const content = Buffer.from('print("bonjour")\n').toString('base64');
    const { payload, isError } = await harness.call('upload_code', {
      filename: 'aggregate_grand_est.py',
      content,
    });
    expect(isError).toBe(false);
    expect(payload.code_key).toMatch(/^lib_/);
    // An upload touches no project: without GRAAL_MCP_PROJECT_ID or GRAAL_MCP_NOTIFY_TO,
    // there is nobody to address the notification to, and the tool says so instead of keeping quiet.
    expect(payload.notified).toBe(false);
    expect(payload.notification_error).toContain('no recipient');
    expect(fake.libraries()[0]).toMatchObject({ filename: 'aggregate_grand_est.py' });
  });

  it('upload_code notifies the owner of the configured project (demo: previsions)', async () => {
    const session = await connect(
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
    const { payload } = await session.call('upload_code', {
      filename: 'aggregate_grand_est.py',
      content: Buffer.from('print("bonjour")\n').toString('base64'),
    });
    expect(payload.notified).toBe(true);
    expect(payload.notified_users).toEqual(['usr_camille']);
    await session.close();
  });

  it('upload_code refuses empty content', async () => {
    const { payload, isError } = await harness.call('upload_code', { filename: 'empty.py', content: '====' });
    expect(isError).toBe(true);
    expect(payload.message).toContain('empty');
  });

  it('create_job creates a python job labeled "agent"', async () => {
    const { payload } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'aggregate-grand-est',
      type: 'python',
      module: 'aggregate_grand_est.py',
      code_key: 'lib_test',
    });
    expect(payload.job_id).toMatch(/^job_/);
    expect(payload.job.labels['graal.systems/created-by']).toBe('agent');
    expect(payload.job.libraries).toEqual([{ type: 'file', key: 'lib_test' }]);
    expect(payload.notified).toBe(true);
  });

  it('create_job refuses an unknown runtime already at schema validation', async () => {
    const result = await harness.client.callTool({
      name: 'create_job',
      arguments: { project_id: FAKE_PROJECT, name: 'x', type: 'cobol' },
    });
    expect(result.isError).toBe(true);
    const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
    expect(text).toContain('Input validation error');
    expect(text).toContain('"python"|"spark"|"bash"|"lowcode"|"flink"|"beam"');
    expect(text).toContain(
      '"docker"|"tensorflow"|"pytorch"|"mxnet"|"xgboost"|"knime"|"airflow"|"sql"|"ray"|"sas"|"hadoop-assess"|"hdfs-copy"|"iceberg-migration"|"compare"|"kafka-mirror"|"dlt"',
    );
    // The job was not created: the refusal comes before any network call.
    expect(fake.jobs().some((job) => job.name === 'x')).toBe(false);
  });

  it('create_job creates a flink job on a standalone cluster: code_key becomes the main jar', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'flink-count',
      type: 'flink',
      code_key: 'lib_flink',
      main_class_name: 'com.example.Count',
      number_task_managers: 2,
      conf: { 'pipeline.name': 'count' },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'flink',
      main_library: { type: 'file', key: 'lib_flink' },
      main_class_name: 'com.example.Count',
      number_task_managers: 2,
      conf: { 'pipeline.name': 'count' },
    });
    expect(payload.job.libraries).toBeUndefined();
  });

  it('create_job creates an apachesqoop job (password by secret) and a docker job', async () => {
    const sqoop = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'import-conso',
      type: 'apachesqoop',
      command: 'import --connect jdbc:postgresql://h/d --table conso --target-dir s3a://b/conso',
      password_env: 'PG_PASSWORD',
      secrets: ['sec_pg'],
    });
    expect(sqoop.isError).toBe(false);
    expect(sqoop.payload.job.options).toMatchObject({ type: 'apachesqoop', password_env: 'PG_PASSWORD' });
    expect(sqoop.payload.job.secrets).toEqual(['sec_pg']);
    const docker = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'processing',
      type: 'docker',
      image: 'registry.example.com/team/processing:1.0.0',
      command: 'python -m processing',
    });
    expect(docker.isError).toBe(false);
    expect(docker.payload.job.options).toMatchObject({
      type: 'docker',
      image: 'registry.example.com/team/processing:1.0.0',
    });
  });

  it('create_job refuses a JVM job without jar, a hive job without script, a docker job without image', async () => {
    for (const [type, expectedValue] of [
      ['spring-batch', '`code_key`'],
      ['hive', '`lines`'],
      ['docker', '`image`'],
      ['apachesqoop', '`command`'],
    ] as const) {
      const { payload, isError } = await harness.call('create_job', {
        project_id: FAKE_PROJECT,
        name: `x-${type}`,
        type,
      });
      expect(isError, type).toBe(true);
      expect(payload.message).toContain(expectedValue);
    }
  });

  it('create_job lowcode passes on the mode (java, flink, beam run since lot L04)', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'dag-java',
      type: 'lowcode',
      mode: 'java',
      definition: { id: 'dag', tasks: [] },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({ type: 'lowcode', mode: 'java' });
  });

  it('create_job creates a distributed pytorch job on GPU (lot L05, ADR 0048)', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'conso-training',
      type: 'pytorch',
      module: 'train.py',
      code_key: 'lib_train',
      number_replicas: 2,
      gpu: true,
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'pytorch',
      module: 'train.py',
      number_replicas: 2,
      gpu: true,
    });
    expect(payload.job.libraries).toEqual([{ type: 'file', key: 'lib_train' }]);
  });

  it('create_job creates a local ray job: .py file in `file`, dotted module in `module_name`', async () => {
    const uploadedFile = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'ray-file',
      type: 'ray',
      module: 'compute.py',
      code_key: 'lib_ray',
    });
    expect(uploadedFile.isError).toBe(false);
    expect(uploadedFile.payload.job.options).toMatchObject({ type: 'ray', file: 'compute.py' });
    expect(uploadedFile.payload.job.options.module_name).toBeUndefined();
    expect(uploadedFile.payload.job.libraries).toEqual([{ type: 'file', key: 'lib_ray' }]);
    // Local Ray: no cluster field is sent as long as `number_workers` is not requested.
    expect(uploadedFile.payload.job.options.number_workers).toBeUndefined();

    const module = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'ray-module',
      type: 'ray',
      module: 'main',
      package_name: 'agregat',
      code_key: 'lib_ray',
    });
    expect(module.isError).toBe(false);
    expect(module.payload.job.options).toMatchObject({
      type: 'ray',
      module_name: 'main',
      package_name: 'agregat',
    });
    expect(module.payload.job.options.file).toBeUndefined();
  });

  it('create_job creates a distributed ray job: number_workers goes in the options (head + N workers backend side)', async () => {
    const distributed = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'ray-distributed',
      type: 'ray',
      module: 'compute.py',
      code_key: 'lib_ray',
      number_workers: 3,
    });
    expect(distributed.isError).toBe(false);
    expect(distributed.payload.job.options).toMatchObject({
      type: 'ray',
      file: 'compute.py',
      number_workers: 3,
    });
  });

  it('create_job refuses before the network: number_workers on a type other than ray', async () => {
    const before = fake.jobs().length;
    const cases: Array<[Record<string, unknown>, string]> = [
      [{ type: 'python', module: 'a.py', number_workers: 2 }, '`number_workers`'],
    ];
    for (const [extra, fragment] of cases) {
      const { payload, isError } = await harness.call('create_job', {
        project_id: FAKE_PROJECT,
        name: 'refuse',
        ...extra,
      });
      expect(isError).toBe(true);
      expect(JSON.stringify(payload)).toContain(fragment);
    }
    expect(fake.jobs().length).toBe(before);
  });

  it('create_job refuses before the network: ray without module, ray on GPU, package_name outside ray', async () => {
    const before = fake.jobs().length;
    const cases: Array<[Record<string, unknown>, string]> = [
      [{ type: 'ray' }, '`module`'],
      [{ type: 'ray', module: 'a.py', gpu: true }, 'no GPU image'],
      [{ type: 'python', module: 'a.py', package_name: 'p' }, '`package_name`'],
    ];
    for (const [extra, fragment] of cases) {
      const { payload, isError } = await harness.call('create_job', {
        project_id: FAKE_PROJECT,
        name: 'refuse',
        ...extra,
      });
      expect(isError).toBe(true);
      expect(JSON.stringify(payload)).toContain(fragment);
    }
    expect(fake.jobs().length).toBe(before);
  });

  it('create_job creates a knime job (archive in the options) and a sql job to a table', async () => {
    const knime = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'knime-count',
      type: 'knime',
      code_key: 'lib_knime',
      workflow: 'CountIf',
    });
    expect(knime.isError).toBe(false);
    expect(knime.payload.job.options).toMatchObject({
      type: 'knime',
      workflow: 'CountIf',
      archive: { type: 'file', key: 'lib_knime' },
    });
    expect(knime.payload.job.libraries).toBeUndefined();

    const sql = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'by-region',
      type: 'sql',
      datawarehouse_id: 'dw_1',
      statement: 'SELECT region, avg(t) FROM temperature GROUP BY region',
      output: 'table',
      table: 'by_region',
      mode: 'replace',
    });
    expect(sql.isError).toBe(false);
    expect(sql.payload.job.options).toMatchObject({
      type: 'sql',
      datawarehouse_id: 'dw_1',
      output: 'table',
      table: 'by_region',
      mode: 'replace',
    });
  });

  it('create_job refuses before the network: ML without module, gpu on mxnet, sql to a table without a table', async () => {
    const before = fake.jobs().length;
    const cases: Array<[Record<string, unknown>, string]> = [
      [{ type: 'tensorflow' }, '`module`'],
      [{ type: 'mxnet', module: 'm.py', gpu: true }, '`gpu`'],
      [{ type: 'knime', code_key: 'k' }, '`workflow`'],
      [{ type: 'airflow', code_key: 'd' }, '`dag_id`'],
      [{ type: 'hadoop-assess', assess_sources: {} }, '`assess_sources`'],
      [{ type: 'hdfs-copy' }, '`hdfs_copy`'],
      [{ type: 'iceberg-migration' }, '`iceberg_migration`'],
      [{ type: 'compare' }, '`compare`'],
      [{ type: 'kafka-mirror' }, '`kafka_mirror`'],
      [{ type: 'dlt' }, '`dlt`'],
      [
        { type: 'dlt', dlt: { repository: { url: 'https://g.example/p.git' } } },
        '`dlt.module` OR `dlt.file`',
      ],
      [
        { type: 'dlt', dlt: { repository: { url: 'https://g.example/p.git' }, module: 'a', file: 'b.py' } },
        '`dlt.module` OR `dlt.file`',
      ],
      [
        { type: 'dlt', dlt: { repository: { url: 'git@g.example:p.git' }, module: 'a' } },
        '`dlt.repository.url`',
      ],
      [
        { type: 'dlt', dlt: { repository: { url: 'https://g.example/p.git', password: 'x' }, module: 'a' } },
        '`dlt.repository.password`',
      ],
      [{ type: 'python', module: 'm.py', dlt: { repository: { url: 'https://g.example/p.git' } } }, '`dlt`'],
      [{ type: 'dbt' }, '`dbt`'],
      [{ type: 'dbt', dbt: { repository: { url: 'git@g.example:p.git' } } }, '`dbt.repository.url`'],
      [
        { type: 'dbt', dbt: { repository: { url: 'https://g.example/p.git', password: 'x' } } },
        '`dbt.repository.password`',
      ],
      [
        { type: 'dbt', dbt: { repository: { url: 'https://g.example/p.git' }, project_dir: '/abs' } },
        '`dbt.project_dir`',
      ],
      [{ type: 'dbt', dbt: { project_dir: 'relative' } }, '`dbt.project_dir`'],
      [
        { type: 'dbmate', dbmate: { repository: { url: 'https://g.example/p.git', password: 'x' } } },
        '`dbmate.repository.password`',
      ],
      [{ type: 'python', module: 'm.py', dbt: { command: 'dbt run' } }, '`dbt`'],
      [
        {
          type: 'iceberg-migration',
          iceberg_migration: { metastore_connection_id: 'h', tables: ['a.b'], action: 'migrate' },
        },
        '`allow_migrate',
      ],
      [{ type: 'sql', datawarehouse_id: 'dw_1' }, '`statement`'],
      [{ type: 'sql', datawarehouse_id: 'dw_1', statement: 'SELECT 1', output: 'table' }, '`table`'],
    ];
    for (const [extra, expected] of cases) {
      const { payload, isError } = await harness.call('create_job', {
        project_id: FAKE_PROJECT,
        name: 'x',
        ...extra,
      });
      expect(isError).toBe(true);
      expect(payload.message).toContain(expected);
    }
    expect(fake.jobs().length).toBe(before);
  });

  it('create_job iceberg-migration (ADR 0105, H4): metastore, tables and action become the contract options', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'conversion',
      type: 'iceberg-migration',
      iceberg_migration: {
        metastore_connection_id: 'cnx-hms',
        tables: ['ventes.orders'],
        action: 'snapshot',
      },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'iceberg-migration',
      metastore_connection_id: 'cnx-hms',
      tables: ['ventes.orders'],
      action: 'snapshot',
    });
  });

  it('create_job dlt (ADR 0110): repository without password, entry point and connections become the contract options', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'entra-users',
      type: 'dlt',
      dlt: {
        repository: {
          url: 'https://git.example.com/data/client360.git',
          revision: 'main',
          username: 'graal-ci',
        },
        project_dir: 'extract',
        python_path: 'extract/src',
        module: 'pipelines.entra',
        parameters: ['--since', '2026-11-01'],
        pipeline_name: 'entra',
        connections: ['cnx-git'],
      },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'dlt',
      repository: {
        type: 'git',
        url: 'https://git.example.com/data/client360.git',
        revision: 'main',
        username: 'graal-ci',
      },
      project_dir: 'extract',
      python_path: 'extract/src',
      module: 'pipelines.entra',
      parameters: ['--since', '2026-11-01'],
      pipeline_name: 'entra',
      connections: ['cnx-git'],
    });
    expect(payload.job.options.repository).not.toHaveProperty('password');
  });

  it('create_job dbt (ADR 0118): git mode, repository without password and relative paths', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'dbt-git',
      type: 'dbt',
      dbt: {
        command: 'dbt build',
        adapter: 'postgres',
        repository: { url: 'https://git.example.com/data/dbt.git', revision: 'main', username: 'graal-ci' },
        project_dir: 'project',
        profile: 'profiles',
      },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'dbt',
      command: 'dbt build',
      adapter: 'postgres',
      repository: {
        type: 'git',
        url: 'https://git.example.com/data/dbt.git',
        revision: 'main',
        username: 'graal-ci',
      },
      project_dir: 'project',
      profile: 'profiles',
    });
    expect(payload.job.options.repository).not.toHaveProperty('password');
  });

  it('create_job dbt (ADR 0118) : mode image, project_dir absolu', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'dbt-image',
      type: 'dbt',
      dbt: { docker_image: 'harbor.example.com/p/dbt:1', project_dir: '/opt/dbt/project' },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      project_dir: '/opt/dbt/project',
      docker_image: 'harbor.example.com/p/dbt:1',
    });
    expect(payload.job.options).not.toHaveProperty('repository');
  });

  it('create_job kafka-mirror (ADR 0105, H10): streams and topics become the contract options', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'mirror',
      type: 'kafka-mirror',
      kafka_mirror: {
        source_stream_id: 'src',
        target_stream_id: 'dst',
        topics: ['ventes'],
        source_password_env: 'KAFKA_SRC_PASSWORD',
      },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'kafka-mirror',
      source_stream_id: 'src',
      target_stream_id: 'dst',
      topics: ['ventes'],
    });
  });

  it('create_job compare (ADR 0105, H8): both sides and the keys become the contract options', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'double-run',
      type: 'compare',
      compare: {
        left: 'hive:ventes.orders',
        right: 'graal:lac.orders',
        keys: ['id'],
        metastore_connection_id: 'cnx-hms',
        fail_on_difference: true,
      },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'compare',
      left: 'hive:ventes.orders',
      right: 'graal:lac.orders',
      keys: ['id'],
      fail_on_difference: true,
    });
  });

  it('create_job hdfs-copy (ADR 0105, H3): connection, directories and target become the contract options', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'lake-copy',
      type: 'hdfs-copy',
      hdfs_copy: {
        connection_id: 'cnx-nn',
        sources: ['/data/raw'],
        target: 's3a://lake-project/hdfs',
        verify: false,
      },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'hdfs-copy',
      hdfs_connection_id: 'cnx-nn',
      sources: ['/data/raw'],
      target: 's3a://lake-project/hdfs',
      verify: false,
    });
  });

  it('create_job hadoop-assess (ADR 0105, H6): the sources become the contract’s *_connection_id', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'fleet-evaluation',
      type: 'hadoop-assess',
      assess_sources: { resource_manager: 'cnx-rm', oozie: 'cnx-oozie', hdfs: 'cnx-nn' },
      hdfs_paths: ['/data', '/user/hive/warehouse'],
      window_days: 60,
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'hadoop-assess',
      resource_manager_connection_id: 'cnx-rm',
      oozie_connection_id: 'cnx-oozie',
      hdfs_connection_id: 'cnx-nn',
      hdfs_paths: ['/data', '/user/hive/warehouse'],
      window_days: 60,
    });
    expect(payload.job.options).not.toHaveProperty('ranger_connection_id');
  });

  it('create_job apachesqoop on a project connection (ADR 0071): `connection_id` goes, neither --connect nor password_env', async () => {
    const command = 'import --table conso --target-dir s3a://bkt/sqoop/conso';
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'import-conso-cnx',
      type: 'apachesqoop',
      command,
      connection_id: 'cnx-pg-conso',
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'apachesqoop',
      command,
      connection_id: 'cnx-pg-conso',
    });
    expect(payload.job.options).not.toHaveProperty('password_env');
  });

  it('create_job apachesqoop refuses before the network what graal-api would refuse with 400 (connection_id)', async () => {
    const before = fake.jobs().length;
    const cases: Array<[Record<string, unknown>, string]> = [
      [
        { connection_id: 'cnx-pg', command: 'import --connect jdbc:postgresql://h/d --table conso' },
        '`connection_id`',
      ],
      [{ connection_id: 'cnx-pg', command: 'import --username=reader --table conso' }, '--username'],
      [
        { connection_id: 'cnx-pg', command: 'import --table conso', password_env: 'PG_PASSWORD' },
        '`password_env`',
      ],
      [{ command: 'import --table conso' }, '--connect'],
    ];
    for (const [extra, expected] of cases) {
      const { payload, isError } = await harness.call('create_job', {
        project_id: FAKE_PROJECT,
        name: 'x-sqoop',
        type: 'apachesqoop',
        ...extra,
      });
      expect(isError, JSON.stringify(extra)).toBe(true);
      expect(payload.message).toContain(expected);
    }
    const docker = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'x-docker',
      type: 'docker',
      image: 'registry.example.com/team/processing:1.0.0',
      connection_id: 'cnx-pg',
    });
    expect(docker.isError).toBe(true);
    expect(docker.payload.message).toContain('apachesqoop');
    expect(fake.jobs().length).toBe(before);
  });

  it('create_job creates a sas job: the program goes as is in options.lines', async () => {
    const lines = ['data a;', '  x = "&sysparm";', 'run;', 'proc means data=a; run;'];
    const { payload } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'migration-sas',
      type: 'sas',
      lines,
    });
    expect(payload.job_id).toMatch(/^job_/);
    expect(payload.job.options.type).toBe('sas');
    expect(payload.job.options.lines).toEqual(lines);
    expect(payload.job.libraries).toBeUndefined();
  });

  it('create_job attaches the files of a sas project (`files`) as run libraries', async () => {
    const { payload } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'cdc-growth',
      type: 'sas',
      lines: ["%include 'cdc-source-code.sas';"],
      files: ['lib_cdc', 'lib_demo', 'lib_cdc'],
    });
    expect(payload.job.libraries).toEqual([
      { type: 'file', key: 'lib_cdc' },
      { type: 'file', key: 'lib_demo' },
    ]);
  });

  it('create_job creates a sas project: main program, archive, publication, autoexec in lines', async () => {
    const { payload } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'energy-report',
      type: 'sas',
      lines: ['%let annee = 2025;'],
      program: 'programs/report.sas',
      archive_key: 'lib_project_zip',
      output: 's3://energie-demo/reports',
    });
    expect(payload.job.options).toMatchObject({
      type: 'sas',
      lines: ['%let annee = 2025;'],
      program: 'programs/report.sas',
      archive: { type: 'file', key: 'lib_project_zip' },
      output: 's3://energie-demo/reports',
    });
    expect(payload.job.options.repository).toBeUndefined();
  });

  it('create_job creates a sas project from an https git repository, without password', async () => {
    const { payload } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'git-report',
      type: 'sas',
      program: 'main.sas',
      repository: {
        url: 'https://git.example/team/sas.git',
        revision: 'main',
        path: 'project',
        username: 'reader',
      },
    });
    expect(payload.job.options.repository).toEqual({
      type: 'git',
      url: 'https://git.example/team/sas.git',
      revision: 'main',
      path: 'project',
      username: 'reader',
    });
    expect(payload.job.options.lines).toBeUndefined();
  });

  it.each([
    [
      'git password',
      { program: 'main.sas', repository: { url: 'https://git.example/r.git', password: 'token' } },
      'refused by MCP',
    ],
    [
      'empty git password',
      { program: 'main.sas', repository: { url: 'https://git.example/r.git', password: '' } },
      'console',
    ],
    [
      'archive AND repository',
      { program: 'main.sas', archive_key: 'lib_zip', repository: { url: 'https://git.example/r.git' } },
      'mutually exclusive',
    ],
    ['ssh repository', { program: 'main.sas', repository: { url: 'git@git.example:r.git' } }, 'https://'],
    [
      'program outside the project',
      { program: '../etc/passwd.sas', archive_key: 'lib_zip' },
      'relative path',
    ],
    ['absolute program', { program: '/etc/x.sas', archive_key: 'lib_zip' }, 'relative path'],
    ['program without .sas', { program: 'main.py', archive_key: 'lib_zip' }, '.sas'],
    [
      'subfolder outside the repository',
      { program: 'm.sas', repository: { url: 'https://g/r.git', path: '../x' } },
      'subfolder',
    ],
    ['publication outside s3', { lines: ['run;'], output: 's3://A_B/x' }, 's3://<project bucket>'],
    ['neither lines nor program', { archive_key: 'lib_zip' }, '`program`'],
  ])('create_job refuses a sas project: %s', async (_cas, extra, expected) => {
    const before = fake.jobs().length;
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'refuse',
      type: 'sas',
      ...extra,
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain(expected);
    expect(fake.jobs().length).toBe(before);
  });

  it('create_job refuses program, archive_key or an s3 publication outside a sas job', async () => {
    for (const extra of [
      { program: 'main.sas' },
      { archive_key: 'lib_zip' },
      { output: 's3://energie-demo/x' },
    ]) {
      const { isError } = await harness.call('create_job', {
        project_id: FAKE_PROJECT,
        name: 'menage',
        type: 'bash',
        lines: ['echo ok'],
        ...extra,
      });
      expect(isError).toBe(true);
    }
  });

  it('create_job refuses a sas job without a program', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'empty',
      type: 'sas',
      lines: ['  '],
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain('SAS program');
  });

  it('create_job refuses a bash job without lines', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'menage',
      type: 'bash',
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain('`lines`');
  });

  it('run_job creates a run and get_run finds it', async () => {
    const run = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(run.payload.status).toBe('queued');
    expect(run.payload.notified).toBe(true);
    const state = await harness.call('get_run', { job_id: 'job_1a7e', run_id: run.payload.run_id });
    expect(state.payload.run.id).toBe(run.payload.run_id);
    expect(state.payload.run.initiator).toBe('agent-mcp');
  });

  it('run_job: same Idempotency-Key = same run, external_ref read by get_run and filtered by list_runs', async () => {
    const first = await harness.call('run_job', {
      job_id: 'job_1a7e',
      idempotency_key: 'calc-2026-12-05-a',
      external_ref: 'request-42',
    });
    expect(first.isError).toBe(false);
    expect(first.payload.idempotent_replay).toBeUndefined();
    expect(first.payload.notified).toBe(true);

    const again = await harness.call('run_job', {
      job_id: 'job_1a7e',
      idempotency_key: 'calc-2026-12-05-a',
      external_ref: 'request-42',
    });
    expect(again.payload.run_id).toBe(first.payload.run_id);
    expect(again.payload.idempotent_replay).toBe(true);
    // Nothing was launched: no second notification.
    expect(again.payload.notified).toBe(false);

    const other = await harness.call('run_job', {
      job_id: 'job_1a7e',
      idempotency_key: 'calc-2026-12-05-b',
      external_ref: 'request-43',
    });
    expect(other.payload.run_id).not.toBe(first.payload.run_id);

    const state = await harness.call('get_run', { job_id: 'job_1a7e', run_id: first.payload.run_id });
    expect(state.payload.run.external_ref).toBe('request-42');

    const byJob = await harness.call('list_runs', { job_id: 'job_1a7e', external_ref: 'request-42' });
    expect(byJob.payload.runs.map((run: { id: string }) => run.id)).toEqual([first.payload.run_id]);
    expect(byJob.payload.runs[0].external_ref).toBe('request-42');
  });

  it('run_job: without a name, the body is deterministic (replay after approval = same digest)', async () => {
    const one = await harness.call('run_job', { job_id: 'job_1a7e', external_ref: 'r-1' });
    const two = await harness.call('run_job', { job_id: 'job_1a7e', external_ref: 'r-1' });
    expect(one.payload.run.name).toBe('agent-mcp r-1');
    expect(two.payload.run.name).toBe(one.payload.run.name);
    const bare = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(bare.payload.run.name).toBe('agent-mcp run');
  });

  it('run_job refuses before the network an idempotency key or a reference out of bounds', async () => {
    // Schema refusal (zod): thrown by the protocol, before the handler and before any API call.
    await expect(harness.call('run_job', { job_id: 'job_1a7e', idempotency_key: 'a b' })).rejects.toThrow();
    await expect(
      harness.call('run_job', { job_id: 'job_1a7e', external_ref: 'x'.repeat(257) }),
    ).rejects.toThrow();
  });

  it('run_job passes on the instance type chosen at launch (F4.2)', async () => {
    const run = await harness.call('run_job', { job_id: 'job_1a7e', instance_type: 'standard-4' });
    expect(run.isError).toBe(false);
    expect(run.payload.run.instance_type).toBe('standard-4');
  });

  it('schedule_job sets a cron with RFC 6902 JSON Patch', async () => {
    const { payload, isError } = await harness.call('schedule_job', {
      job_id: 'job_1a7e',
      cron_expression: '0 7 * * 1',
      timezone: 'Europe/Paris',
    });
    expect(isError).toBe(false);
    expect(payload.patch).toEqual([
      {
        op: 'add',
        path: '/schedule',
        value: {
          type: 'cron',
          cron_expression: '0 7 * * 1',
          // The infrastructure goes INTO the schedule: otherwise the scheduled run would fail
          // every Monday, like `run_job` without infrastructure (measured on 2026-09-25).
          infrastructure_id: 'inf_k3d',
          timezone: 'Europe/Paris',
        },
      },
    ]);
    expect(payload.job.schedule).toMatchObject({ cron_expression: '0 7 * * 1' });
    expect(payload.notified).toBe(true);
  });

  it('schedule_job replaces an existing schedule (op `replace`)', async () => {
    const { payload } = await harness.call('schedule_job', {
      job_id: 'job_8f2c',
      cron_expression: '0 7 * * 1',
    });
    expect(payload.patch[0].op).toBe('replace');
  });

  it('schedule_job refuses a malformed cron expression', async () => {
    const { payload, isError } = await harness.call('schedule_job', {
      job_id: 'job_1a7e',
      cron_expression: 'every Monday',
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain('5-field');
  });

  it('schedule_job sends nothing if the schedule is already the requested one', async () => {
    const { payload, isError } = await harness.call('schedule_job', {
      job_id: 'job_8f2c',
      cron_expression: '0 6 * * *',
    });
    expect(isError).toBe(true);
    expect(payload.kind).toBe('out_of_scope');
  });

  it('schedule_job keeps the time zone, catch_up and infrastructure of the schedule in place (defect of 2026-10-10)', async () => {
    // A first complete schedule, on an infrastructure that is NOT the first exposed one.
    const first = await harness.call('schedule_job', {
      job_id: 'job_1a7e',
      cron_expression: '0 7 * * 1',
      timezone: 'America/New_York',
      infrastructure_id: 'inf_other',
      catch_up: 'all',
    });
    expect(first.isError, JSON.stringify(first.payload)).toBe(false);
    expect(first.payload.schedule).toEqual({
      type: 'cron',
      cron_expression: '0 7 * * 1',
      infrastructure_id: 'inf_other',
      timezone: 'America/New_York',
      catch_up: 'all',
    });
    // Then only the hour changes. Before the fix, the `replace` as a whole lost the timezone and the
    // catch_up, and brought the infrastructure back to the first exposed one (inf_k3d).
    const second = await harness.call('schedule_job', { job_id: 'job_1a7e', cron_expression: '30 8 * * 1' });
    expect(second.isError, JSON.stringify(second.payload)).toBe(false);
    expect(second.payload.patch).toEqual([
      {
        op: 'replace',
        path: '/schedule',
        value: {
          type: 'cron',
          cron_expression: '30 8 * * 1',
          infrastructure_id: 'inf_other',
          timezone: 'America/New_York',
          catch_up: 'all',
        },
      },
    ]);
    expect(second.payload.kept_from_current.sort()).toEqual(['catch_up', 'infrastructure_id', 'timezone']);
    expect(fake.jobs().find((job) => job.id === 'job_1a7e')?.schedule).toMatchObject({
      infrastructure_id: 'inf_other',
      timezone: 'America/New_York',
      catch_up: 'all',
    });
  });

  it('schedule_job sets catch_up, and a change of catch_up alone is a write', async () => {
    const { payload, isError } = await harness.call('schedule_job', {
      job_id: 'job_8f2c',
      cron_expression: '0 6 * * *',
      catch_up: 'none',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.patch[0]).toMatchObject({
      op: 'replace',
      value: { catch_up: 'none', infrastructure_id: 'inf_k3d' },
    });
  });

  it('schedule_job refuses an unknown catch_up before any network call (zod schema)', async () => {
    const before = fake.jobs().find((job) => job.id === 'job_8f2c')?.schedule;
    // A schema refusal returns a protocol error text ("MCP error …"), not a JSON payload.
    const result = await harness.client.callTool({
      name: 'schedule_job',
      arguments: { job_id: 'job_8f2c', cron_expression: '0 7 * * *', catch_up: 'parfois' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('catch_up');
    expect(fake.jobs().find((job) => job.id === 'job_8f2c')?.schedule).toEqual(before);
    expect(fake.notifications()).toHaveLength(0);
  });

  it('every write pushes a notification with the actor agent-mcp', async () => {
    await harness.call('run_job', { job_id: 'job_1a7e' });
    await harness.call('schedule_job', { job_id: 'job_1a7e', cron_expression: '0 7 * * 1' });
    const notifications = fake.notifications();
    expect(notifications).toHaveLength(2);
    for (const notification of notifications) {
      expect((notification['vars'] as { actor: string }).actor).toBe('agent-mcp');
      // The recipient is the owner of the project concerned, never the tenant (nobody would read it).
      expect(notification['to']).toBe('usr_camille');
      // The project it is about: without it, graal-api only accepts a caller who administers the tenant.
      expect((notification['vars'] as { project_id: string }).project_id).toBe(FAKE_PROJECT);
    }
    expect(notifications.map((notification) => (notification['vars'] as { action: string }).action)).toEqual([
      'run_job',
      'schedule_job',
    ]);
  });

  it('a failed notification does not fail the action', async () => {
    fake.disable('sendNotification');
    const { payload, isError } = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(isError).toBe(false);
    expect(payload.run_id).toBeTruthy();
    expect(payload.notified).toBe(false);
    expect(payload.notification_error).toContain('501');
  });
});

/**
 * What the real `graal-api` imposed on 2026-09-25, replayed here so as not to relearn it:
 * a job wants an instance type, an identity and — for a machine token — an owner.
 */
describe('create_job against the measured requirements of the backend', () => {
  let harness: Harness;
  beforeEach(async () => {
    harness = await connect();
  });
  afterEach(() => harness.close());

  it('picks the smallest instance type and the first identity when nothing is specified', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'aggregate-grand-est',
      type: 'bash',
      lines: ['echo ok'],
    });
    expect(isError).toBe(false);
    expect(payload.instance_type).toBe('standard-2');
    expect(payload.identity_id).toBe('idn_conso');
    const stored = fake.jobs().find((job) => job.id === payload.job_id);
    expect(stored?.options?.['instance_type']).toBe('standard-2');
    expect(stored?.identity_id).toBe('idn_conso');
    // graal Application mode: the job is created under the client's identity (its `azp`).
    expect(stored?.owner).toBe(FAKE_CLIENT_ID);
  });

  it('respects the requested instance type and identity, or those of the configuration', async () => {
    const explicit = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'explicite',
      type: 'bash',
      lines: ['echo ok'],
      instance_type: 'standard-4',
      identity_id: 'idn_other',
    });
    expect(explicit.payload.instance_type).toBe('standard-4');
    expect(explicit.payload.identity_id).toBe('idn_other');

    const configured = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            instanceType: 'standard-4',
            identityId: 'idn_config',
          },
        ]),
      }),
    );
    const fromConfig = await configured.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'configure',
      type: 'bash',
      lines: ['echo ok'],
    });
    expect(fromConfig.payload.instance_type).toBe('standard-4');
    expect(fromConfig.payload.identity_id).toBe('idn_config');
    await configured.close();
  });

  it('without a visible identity, a client caller (agent token) sets its own on the job', async () => {
    // An agent token IS an identity, which `GET /identities` does not show it without a role on it;
    // graal-api lets it set itself (IdentityUse). Observed in prod on 2026-12-18.
    fake.clearIdentities();
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'oneself',
      type: 'bash',
      lines: ['echo ok'],
    });
    expect(isError).toBe(false);
    expect(payload.identity_id).toBe(FAKE_CLIENT_ID);
    expect(fake.jobs().find((job) => job.name === 'oneself')?.identity_id).toBe(FAKE_CLIENT_ID);
  });

  it('without an identity in the tenant, a user token is refused before any call, with the step named', async () => {
    // A user token (azp = graal-ui) has no client principal: no falling back to "self".
    const context = {
      tenant: { tenant: FAKE_TENANT },
      api: { call: async () => ({ data: [] }), principal: async () => undefined },
    } as unknown as ToolContext;
    const refusal = await resolveIdentity(context, undefined).then(
      () => undefined,
      (error: unknown) => error,
    );
    expect(refusal).toBeInstanceOf(PreconditionError);
    expect((refusal as PreconditionError).message).toContain('identity');
    expect((refusal as PreconditionError).hint).toContain('GRAAL_MCP_IDENTITY_ID');
  });

  it('notifies the project owner AND the configured recipients, one notification each', async () => {
    const session = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            notifyTo: ['usr_claire', 'usr_camille'],
          },
        ]),
      }),
    );
    const { payload } = await session.call('run_job', { job_id: 'job_1a7e' });
    expect(payload.notified).toBe(true);
    expect(payload.notified_users).toEqual(['usr_camille', 'usr_claire']);
    expect(fake.notifications().map((n) => n['to'])).toEqual(['usr_camille', 'usr_claire']);
    await session.close();
  });

  it('a write that touches no project names none, and only the configured recipients are told', async () => {
    const session = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            notifyTo: ['usr_claire'],
          },
        ]),
      }),
    );
    const { payload, isError } = await session.call('upload_code', {
      filename: 'aggregate_grand_est.py',
      content: Buffer.from('print("bonjour")\n').toString('base64'),
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.notified_users).toEqual(['usr_claire']);
    expect(fake.notifications().at(-1)?.['vars']).not.toHaveProperty('project_id');
    await session.close();
  });

  it('a presented user token sends no owner: the backend takes the user', async () => {
    const { PresentedToken } = await import('../src/auth/token.ts');
    const { fakeToken } = await import('../src/testing/fake-api.ts');
    const { openSession } = await import('../src/server.ts');
    const { Client } = await import('@modelcontextprotocol/sdk/client/index.js');
    const { InMemoryTransport } = await import('@modelcontextprotocol/sdk/inMemory.js');
    const config = testConfig();
    const server = openSession(
      config,
      new PresentedToken(fakeToken(FAKE_KEYCLOAK_URL, FAKE_REALM, 'graal-ui'), FAKE_KEYCLOAK_URL),
    );
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    const client = new Client({ name: 'user', version: '0.0.0' });
    await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
    const result = await client.callTool({
      name: 'create_job',
      arguments: { project_id: FAKE_PROJECT, name: 'by-a-user', type: 'bash', lines: ['echo ok'] },
    });
    const payload = JSON.parse((result.content as Array<{ text?: string }>)[0]?.text ?? '{}');
    // The SDK omits `isError` when all goes well: compare with `true`, not with `false`.
    expect(result.isError, JSON.stringify(payload)).not.toBe(true);
    // The fake applies the resolver's rule: user token ⇒ the owner is the user,
    // and the MCP server sent no `owner` (otherwise the fake would have kept it as is).
    expect(fake.jobs().find((job) => job.id === payload.job_id)?.owner).toBe('usr_ui');
    await client.close();
    await server.close();
  });

  it('run_job resolves the infrastructure and passes it on; schedule_job puts it in the schedule', async () => {
    const run = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(run.isError).toBe(false);
    expect(run.payload.infrastructure_id).toBe('inf_k3d');
    expect(fake.runs().find((item) => item.id === run.payload.run_id)?.infrastructure_id).toBe('inf_k3d');

    const planned = await harness.call('schedule_job', { job_id: 'job_1a7e', cron_expression: '0 7 * * 1' });
    expect(planned.payload.schedule.infrastructure_id).toBe('inf_k3d');
  });

  it('run_job names the run: the backend requires it (500 without it) and the console displays it', async () => {
    const auto = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(auto.isError).toBe(false);
    expect(String(fake.runs().find((item) => item.id === auto.payload.run_id)?.name)).toMatch(/^agent-mcp /);

    const named = await harness.call('run_job', { job_id: 'job_1a7e', name: 'Grand Est aggregate' });
    expect(fake.runs().find((item) => item.id === named.payload.run_id)?.name).toBe('Grand Est aggregate');
  });

  it('without infrastructure, run_job refuses before the call and names the step to take', async () => {
    fake.clearInfrastructures();
    const { payload, isError } = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(isError).toBe(true);
    expect(payload.kind).toBe('precondition_failed');
    expect(payload.message).toContain('infrastructure');
    expect(payload.hint).toContain('GRAAL_MCP_INFRASTRUCTURE_ID');
    // No run was created: the refusal comes before the write.
    expect(fake.runs().filter((item) => item.job_id === 'job_1a7e')).toHaveLength(1);
  });

  it('an explicit or configured infrastructure takes precedence over resolution', async () => {
    const explicit = await harness.call('run_job', {
      job_id: 'job_1a7e',
      infrastructure_id: 'inf_explicit',
    });
    expect(explicit.payload.infrastructure_id).toBe('inf_explicit');

    const configured = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: FAKE_TENANT,
            realm: FAKE_REALM,
            clientId: FAKE_CLIENT_ID,
            clientSecret: FAKE_CLIENT_SECRET,
            infrastructureId: 'inf_config',
          },
        ]),
      }),
    );
    const fromConfig = await configured.call('run_job', { job_id: 'job_1a7e' });
    expect(fromConfig.payload.infrastructure_id).toBe('inf_config');
    await configured.close();
  });

  it('R2.1: an Application that still carries the user claim writes under its own client_id', async () => {
    // A Keycloak client created before R2.1 carries `user` = its creator. graal-api now ignores it:
    // the Application is a CLIENT token and must name `owner` = its azp, never its creator.
    fake.actAsUser('usr_camille');
    const session = await connect();
    const { payload, isError } = await session.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'on-behalf-of',
      type: 'bash',
      lines: ['echo ok'],
    });
    expect(isError).toBe(false);
    expect(fake.jobs().find((job) => job.id === payload.job_id)?.owner).toBe(FAKE_CLIENT_ID);
    await session.close();
  });
});
