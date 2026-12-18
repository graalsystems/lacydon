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
 * Chaque outil est exercé par un **vrai client MCP** (`Client` du SDK) branché sur le serveur par
 * un transport en mémoire : découverte, schéma d'entrée, appel, lecture du résultat.
 * L'API derrière est le faux de `src/testing/fake-api.ts`, servi par MSW.
 *
 * Rien de tout cela n'a été éprouvé contre un vrai `graal-api` : il n'a jamais démarré.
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

describe('découverte', () => {
  it('expose les outils sans les destructifs par défaut, avec leurs annotations', async () => {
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
      // 2026-11-26 : une écriture — le test d'une connexion kerbérisée ou http en run lance un run.
      'test_connection',
      'update_workflow',
      'upload_bucket_file',
      'upload_code',
    ]);
    // Sans GRAAL_MCP_ALLOW_DESTRUCTIVE, aucun outil destructif n'est seulement annoncé.
    expect(tools.every((tool) => tool.annotations?.destructiveHint === false)).toBe(true);
    expect(
      tools
        .filter((tool) => tool.annotations?.readOnlyHint)
        .every((tool) => tool.annotations?.idempotentHint),
    ).toBe(true);
  });

  it('les instructions du serveur annoncent le bon nombre d’outils et l’absence d’outil destructif', async () => {
    const instructions = harness.client.getInstructions() ?? '';
    expect(instructions).toContain(`${DEFAULT_TOOL_COUNT} outils`);
    expect(instructions).toContain("Aucun outil destructif n'est exposé");
  });

  it('avec GRAAL_MCP_ALLOW_DESTRUCTIVE=1, les 7 outils destructifs apparaissent, annotés comme tels', async () => {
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
    expect(session.client.getInstructions()).toContain('dont 7 destructifs');
    await session.close();
  });

  it('un outil destructif non enregistré est inconnu du serveur', async () => {
    const result = await harness.client.callTool({
      name: 'delete_workspace',
      arguments: { workspace_id: 'wks_jupyter' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('delete_workspace');
  });
});

describe('outils de lecture', () => {
  it('list_projects rend les projets du tenant', async () => {
    const { payload, isError } = await harness.call('list_projects');
    expect(isError).toBe(false);
    expect(payload.tenant).toBe('energie-demo');
    expect(payload.projects.map((project: { id: string }) => project.id)).toContain(FAKE_PROJECT);
  });

  it('list_jobs pagine : page 0 taille 1, puis page 1', async () => {
    const first = await harness.call('list_jobs', { project_id: FAKE_PROJECT, page: 0, size: 1 });
    expect(first.payload).toMatchObject({ total: 2, page: 0, size: 1, pages: 2 });
    expect(first.payload.jobs).toHaveLength(1);
    const second = await harness.call('list_jobs', { project_id: FAKE_PROJECT, page: 1, size: 1 });
    expect(second.payload.jobs[0].id).not.toBe(first.payload.jobs[0].id);
  });

  it('list_jobs sans project_id passe par GET /jobs et filtre par type', async () => {
    const { payload } = await harness.call('list_jobs', { type: 'python' });
    expect(payload.jobs.map((job: { name: string }) => job.name)).toEqual(['eco2mix-ingest']);
  });

  it('get_job rend la définition complète', async () => {
    const { payload } = await harness.call('get_job', { job_id: 'job_8f2c' });
    expect(payload.job).toMatchObject({ id: 'job_8f2c', options: { type: 'spark' } });
  });

  it('get_run sans run_id rend le run le plus récent', async () => {
    const { payload } = await harness.call('get_run', { job_id: 'job_8f2c' });
    expect(payload.run.id).toBe('run_8f2c_1284');
  });

  it('get_run remonte la raison nommée d’un échec (#1048) : coupé à la durée max, pas un échec du code', async () => {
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

  it('get_run_logs suit le curseur : le second appel ne renvoie rien de plus', async () => {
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

  it('get_run_logs tronque au-delà de `limit`, en gardant la fin', async () => {
    const { payload } = await harness.call('get_run_logs', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      limit: 5,
    });
    expect(payload.truncated).toBe(true);
    expect(payload.entries).toHaveLength(5);
    expect(payload.total_available).toBe(40);
  });

  it('get_run_logs `wait_seconds` : run fini → tout le journal par le flux, `ended` et le statut final', async () => {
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

  it('get_run_logs `wait_seconds` : run en cours sans ligne nouvelle → rend la main à l’échéance, pas de fin', async () => {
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

  it('get_run_logs `wait_seconds` : flux coupé (501) → une lecture simple par curseur', async () => {
    fake.respond('streamLogs', {
      status: 501,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'feature_disabled', message: 'coupé' },
    });
    const { payload } = await harness.call('get_run_logs', {
      job_id: 'job_1a7e',
      run_id: 'run_1a7e_3310',
      wait_seconds: 5,
    });
    expect(payload.streamed).toBe(false);
    expect(payload.total_available).toBe(40);
  });

  it('list_catalog descend les 4 niveaux, chacun désigné par l’id du niveau précédent', async () => {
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
    const conso = (tables.payload.tables as Entry[]).find(
      (table) => table.technical_name === 'conso_regionale',
    )!;
    expect(conso).toBeTruthy();

    const fields = await harness.call('list_catalog', {
      layer: bronze.id,
      database: eco2mix.id,
      table: conso.id,
    });
    expect(fields.payload.fields.map((field: { name: string }) => field.name)).toContain('eolien');
  });

  it('list_catalog : le `name` affiché d’une couche, refusé par l’API (404), est résolu par l’outil', async () => {
    // Mesuré le 2026-09-28 : `GET /layers/Raw/databases` → 404 LAYER_NOT_FOUND, la couche « Raw »
    // ayant pour technical_name « raw ». Le faux reproduit ce refus (id ou technical_name) ; depuis le
    // 2026-10-19 l'outil relit les couches sur 404 et rejoue avec le technical_name.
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

  it('list_catalog refuse une combinaison incohérente sans appeler l’API', async () => {
    const { payload, isError } = await harness.call('list_catalog', { database: 'eco2mix' });
    expect(isError).toBe(true);
    expect(payload.message).toContain('`database` exige `layer`');
  });

  it('list_bucket_files liste les buckets puis un chemin', async () => {
    const buckets = await harness.call('list_bucket_files');
    expect(buckets.payload.buckets.map((bucket: { id: string }) => bucket.id)).toContain('bkt_conso');
    const files = await harness.call('list_bucket_files', { bucket_id: 'bkt_conso', path: '/raw' });
    expect(files.payload.files[0].name).toBe('eco2mix-2026-09.csv');
  });

  it('get_costs rend le montant, sa devise et la répartition', async () => {
    const { payload } = await harness.call('get_costs');
    expect(payload.amount).toBe(1284.5);
    expect(payload.currency).toBe('EUR');
    expect(payload.costs.amount).toBe(1284.5);
    expect(payload.costs.by_type.spark).toBeGreaterThan(0);
  });
});

describe('outils d’écriture', () => {
  it('upload_code dépose le fichier et rend sa clé — sans projet, personne à notifier', async () => {
    const content = Buffer.from('print("bonjour")\n').toString('base64');
    const { payload, isError } = await harness.call('upload_code', {
      filename: 'agregat_grand_est.py',
      content,
    });
    expect(isError).toBe(false);
    expect(payload.code_key).toMatch(/^lib_/);
    // Un téléversement ne touche aucun projet : sans GRAAL_MCP_PROJECT_ID ni GRAAL_MCP_NOTIFY_TO,
    // il n'y a personne à qui adresser la notification, et l'outil le dit au lieu de le taire.
    expect(payload.notified).toBe(false);
    expect(payload.notification_error).toContain('aucun destinataire');
    expect(fake.libraries()[0]).toMatchObject({ filename: 'agregat_grand_est.py' });
  });

  it('upload_code notifie le propriétaire du projet de la configuration (démo : previsions)', async () => {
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
      filename: 'agregat_grand_est.py',
      content: Buffer.from('print("bonjour")\n').toString('base64'),
    });
    expect(payload.notified).toBe(true);
    expect(payload.notified_users).toEqual(['usr_camille']);
    await session.close();
  });

  it('upload_code refuse un contenu vide', async () => {
    const { payload, isError } = await harness.call('upload_code', { filename: 'vide.py', content: '====' });
    expect(isError).toBe(true);
    expect(payload.message).toContain('vide');
  });

  it('create_job crée un job python étiqueté « agent »', async () => {
    const { payload } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'agregat-grand-est',
      type: 'python',
      module: 'agregat_grand_est.py',
      code_key: 'lib_test',
    });
    expect(payload.job_id).toMatch(/^job_/);
    expect(payload.job.labels['graal.systems/created-by']).toBe('agent');
    expect(payload.job.libraries).toEqual([{ type: 'file', key: 'lib_test' }]);
    expect(payload.notified).toBe(true);
  });

  it('create_job refuse un runtime inconnu dès la validation du schéma', async () => {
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
    // Le job n'a pas été créé : le refus est antérieur à tout appel réseau.
    expect(fake.jobs().some((job) => job.name === 'x')).toBe(false);
  });

  it('create_job crée un job flink en cluster standalone : code_key devient le jar principal', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'comptage-flink',
      type: 'flink',
      code_key: 'lib_flink',
      main_class_name: 'fr.exemple.Comptage',
      number_task_managers: 2,
      conf: { 'pipeline.name': 'comptage' },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'flink',
      main_library: { type: 'file', key: 'lib_flink' },
      main_class_name: 'fr.exemple.Comptage',
      number_task_managers: 2,
      conf: { 'pipeline.name': 'comptage' },
    });
    expect(payload.job.libraries).toBeUndefined();
  });

  it('create_job crée un job apachesqoop (mot de passe par secret) et un job docker', async () => {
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
      name: 'traitement',
      type: 'docker',
      image: 'registry.example.com/equipe/traitement:1.0.0',
      command: 'python -m traitement',
    });
    expect(docker.isError).toBe(false);
    expect(docker.payload.job.options).toMatchObject({
      type: 'docker',
      image: 'registry.example.com/equipe/traitement:1.0.0',
    });
  });

  it('create_job refuse un job JVM sans jar, un job hive sans script, un job docker sans image', async () => {
    for (const [type, attendu] of [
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
      expect(payload.message).toContain(attendu);
    }
  });

  it('create_job lowcode transmet le mode (java, flink, beam s’exécutent depuis le lot L04)', async () => {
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

  it('create_job crée un job pytorch distribué sur GPU (lot L05, ADR 0048)', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'entrainement-conso',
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

  it('create_job crée un job ray local : fichier .py dans `file`, module pointé dans `module_name`', async () => {
    const fichier = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'ray-fichier',
      type: 'ray',
      module: 'calcul.py',
      code_key: 'lib_ray',
    });
    expect(fichier.isError).toBe(false);
    expect(fichier.payload.job.options).toMatchObject({ type: 'ray', file: 'calcul.py' });
    expect(fichier.payload.job.options.module_name).toBeUndefined();
    expect(fichier.payload.job.libraries).toEqual([{ type: 'file', key: 'lib_ray' }]);
    // Ray local : aucun champ de cluster n'est envoyé tant que `number_workers` n'est pas demandé.
    expect(fichier.payload.job.options.number_workers).toBeUndefined();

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

  it('create_job crée un job ray réparti : number_workers part dans les options (tête + N workers côté backend)', async () => {
    const reparti = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'ray-reparti',
      type: 'ray',
      module: 'calcul.py',
      code_key: 'lib_ray',
      number_workers: 3,
    });
    expect(reparti.isError).toBe(false);
    expect(reparti.payload.job.options).toMatchObject({ type: 'ray', file: 'calcul.py', number_workers: 3 });
  });

  it('create_job refuse avant le réseau : number_workers sur un autre type que ray', async () => {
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

  it('create_job refuse avant le réseau : ray sans module, ray sur GPU, package_name hors ray', async () => {
    const before = fake.jobs().length;
    const cases: Array<[Record<string, unknown>, string]> = [
      [{ type: 'ray' }, '`module`'],
      [{ type: 'ray', module: 'a.py', gpu: true }, 'pas d’image GPU'],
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

  it('create_job crée un job knime (archive dans les options) et un job sql vers une table', async () => {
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
      name: 'par-region',
      type: 'sql',
      datawarehouse_id: 'dw_1',
      statement: 'SELECT region, avg(t) FROM temperature GROUP BY region',
      output: 'table',
      table: 'par_region',
      mode: 'replace',
    });
    expect(sql.isError).toBe(false);
    expect(sql.payload.job.options).toMatchObject({
      type: 'sql',
      datawarehouse_id: 'dw_1',
      output: 'table',
      table: 'par_region',
      mode: 'replace',
    });
  });

  it('create_job refuse avant le réseau : ML sans module, gpu sur mxnet, sql vers une table sans table', async () => {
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
        '`dlt.module` OU `dlt.file`',
      ],
      [
        { type: 'dlt', dlt: { repository: { url: 'https://g.example/p.git' }, module: 'a', file: 'b.py' } },
        '`dlt.module` OU `dlt.file`',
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
      [{ type: 'dbt', dbt: { project_dir: 'relatif' } }, '`dbt.project_dir`'],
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

  it('create_job iceberg-migration (ADR 0105, H4) : métastore, tables et action deviennent les options du contrat', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'conversion',
      type: 'iceberg-migration',
      iceberg_migration: {
        metastore_connection_id: 'cnx-hms',
        tables: ['ventes.commandes'],
        action: 'snapshot',
      },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'iceberg-migration',
      metastore_connection_id: 'cnx-hms',
      tables: ['ventes.commandes'],
      action: 'snapshot',
    });
  });

  it('create_job dlt (ADR 0110) : dépôt sans mot de passe, point d’entrée et connexions deviennent les options du contrat', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'entra-users',
      type: 'dlt',
      dlt: {
        repository: {
          url: 'https://git.exemple.fr/data/client360.git',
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
        url: 'https://git.exemple.fr/data/client360.git',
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

  it('create_job dbt (ADR 0118) : mode git, dépôt sans mot de passe et chemins relatifs', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'dbt-git',
      type: 'dbt',
      dbt: {
        command: 'dbt build',
        adapter: 'postgres',
        repository: { url: 'https://git.exemple.fr/data/dbt.git', revision: 'main', username: 'graal-ci' },
        project_dir: 'projet',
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
        url: 'https://git.exemple.fr/data/dbt.git',
        revision: 'main',
        username: 'graal-ci',
      },
      project_dir: 'projet',
      profile: 'profiles',
    });
    expect(payload.job.options.repository).not.toHaveProperty('password');
  });

  it('create_job dbt (ADR 0118) : mode image, project_dir absolu', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'dbt-image',
      type: 'dbt',
      dbt: { docker_image: 'harbor.exemple.fr/p/dbt:1', project_dir: '/opt/dbt/projet' },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      project_dir: '/opt/dbt/projet',
      docker_image: 'harbor.exemple.fr/p/dbt:1',
    });
    expect(payload.job.options).not.toHaveProperty('repository');
  });

  it('create_job kafka-mirror (ADR 0105, H10) : flux et sujets deviennent les options du contrat', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'miroir',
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

  it('create_job compare (ADR 0105, H8) : les deux côtés et les clés deviennent les options du contrat', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'double-run',
      type: 'compare',
      compare: {
        left: 'hive:ventes.commandes',
        right: 'graal:lac.commandes',
        keys: ['id'],
        metastore_connection_id: 'cnx-hms',
        fail_on_difference: true,
      },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'compare',
      left: 'hive:ventes.commandes',
      right: 'graal:lac.commandes',
      keys: ['id'],
      fail_on_difference: true,
    });
  });

  it('create_job hdfs-copy (ADR 0105, H3) : connexion, répertoires et cible deviennent les options du contrat', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'copie-lac',
      type: 'hdfs-copy',
      hdfs_copy: {
        connection_id: 'cnx-nn',
        sources: ['/data/raw'],
        target: 's3a://lac-projet/hdfs',
        verify: false,
      },
    });
    expect(isError).toBe(false);
    expect(payload.job.options).toMatchObject({
      type: 'hdfs-copy',
      hdfs_connection_id: 'cnx-nn',
      sources: ['/data/raw'],
      target: 's3a://lac-projet/hdfs',
      verify: false,
    });
  });

  it('create_job hadoop-assess (ADR 0105, H6) : les sources deviennent les *_connection_id du contrat', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'evaluation-parc',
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

  it('create_job apachesqoop sur une connexion du projet (ADR 0071) : `connection_id` part, ni --connect ni password_env', async () => {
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

  it('create_job apachesqoop refuse avant le réseau ce que graal-api refuserait en 400 (connection_id)', async () => {
    const before = fake.jobs().length;
    const cases: Array<[Record<string, unknown>, string]> = [
      [
        { connection_id: 'cnx-pg', command: 'import --connect jdbc:postgresql://h/d --table conso' },
        '`connection_id`',
      ],
      [{ connection_id: 'cnx-pg', command: 'import --username=lecteur --table conso' }, '--username'],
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
      image: 'registry.example.com/equipe/traitement:1.0.0',
      connection_id: 'cnx-pg',
    });
    expect(docker.isError).toBe(true);
    expect(docker.payload.message).toContain('apachesqoop');
    expect(fake.jobs().length).toBe(before);
  });

  it('create_job crée un job sas : le programme part tel quel dans options.lines', async () => {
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

  it('create_job joint les fichiers d’un projet sas (`files`) en bibliothèques du run', async () => {
    const { payload } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'croissance-cdc',
      type: 'sas',
      lines: ["%include 'cdc-source-code.sas';"],
      files: ['lib_cdc', 'lib_demo', 'lib_cdc'],
    });
    expect(payload.job.libraries).toEqual([
      { type: 'file', key: 'lib_cdc' },
      { type: 'file', key: 'lib_demo' },
    ]);
  });

  it('create_job crée un projet sas : programme principal, archive, publication, autoexec en lines', async () => {
    const { payload } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'rapport-energie',
      type: 'sas',
      lines: ['%let annee = 2025;'],
      program: 'programmes/rapport.sas',
      archive_key: 'lib_projet_zip',
      output: 's3://energie-demo/rapports',
    });
    expect(payload.job.options).toMatchObject({
      type: 'sas',
      lines: ['%let annee = 2025;'],
      program: 'programmes/rapport.sas',
      archive: { type: 'file', key: 'lib_projet_zip' },
      output: 's3://energie-demo/rapports',
    });
    expect(payload.job.options.repository).toBeUndefined();
  });

  it('create_job crée un projet sas depuis un dépôt git https, sans mot de passe', async () => {
    const { payload } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'rapport-git',
      type: 'sas',
      program: 'main.sas',
      repository: {
        url: 'https://git.example/equipe/sas.git',
        revision: 'main',
        path: 'projet',
        username: 'lecteur',
      },
    });
    expect(payload.job.options.repository).toEqual({
      type: 'git',
      url: 'https://git.example/equipe/sas.git',
      revision: 'main',
      path: 'projet',
      username: 'lecteur',
    });
    expect(payload.job.options.lines).toBeUndefined();
  });

  it.each([
    [
      'mot de passe git',
      { program: 'main.sas', repository: { url: 'https://git.example/r.git', password: 'jeton' } },
      'refusé par MCP',
    ],
    [
      'mot de passe git vide',
      { program: 'main.sas', repository: { url: 'https://git.example/r.git', password: '' } },
      'console',
    ],
    [
      'archive ET dépôt',
      { program: 'main.sas', archive_key: 'lib_zip', repository: { url: 'https://git.example/r.git' } },
      's’excluent',
    ],
    ['dépôt ssh', { program: 'main.sas', repository: { url: 'git@git.example:r.git' } }, 'https://'],
    ['programme hors du projet', { program: '../etc/passwd.sas', archive_key: 'lib_zip' }, 'chemin relatif'],
    ['programme absolu', { program: '/etc/x.sas', archive_key: 'lib_zip' }, 'chemin relatif'],
    ['programme sans .sas', { program: 'main.py', archive_key: 'lib_zip' }, '.sas'],
    [
      'sous-dossier hors du dépôt',
      { program: 'm.sas', repository: { url: 'https://g/r.git', path: '../x' } },
      'sous-dossier',
    ],
    ['publication hors s3', { lines: ['run;'], output: 's3://A_B/x' }, 's3://<bucket'],
    ['ni lines ni program', { archive_key: 'lib_zip' }, '`program`'],
  ])('create_job refuse un projet sas : %s', async (_cas, extra, expected) => {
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

  it('create_job refuse program, archive_key ou une publication s3 hors d’un job sas', async () => {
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

  it('create_job refuse un job sas sans programme', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'vide',
      type: 'sas',
      lines: ['  '],
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain('programme SAS');
  });

  it('create_job refuse un job bash sans lignes', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'menage',
      type: 'bash',
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain('`lines`');
  });

  it('run_job crée un run et get_run le retrouve', async () => {
    const run = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(run.payload.status).toBe('queued');
    expect(run.payload.notified).toBe(true);
    const state = await harness.call('get_run', { job_id: 'job_1a7e', run_id: run.payload.run_id });
    expect(state.payload.run.id).toBe(run.payload.run_id);
    expect(state.payload.run.initiator).toBe('agent-mcp');
  });

  it('run_job : même Idempotency-Key = même run, external_ref lu par get_run et filtré par list_runs', async () => {
    const first = await harness.call('run_job', {
      job_id: 'job_1a7e',
      idempotency_key: 'calc-2026-12-05-a',
      external_ref: 'demande-42',
    });
    expect(first.isError).toBe(false);
    expect(first.payload.idempotent_replay).toBeUndefined();
    expect(first.payload.notified).toBe(true);

    const again = await harness.call('run_job', {
      job_id: 'job_1a7e',
      idempotency_key: 'calc-2026-12-05-a',
      external_ref: 'demande-42',
    });
    expect(again.payload.run_id).toBe(first.payload.run_id);
    expect(again.payload.idempotent_replay).toBe(true);
    // Rien n'a été lancé : pas de seconde notification.
    expect(again.payload.notified).toBe(false);

    const other = await harness.call('run_job', {
      job_id: 'job_1a7e',
      idempotency_key: 'calc-2026-12-05-b',
      external_ref: 'demande-43',
    });
    expect(other.payload.run_id).not.toBe(first.payload.run_id);

    const state = await harness.call('get_run', { job_id: 'job_1a7e', run_id: first.payload.run_id });
    expect(state.payload.run.external_ref).toBe('demande-42');

    const byJob = await harness.call('list_runs', { job_id: 'job_1a7e', external_ref: 'demande-42' });
    expect(byJob.payload.runs.map((run: { id: string }) => run.id)).toEqual([first.payload.run_id]);
    expect(byJob.payload.runs[0].external_ref).toBe('demande-42');
  });

  it('run_job : sans nom, le corps est déterministe (rejeu après approbation = même empreinte)', async () => {
    const one = await harness.call('run_job', { job_id: 'job_1a7e', external_ref: 'r-1' });
    const two = await harness.call('run_job', { job_id: 'job_1a7e', external_ref: 'r-1' });
    expect(one.payload.run.name).toBe('agent-mcp r-1');
    expect(two.payload.run.name).toBe(one.payload.run.name);
    const bare = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(bare.payload.run.name).toBe('agent-mcp run');
  });

  it('run_job refuse avant le réseau une clé d’idempotence ou une référence hors bornes', async () => {
    // Refus de schéma (zod) : levé par le protocole, avant le handler et avant tout appel à l'API.
    await expect(harness.call('run_job', { job_id: 'job_1a7e', idempotency_key: 'a b' })).rejects.toThrow();
    await expect(
      harness.call('run_job', { job_id: 'job_1a7e', external_ref: 'x'.repeat(257) }),
    ).rejects.toThrow();
  });

  it('run_job transmet le type d’instance choisi au lancement (F4.2)', async () => {
    const run = await harness.call('run_job', { job_id: 'job_1a7e', instance_type: 'standard-4' });
    expect(run.isError).toBe(false);
    expect(run.payload.run.instance_type).toBe('standard-4');
  });

  it('schedule_job pose un cron en JSON Patch RFC 6902', async () => {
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
          // L'infrastructure entre DANS la planification : sinon le run planifié échouerait
          // chaque lundi, comme `run_job` sans infrastructure (mesuré le 2026-09-25).
          infrastructure_id: 'inf_k3d',
          timezone: 'Europe/Paris',
        },
      },
    ]);
    expect(payload.job.schedule).toMatchObject({ cron_expression: '0 7 * * 1' });
    expect(payload.notified).toBe(true);
  });

  it('schedule_job remplace une planification existante (op `replace`)', async () => {
    const { payload } = await harness.call('schedule_job', {
      job_id: 'job_8f2c',
      cron_expression: '0 7 * * 1',
    });
    expect(payload.patch[0].op).toBe('replace');
  });

  it('schedule_job refuse une expression cron mal formée', async () => {
    const { payload, isError } = await harness.call('schedule_job', {
      job_id: 'job_1a7e',
      cron_expression: 'tous les lundis',
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain('5 champs');
  });

  it('schedule_job n’émet rien si la planification est déjà celle demandée', async () => {
    const { payload, isError } = await harness.call('schedule_job', {
      job_id: 'job_8f2c',
      cron_expression: '0 6 * * *',
    });
    expect(isError).toBe(true);
    expect(payload.kind).toBe('out_of_scope');
  });

  it('schedule_job garde le fuseau, le catch_up et l’infrastructure de la planification en place (défaut du 2026-10-10)', async () => {
    // Une première planification complète, sur une infrastructure qui n'est PAS la première exposée.
    const first = await harness.call('schedule_job', {
      job_id: 'job_1a7e',
      cron_expression: '0 7 * * 1',
      timezone: 'America/New_York',
      infrastructure_id: 'inf_autre',
      catch_up: 'all',
    });
    expect(first.isError, JSON.stringify(first.payload)).toBe(false);
    expect(first.payload.schedule).toEqual({
      type: 'cron',
      cron_expression: '0 7 * * 1',
      infrastructure_id: 'inf_autre',
      timezone: 'America/New_York',
      catch_up: 'all',
    });
    // Puis seule l'heure change. Avant le correctif, le `replace` d'un bloc perdait le fuseau et le
    // catch_up, et ramenait l'infrastructure à la première exposée (inf_k3d).
    const second = await harness.call('schedule_job', { job_id: 'job_1a7e', cron_expression: '30 8 * * 1' });
    expect(second.isError, JSON.stringify(second.payload)).toBe(false);
    expect(second.payload.patch).toEqual([
      {
        op: 'replace',
        path: '/schedule',
        value: {
          type: 'cron',
          cron_expression: '30 8 * * 1',
          infrastructure_id: 'inf_autre',
          timezone: 'America/New_York',
          catch_up: 'all',
        },
      },
    ]);
    expect(second.payload.kept_from_current.sort()).toEqual(['catch_up', 'infrastructure_id', 'timezone']);
    expect(fake.jobs().find((job) => job.id === 'job_1a7e')?.schedule).toMatchObject({
      infrastructure_id: 'inf_autre',
      timezone: 'America/New_York',
      catch_up: 'all',
    });
  });

  it('schedule_job pose catch_up, et un changement du seul catch_up est une écriture', async () => {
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

  it('schedule_job refuse un catch_up inconnu avant tout appel réseau (schéma zod)', async () => {
    const before = fake.jobs().find((job) => job.id === 'job_8f2c')?.schedule;
    // Un refus du schéma rend un texte d'erreur du protocole (« MCP error … »), pas une charge JSON.
    const result = await harness.client.callTool({
      name: 'schedule_job',
      arguments: { job_id: 'job_8f2c', cron_expression: '0 7 * * *', catch_up: 'parfois' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('catch_up');
    expect(fake.jobs().find((job) => job.id === 'job_8f2c')?.schedule).toEqual(before);
    expect(fake.notifications()).toHaveLength(0);
  });

  it('chaque écriture pousse une notification avec l’acteur agent-mcp', async () => {
    await harness.call('run_job', { job_id: 'job_1a7e' });
    await harness.call('schedule_job', { job_id: 'job_1a7e', cron_expression: '0 7 * * 1' });
    const notifications = fake.notifications();
    expect(notifications).toHaveLength(2);
    for (const notification of notifications) {
      expect((notification['vars'] as { actor: string }).actor).toBe('agent-mcp');
      // Le destinataire est le propriétaire du projet touché, jamais le tenant (personne ne le lirait).
      expect(notification['to']).toBe('usr_camille');
    }
    expect(notifications.map((notification) => (notification['vars'] as { action: string }).action)).toEqual([
      'run_job',
      'schedule_job',
    ]);
  });

  it('une notification en échec ne fait pas échouer l’action', async () => {
    fake.disable('sendNotification');
    const { payload, isError } = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(isError).toBe(false);
    expect(payload.run_id).toBeTruthy();
    expect(payload.notified).toBe(false);
    expect(payload.notification_error).toContain('501');
  });
});

/**
 * Ce que le vrai `graal-api` a imposé le 2026-09-25, rejoué ici pour ne pas le réapprendre :
 * un job veut un type d'instance, une identité et — pour un jeton machine — un propriétaire.
 */
describe('create_job contre les exigences mesurées du backend', () => {
  let harness: Harness;
  beforeEach(async () => {
    harness = await connect();
  });
  afterEach(() => harness.close());

  it('choisit le plus petit type d’instance et la première identité quand rien n’est précisé', async () => {
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'agregat-grand-est',
      type: 'bash',
      lines: ['echo ok'],
    });
    expect(isError).toBe(false);
    expect(payload.instance_type).toBe('standard-2');
    expect(payload.identity_id).toBe('idn_conso');
    const stored = fake.jobs().find((job) => job.id === payload.job_id);
    expect(stored?.options?.['instance_type']).toBe('standard-2');
    expect(stored?.identity_id).toBe('idn_conso');
    // Mode Application graal : le job est créé sous l'identité du client (son `azp`).
    expect(stored?.owner).toBe(FAKE_CLIENT_ID);
  });

  it('respecte le type d’instance et l’identité demandés, ou ceux de la configuration', async () => {
    const explicit = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'explicite',
      type: 'bash',
      lines: ['echo ok'],
      instance_type: 'standard-4',
      identity_id: 'idn_autre',
    });
    expect(explicit.payload.instance_type).toBe('standard-4');
    expect(explicit.payload.identity_id).toBe('idn_autre');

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

  it('sans identité visible, un appelant client (jeton d’agent) pose la sienne sur le job', async () => {
    // Un jeton d'agent EST une identité, que `GET /identities` ne lui montre pas sans rôle sur elle ;
    // graal-api le laisse se poser lui-même (IdentityUse). Constaté en prod le 2026-12-18.
    fake.clearIdentities();
    const { payload, isError } = await harness.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'soi-meme',
      type: 'bash',
      lines: ['echo ok'],
    });
    expect(isError).toBe(false);
    expect(payload.identity_id).toBe(FAKE_CLIENT_ID);
    expect(fake.jobs().find((job) => job.name === 'soi-meme')?.identity_id).toBe(FAKE_CLIENT_ID);
  });

  it('sans identité dans le tenant, un jeton d’utilisateur est refusé avant tout appel, geste nommé', async () => {
    // Un jeton d'utilisateur (azp = graal-ui) n'a pas de principal client : pas de recours à « soi ».
    const context = {
      tenant: { tenant: FAKE_TENANT },
      api: { call: async () => ({ data: [] }), principal: async () => undefined },
    } as unknown as ToolContext;
    const refusal = await resolveIdentity(context, undefined).then(
      () => undefined,
      (error: unknown) => error,
    );
    expect(refusal).toBeInstanceOf(PreconditionError);
    expect((refusal as PreconditionError).message).toContain('identité');
    expect((refusal as PreconditionError).hint).toContain('GRAAL_MCP_IDENTITY_ID');
  });

  it('notifie le propriétaire du projet ET les destinataires configurés, une notification chacun', async () => {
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

  it('un jeton présenté d’utilisateur n’envoie pas de propriétaire : le backend prend l’utilisateur', async () => {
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
    const client = new Client({ name: 'utilisateur', version: '0.0.0' });
    await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
    const result = await client.callTool({
      name: 'create_job',
      arguments: { project_id: FAKE_PROJECT, name: 'par-un-utilisateur', type: 'bash', lines: ['echo ok'] },
    });
    const payload = JSON.parse((result.content as Array<{ text?: string }>)[0]?.text ?? '{}');
    // Le SDK omet `isError` quand tout va bien : comparer à `true`, pas à `false`.
    expect(result.isError, JSON.stringify(payload)).not.toBe(true);
    // Le faux applique la règle du résolveur : jeton d'utilisateur ⇒ le propriétaire est l'utilisateur,
    // et le serveur MCP n'a envoyé aucun `owner` (sinon le faux l'aurait retenu tel quel).
    expect(fake.jobs().find((job) => job.id === payload.job_id)?.owner).toBe('usr_ui');
    await client.close();
    await server.close();
  });

  it('run_job résout l’infrastructure et la transmet ; schedule_job la met dans la planification', async () => {
    const run = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(run.isError).toBe(false);
    expect(run.payload.infrastructure_id).toBe('inf_k3d');
    expect(fake.runs().find((item) => item.id === run.payload.run_id)?.infrastructure_id).toBe('inf_k3d');

    const planned = await harness.call('schedule_job', { job_id: 'job_1a7e', cron_expression: '0 7 * * 1' });
    expect(planned.payload.schedule.infrastructure_id).toBe('inf_k3d');
  });

  it('run_job nomme le run : le backend l’exige (500 sans lui) et la console l’affiche', async () => {
    const auto = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(auto.isError).toBe(false);
    expect(String(fake.runs().find((item) => item.id === auto.payload.run_id)?.name)).toMatch(/^agent-mcp /);

    const named = await harness.call('run_job', { job_id: 'job_1a7e', name: 'agrégat Grand Est' });
    expect(fake.runs().find((item) => item.id === named.payload.run_id)?.name).toBe('agrégat Grand Est');
  });

  it('sans infrastructure, run_job refuse avant l’appel et nomme le geste', async () => {
    fake.clearInfrastructures();
    const { payload, isError } = await harness.call('run_job', { job_id: 'job_1a7e' });
    expect(isError).toBe(true);
    expect(payload.kind).toBe('precondition_failed');
    expect(payload.message).toContain('infrastructure');
    expect(payload.hint).toContain('GRAAL_MCP_INFRASTRUCTURE_ID');
    // Aucun run n'a été créé : le refus est antérieur à l'écriture.
    expect(fake.runs().filter((item) => item.job_id === 'job_1a7e')).toHaveLength(1);
  });

  it('une infrastructure explicite ou configurée l’emporte sur la résolution', async () => {
    const explicit = await harness.call('run_job', {
      job_id: 'job_1a7e',
      infrastructure_id: 'inf_explicite',
    });
    expect(explicit.payload.infrastructure_id).toBe('inf_explicite');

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

  it('R2.1 : une Application qui porte encore la revendication user écrit sous son propre client_id', async () => {
    // Un client Keycloak créé avant R2.1 porte `user` = son créateur. graal-api l'ignore désormais :
    // l'Application est un jeton CLIENT et doit nommer `owner` = son azp, jamais son créateur.
    fake.actAsUser('usr_camille');
    const session = await connect();
    const { payload, isError } = await session.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'pour-le-compte-de',
      type: 'bash',
      lines: ['echo ok'],
    });
    expect(isError).toBe(false);
    expect(fake.jobs().find((job) => job.id === payload.job_id)?.owner).toBe(FAKE_CLIENT_ID);
    await session.close();
  });
});
