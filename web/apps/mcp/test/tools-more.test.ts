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
import { IA_TOOLS } from './ia-tools.ts';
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
 * Les outils ajoutés par l'ADR 0022, un test (au moins) par outil, par un vrai client MCP contre
 * le faux `graal-api` (`fake-api.ts` + `fake-extra.ts`, servis par MSW).
 *
 * ⚠️ Rien ici n'a été éprouvé contre le vrai backend : la suite live ne couvre que les 13 outils
 * d'origine (`live-tools.ts`).
 */

let harness: Harness;
/** Session avec GRAAL_MCP_ALLOW_DESTRUCTIVE=1, pour les quatre outils destructifs. */
let destructive: Harness;
const exercised = new Set<string>();

async function call(session: Harness, name: string, args: Record<string, unknown> = {}) {
  exercised.add(name);
  return session.call(name, args);
}

/** Les paramètres de requête reçus par le faux pendant `run`, par chemin (le dernier appel l'emporte). */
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

describe('lecture — projets, jobs, runs', () => {
  it('get_project rend le projet, et ses compteurs avec include_stats', async () => {
    const plain = await call(harness, 'get_project', { project_id: FAKE_PROJECT });
    expect(plain.payload.project.name).toBe('conso-energie');
    expect(plain.payload.stats).toBeUndefined();
    const withStats = await call(harness, 'get_project', { project_id: FAKE_PROJECT, include_stats: true });
    expect(withStats.payload.stats).toMatchObject({ total: 2, running: 1 });
  });

  it('get_job include_stats ajoute les compteurs de runs', async () => {
    const { payload } = await call(harness, 'get_job', { job_id: 'job_8f2c', include_stats: true });
    expect(payload.job.id).toBe('job_8f2c');
    expect(payload.stats.completed).toBe(1);
  });

  it('get_run include_events rend les événements du run, et exige run_id', async () => {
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

  it('list_runs : par job, par projet (avec le job), et du tenant filtré par statut', async () => {
    const byJob = await call(harness, 'list_runs', { job_id: 'job_8f2c' });
    expect(byJob.payload.runs[0]).toMatchObject({ id: 'run_8f2c_1284', status: 'running' });
    const byProject = await call(harness, 'list_runs', { project_id: FAKE_PROJECT, limit: 5 });
    expect(byProject.payload.runs[0].job.name).toBeTruthy();
    const succeeded = await call(harness, 'list_runs', { status: 'succeeded' });
    expect(succeeded.payload.runs.map((run: { id: string }) => run.id)).toEqual(['run_1a7e_3310']);
    const both = await call(harness, 'list_runs', { job_id: 'job_8f2c', project_id: FAKE_PROJECT });
    expect(both.isError).toBe(true);
  });

  it('list_run_files puis read_run_file : texte en clair, binaire en base64', async () => {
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

  it('read_run_file refuse un chemin à la place d’un nom de fichier, avant tout appel', async () => {
    const result = await harness.client.callTool({
      name: 'read_run_file',
      arguments: { job_id: 'job_1a7e', run_id: 'run_1a7e_3310', filename: '../../etc/passwd' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('Input validation error');
  });
});

describe('lecture — workflows', () => {
  it('list_workflows résume chaque workflow (nombre de tâches), par projet ou tenant', async () => {
    const tenant = await call(harness, 'list_workflows');
    expect(tenant.payload.workflows[0]).toMatchObject({ id: 'wf_daily', tasks: 3 });
    const project = await call(harness, 'list_workflows', { project_id: FAKE_PROJECT, page: 0, size: 5 });
    expect(project.payload).toMatchObject({ project_id: FAKE_PROJECT, total: 1, size: 5 });
  });

  it('get_workflow rend la définition, et les compteurs avec include_stats', async () => {
    const { payload } = await call(harness, 'get_workflow', { workflow_id: 'wf_daily', include_stats: true });
    expect(payload.workflow.tasks).toHaveLength(3);
    expect(payload.stats.total).toBe(2);
  });

  it('get_workflow_run : le plus récent sans run_id, le détail et ses événements avec', async () => {
    const latest = await call(harness, 'get_workflow_run', { workflow_id: 'wf_daily' });
    expect(latest.payload).toMatchObject({ total_runs: 2, run: { id: 'wfr_0002' } });
    expect(latest.payload.recent).toHaveLength(2);
    const detail = await call(harness, 'get_workflow_run', { workflow_id: 'wf_daily', run_id: 'wfr_0001' });
    expect(detail.payload.run.status).toBe('succeeded');
    expect(detail.payload.events).toHaveLength(2);
  });
});

describe('lecture — données', () => {
  it('read_bucket_file lit un fichier texte, et tronque à max_bytes', async () => {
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

  it('read_bucket_file refuse un chemin avec `..` avant tout appel', async () => {
    const result = await harness.client.callTool({
      name: 'read_bucket_file',
      arguments: { bucket_id: 'bkt_conso', path: '/raw/../../secret' },
    });
    expect(result.isError).toBe(true);
  });

  it('get_table rend les métadonnées d’une table du catalogue', async () => {
    const { payload } = await call(harness, 'get_table', {
      layer: 'bronze',
      database: 'eco2mix',
      table: 'conso_regionale',
    });
    expect(payload.table).toMatchObject({ format: 'iceberg', technical_name: 'conso_regionale' });
  });

  it('list_datawarehouses ne rend ni identifiant ni mot de passe', async () => {
    const { payload } = await call(harness, 'list_datawarehouses');
    expect(payload.datawarehouses[0]).toMatchObject({ id: 'dwh_trino', type: 'trino', status: 'running' });
    expect(payload.datawarehouses[0].password).toBeUndefined();
    expect(payload.datawarehouses[0].username).toBeUndefined();
  });

  it('get_datawarehouse et ses tables, sans mot de passe même dans les options', async () => {
    const { payload } = await call(harness, 'get_datawarehouse', {
      datawarehouse_id: 'dwh_trino',
      include_tables: true,
    });
    expect(payload.datawarehouse.options).toEqual({ type: 'trino' });
    expect(payload.tables.map((table: { name: string }) => table.name)).toContain('conso_regionale');
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.warehousePassword);
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.optionsPassword);
  });

  it('verify_lowcode : valide, ou refusé avec la raison du moteur (sans isError)', async () => {
    const valid = await call(harness, 'verify_lowcode', { dag: DAG, language: 'pandas' });
    expect(valid.payload).toEqual({ valid: true, language: 'pandas' });
    expect(fakeExtra.lastCodeRequest()).toMatchObject({ action: 'verify', destination: 'pandas', dag: DAG });
    const invalid = await call(harness, 'verify_lowcode', {
      dag: { tasks: [{ id: 'x', type: 'inconnu' }] },
      language: 'pyspark',
    });
    expect(invalid.isError).toBe(false);
    expect(invalid.payload).toMatchObject({ valid: false, code: 'INVALID_DEFINITION' });
    expect(invalid.payload.reason).toContain('inconnu');
  });

  it('verify_lowcode refuse un DAG sans `tasks` avant tout appel', async () => {
    const { payload, isError } = await call(harness, 'verify_lowcode', {
      dag: { nodes: [] },
      language: 'pandas',
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain('dag.tasks');
    expect(fakeExtra.lastCodeRequest()).toBeUndefined();
  });

  it('generate_lowcode_code rend les fichiers de l’archive, en clair', async () => {
    const { payload } = await call(harness, 'generate_lowcode_code', { dag: DAG, language: 'pandas' });
    expect(payload.archive).toBe('etl_code_archive.zip');
    expect(payload.files.map((file: { name: string }) => file.name)).toEqual(['main.py', 'requirements.txt']);
    expect(payload.files[0].content).toContain('import pandas');
  });

  it('generate_lowcode_code : un 501 feature_disabled est rendu comme tel', async () => {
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

describe('lecture — plateforme', () => {
  it('list_workspaces pagine les espaces de travail', async () => {
    const { payload } = await call(harness, 'list_workspaces', { page: 0, size: 10 });
    expect(payload).toMatchObject({ total: 1, page: 0, size: 10 });
    expect(payload.workspaces[0]).toMatchObject({ id: 'wks_jupyter', type: 'jupyter', status: 'running' });
  });

  it('get_workspace et ses dernières lignes de journal', async () => {
    const { payload } = await call(harness, 'get_workspace', {
      workspace_id: 'wks_jupyter',
      include_logs: true,
      log_limit: 5,
    });
    expect(payload.workspace.public_url).toContain('https://');
    expect(payload.logs).toHaveLength(5);
    expect(payload.logs_truncated).toBe(true);
    expect(payload.logs[4].message).toBe('jupyter ligne 150');
  });

  it('list_experiments filtre par nom', async () => {
    const { payload } = await call(harness, 'list_experiments', {
      project_id: FAKE_PROJECT,
      name: 'prevision',
    });
    expect(payload.experiments.map((experiment: { id: string }) => experiment.id)).toEqual(['exp_prev']);
  });

  it('get_experiment rend l’expérience et les métriques de tous ses runs', async () => {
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

  it('list_experiment_runs rend les runs d’une expérience', async () => {
    const { payload } = await call(harness, 'list_experiment_runs', {
      project_id: FAKE_PROJECT,
      experiment_id: 'exp_prev',
    });
    expect(payload.runs.map((run: { name: string }) => run.name)).toEqual(['xgboost', 'lineaire']);
  });

  it('get_experiment_run rend métriques et paramètres', async () => {
    const { payload } = await call(harness, 'get_experiment_run', {
      project_id: FAKE_PROJECT,
      experiment_id: 'exp_prev',
      run_id: 'exr_xgb',
    });
    expect(payload.run.status).toBe('FINISHED');
    expect(payload.metrics.find((metric: { key: string }) => metric.key === 'rmse').value).toBe(412.3);
    expect(payload.params).toContainEqual({ key: 'max_depth', value: 6 });
  });

  it('list_models : les modèles, puis les versions d’un modèle', async () => {
    const models = await call(harness, 'list_models');
    expect(models.payload.models[0].id).toBe('mdl_prev');
    const versions = await call(harness, 'list_models', { model_id: 'mdl_prev' });
    expect(versions.payload.versions.map((version: { name: string }) => version.name)).toEqual(['1', '2']);
  });

  it('list_libraries rend les clés utilisables comme code_key', async () => {
    const { payload } = await call(harness, 'list_libraries');
    expect(payload.libraries[0]).toMatchObject({ key: 'lib_seed', filename: 'ingest.py' });
    const filtered = await call(harness, 'list_libraries', { ids: ['inexistante'] });
    expect(filtered.payload.total).toBe(0);
  });

  it('list_secrets rend les NOMS, jamais la valeur', async () => {
    const { payload } = await call(harness, 'list_secrets');
    expect(payload.secrets).toEqual([
      { id: 'sec_s3', name: 's3-conso', description: 'Accès au bucket brut' },
    ]);
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.secretValue);
  });

  it('list_infrastructures ne rend pas le kubeconfig, seulement le type de cible', async () => {
    const { payload } = await call(harness, 'list_infrastructures');
    expect(payload.infrastructures[0]).toMatchObject({ id: 'inf_k3d', target_type: 'kubernetes' });
    expect(JSON.stringify(payload)).not.toContain('kubeconfig');
    expect(JSON.stringify(payload)).not.toContain('apiVersion');
  });

  it('list_runtimes : les runtimes sans leur Dockerfile, puis les versions', async () => {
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

  it('list_instance_types rend le référentiel de dimensionnement', async () => {
    const { payload } = await call(harness, 'list_instance_types');
    expect(payload.instance_types.map((type: { id: string }) => type.id)).toContain('standard-2');
  });

  it('list_instance_types rend le prix à la minute du garde-fou, et null (jamais 0) sans prix', async () => {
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

  it('list_instance_types dit comment calculer le pire cas, et ce que veut dire un prix null', async () => {
    const tools = await harness.client.listTools();
    const tool = tools.tools.find((candidate) => candidate.name === 'list_instance_types');
    expect(tool?.description).toContain('price_per_minute × instances');
    expect(tool?.description).toContain('excluding VAT');
    expect(tool?.description).toContain('AGENT_RUN_COST_UNKNOWN');
  });

  it('list_quotas calcule ce qui reste', async () => {
    const { payload } = await call(harness, 'list_quotas');
    expect(payload.quotas[0]).toMatchObject({ key: 'workspaces.max', limit: 3, current: 1, remaining: 2 });
  });

  it('list_usages totalise les quantités par type', async () => {
    const { payload } = await call(harness, 'list_usages', { from: '2026-09-01', to: '2026-09-30' });
    expect(payload.quantity_by_type).toEqual({ INSTANCE: 15.5, EGRESS: 1.2 });
  });

  it('list_usages et get_costs d’un projet envoient for=project&project=<id>, jamais for=<id>', async () => {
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

  it('sans projet, list_usages et get_costs n’envoient pas de for (dimension tenant)', async () => {
    const queries = await capturedQueries(async () => {
      await call(harness, 'list_usages');
      await call(harness, 'get_costs');
    });
    expect(queries['/usages']).toEqual({});
    expect(queries['/costs']).toEqual({});
  });

  it('le faux refuse comme le backend l’ancienne forme for=<id> (400 WRONG_TYPE_PARAMETER) et for=project sans project', () => {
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

  it('list_usages refuse une date qui n’est pas ISO 8601', async () => {
    const result = await harness.client.callTool({ name: 'list_usages', arguments: { from: 'hier' } });
    expect(result.isError).toBe(true);
  });

  it('list_activity : l’audit, le plus récent d’abord, sans mot de passe', async () => {
    const { payload } = await call(harness, 'list_activity');
    expect(payload.kind).toBe('audit');
    expect(payload.entries[0].created).toBe('2026-09-24T08:00:00Z');
    expect(payload.entries[0].user).toEqual({ id: 'usr_camille', username: 'camille' });
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.auditPassword);
  });

  it('list_activity / list_audit_actions sans /audit/read (9a9b9a95) : forbidden, et le hint nomme le rôle', async () => {
    const refus = () =>
      HttpResponse.json(
        {
          code: 'UNAUTHORIZED',
          message: 'You need at one of the following action: /tenant/admin, /audit/read',
        },
        { status: 403, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
      );
    msw.use(http.get(/\/auditlogs$/u, refus), http.get(/\/audit\/actions$/u, refus));
    for (const tool of ['list_activity', 'list_audit_actions']) {
      const { payload, isError } = await call(harness, tool);
      expect(isError).toBe(true);
      expect(payload.kind).toBe('forbidden');
      expect(payload.status).toBe(403);
      expect(payload.code).toBe('UNAUTHORIZED');
      expect(payload.hint).toContain('/audit/read');
      expect(payload.hint).not.toContain('RBAC par projet');
    }
  });

  it('list_usages / get_costs sans /tenant/admin : forbidden, et le hint nomme le rôle et la voie par projet', async () => {
    const refus = () =>
      HttpResponse.json(
        { code: 'UNAUTHORIZED', message: 'You need at one of the following action: /tenant/admin' },
        { status: 403, headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' } },
      );
    msw.use(http.get(/\/usages$/u, refus), http.get(/\/costs$/u, refus));
    for (const tool of ['list_usages', 'get_costs']) {
      const { payload, isError } = await call(harness, tool);
      expect(isError).toBe(true);
      expect(payload.kind).toBe('forbidden');
      expect(payload.hint).toContain('/tenant/admin');
      expect(payload.hint).toContain('`for`');
      expect(payload.hint).not.toContain('RBAC par projet');
    }
  });

  it('list_audit_actions : le journal des actions, le plus récent d’abord, paginé par X-Cursor, sans IP', async () => {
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

  it('list_audit_actions filtre par acteur et par nature (F8.10), côté API, et rend actor et kind', async () => {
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

  it('list_audit_actions refuse un acteur ou une nature hors du contrat, avant tout appel', async () => {
    for (const args of [{ actor: 'ROBOT' }, { kind: 'DELETE' }]) {
      const result = await harness.client.callTool({ name: 'list_audit_actions', arguments: args });
      expect(result.isError).toBe(true);
      expect(JSON.stringify(result.content)).toContain('Input validation error');
    }
  });

  it('export_audit_actions : toute la période en un appel, comptée, tronquée à limit, sans IP', async () => {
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
    // Le format est demandé explicitement : sans lui, le backend choisit selon l'Accept.
    expect(queries['/audit/actions/export']).toEqual({ format: 'json' });
  });

  it('export_audit_actions passe les mêmes filtres que list_audit_actions (sans curseur ni limite)', async () => {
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

  it('export_audit_actions : la limite par défaut est 500, et 2000 au plus (refus avant le réseau)', async () => {
    const all = await call(harness, 'export_audit_actions');
    expect(all.payload).toMatchObject({ total: 4, returned: 4, truncated: false });
    const result = await harness.client.callTool({
      name: 'export_audit_actions',
      arguments: { limit: 2001 },
    });
    expect(result.isError).toBe(true);
  });

  it('export_audit_actions : un agent limité à un projet n’exporte que ce projet, et pas un autre', async () => {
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

  it('export_audit_actions sans /audit/read : forbidden, et le hint nomme le rôle', async () => {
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

  it('get_costs_by_project : chaque projet, le plus cher d’abord, null pour l’usage sans projet', async () => {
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

  it('get_costs_by_project : un montant rendu en chaîne (BigDecimal) est lu comme un nombre', async () => {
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

  it('get_costs_by_project : le taux d’utilisation (ADR 0089) quand l’API le porte ; inconnu = null, jamais 0', async () => {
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

  it('get_costs_by_project : un agent limité à un projet ne voit que la ligne de ce projet', async () => {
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

  it('get_costs_by_project sans /tenant/admin : forbidden, et le hint renvoie à get_costs par projet', async () => {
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

  it('list_identity_providers : la configuration de chaque fournisseur, JAMAIS son secret', async () => {
    const { payload, isError } = await call(harness, 'list_identity_providers');
    expect(isError).toBe(false);
    expect(payload.total).toBe(2);
    expect(payload.identity_providers[0]).toEqual({
      id: 'idp_entra',
      name: 'entra-id',
      type: 'oidc',
      client_id: 'graal-energie-demo',
      description: 'Annuaire du groupe',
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
    // Projection : `client_secret` n'est pas recopié ; filet : une clé de secret dans `metadata` est masquée.
    for (const provider of payload.identity_providers) expect(provider).not.toHaveProperty('client_secret');
    expect(ad.metadata.bind_credential).toBe('[redacted]');
    const text = JSON.stringify(payload);
    expect(text).not.toContain(PLANTED_SECRETS.identityProviderSecret);
    expect(text).not.toContain(PLANTED_SECRETS.bindCredential);
  });

  it('get_mfa_policy : la politique de double facteur relue dans le realm (F8.8)', async () => {
    const { payload, isError } = await call(harness, 'get_mfa_policy');
    expect(isError).toBe(false);
    expect(payload).toEqual({ policy: 'ADMINS', method: 'OTP', administrators: 2 });
  });

  it('get_secret_store (ADR 0095) : où vivent les valeurs, les NOMS des identifiants, jamais leurs valeurs', async () => {
    const { payload, isError } = await call(harness, 'get_secret_store');
    expect(isError).toBe(false);
    expect(payload).toMatchObject({
      provider: 'azure-key-vault',
      writes: 'external',
      credentials_set: ['client_secret'],
      values: { database: 1, external: 4 },
    });
    // Le faux rend AUSSI `credentials` (pire cas) : la projection ne le recopie pas.
    expect(payload).not.toHaveProperty('credentials');
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.secretStoreCredential);
  });

  it('check_secret_store (ADR 0095) : ok, ou le code nommé de l’échec', async () => {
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

  it('kerberos_client_config (ADR 0114, KG2e) : la configuration du poste, jamais une clé ni un certificat', async () => {
    const { payload, isError } = await call(harness, 'kerberos_client_config');
    expect(isError).toBe(false);
    expect(payload).toEqual({
      realm: 'ENERGIE-DEMO.GRAAL',
      principal: 'camille.martin@ENERGIE-DEMO.GRAAL',
      kdc: 'graal-kdc.graal-kerberos.svc.cluster.local:88',
      ca_pem: 'ancre-publique-pkinit-du-realm',
      krb5_conf: expect.stringContaining('pkinit_anchors = FILE:@GRAAL_PKINIT_ANCHORS@'),
    });
    const text = JSON.stringify(payload);
    expect(text).not.toContain('cle-privee-pkinit-ne-doit-pas-sortir');
    expect(text).not.toContain(PLANTED_SECRETS.kerberosCertificate);
  });

  it('filet (revue du 2026-11-09) : une clé privée PEM est masquée par sa valeur, keytab et root_secret_id par leur nom', () => {
    const key = PLANTED_SECRETS.kerberosPrivateKey;
    expect(
      redactSecrets({
        ca_pem: 'ancre-publique',
        anything: key,
        nested: [{ note: key }],
        keytab: 'BQIAAA',
        root_secret_id: 'sec_1',
      }),
    ).toEqual({
      ca_pem: 'ancre-publique',
      anything: REDACTED,
      nested: [{ note: REDACTED }],
      keytab: REDACTED,
      root_secret_id: REDACTED,
    });
  });

  it('kerberos_client_config sous un jeton d’agent : forbidden, le hint renvoie l’utilisateur à son poste', async () => {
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

  it('kerberos_client_config, tickets par SSO fermés : 409 nommé, le hint dit qui les ouvre', async () => {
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

  it('kerberos_kdc_status (ADR 0114, KG2e) : l’état du KDC, jamais l’identifiant de sa clé racine', async () => {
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
    // `sso_users` absent = faux (contrat) : l'agent n'a pas à le deviner.
    expect((await call(harness, 'kerberos_kdc_status')).payload.sso_users).toBe(false);
    fake.respond('getManagedKdc', {
      status: 404,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'KERBEROS_KDC_NOT_FOUND', message: 'The tenant has no managed Kerberos KDC' },
    });
    const missing = await call(harness, 'kerberos_kdc_status');
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'KERBEROS_KDC_NOT_FOUND' });
  });

  /** Le 501 que rend graal-api tant que le lot K2 n'est pas servi (`FeatureDisabledException#getError`). */
  const k2Disabled = (feature: string) => ({
    status: 501,
    headers: { 'Content-Type': 'application/json' },
    body: {
      code: 'feature_disabled',
      message: `La fonction « ${feature} » n'est pas activée sur cette installation.`,
    },
  });

  it('list_kerberos_realms (ADR 0114, K2) : nom, KDC, enctypes, géré ou déclaré — rien d’autre', async () => {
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
        // `enctypes` absent : le défaut du contrat, dit à l'agent.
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

  it('list_kerberos_realms : le 501 du lot K2 non servi est une erreur NOMMÉE, sans réessai', async () => {
    fake.respond('findKerberosRealms', k2Disabled('kerberos.realms'));
    const { payload, isError } = await call(harness, 'list_kerberos_realms');
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ kind: 'feature_disabled', status: 501, code: 'feature_disabled' });
    expect(payload.message).toContain('kerberos.realms');
    expect(payload.hint).toContain('reason kerberos.realms');
    expect(payload.hint).toContain('do not retry');
  });

  it('list_kerberos_identities (ADR 0114, K2) : nom, principal, realm, source, kvno, expiration, état — jamais où vit la clé', async () => {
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

  it('list_kerberos_identities : 501 nommé, 403 et 404 expliqués, garde de projet avant le réseau', async () => {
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

  it('get_mfa_policy sans /tenant/admin : forbidden, le hint nomme le rôle', async () => {
    fake.respond('getMfaPolicy', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNAUTHORIZED', message: 'You need at one of the following action: /tenant/admin' },
    });
    const { payload, isError } = await call(harness, 'get_mfa_policy');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('forbidden');
  });

  it('list_audit_actions filtre par type d’appelant et par résultat, côté API', async () => {
    const { payload } = await call(harness, 'list_audit_actions', {
      principal_type: 'CLIENT',
      result: 'ALLOWED',
    });
    expect(payload.entries.map((entry: { id: string }) => entry.id)).toEqual(['aud_0002']);
  });

  it('list_audit_actions : un agent limité à un projet ne lit que ce projet, et pas un autre', async () => {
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

  it('list_audit_actions sans le rôle /audit/read : le refus du backend est rendu tel quel', async () => {
    fake.respond('findAuditActions', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNAUTHORIZED', message: 'Not authorized' },
    });
    const { payload, isError } = await call(harness, 'list_audit_actions');
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ status: 403, kind: 'forbidden', code: 'UNAUTHORIZED' });
  });

  it('list_activity notifications : un jeton machine est refusé par le backend, et c’est dit', async () => {
    const { payload, isError } = await call(harness, 'list_activity', { kind: 'notifications' });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ status: 403, kind: 'forbidden', code: 'UNAUTHORIZED' });
  });
});

describe('écritures', () => {
  it('rerun_run relance avec l’infrastructure et les paramètres du run source', async () => {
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

  it('run_workflow porte le projet et l’infrastructure dans le run', async () => {
    const { payload } = await call(harness, 'run_workflow', { workflow_id: 'wf_daily' });
    expect(payload.run).toMatchObject({
      workflow_id: 'wf_daily',
      project_id: FAKE_PROJECT,
      infrastructure_id: 'inf_k3d',
    });
    expect(payload.run.parameters).toBeUndefined();
    expect(payload.notified).toBe(true);
  });

  it('run_workflow passe les paramètres en "name=value", objet ou liste, et refuse un nom de secret avant le réseau', async () => {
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

  it('upload_bucket_file dépose un fichier que read_bucket_file relit', async () => {
    const content = Buffer.from('a;b\n1;2\n').toString('base64');
    const upload = await call(harness, 'upload_bucket_file', {
      bucket_id: 'bkt_conso',
      directory: '/raw',
      filename: 'echantillon.csv',
      content,
    });
    expect(upload.payload).toMatchObject({ path: '/raw/echantillon.csv', size_bytes: 8 });
    const listed = await call(harness, 'list_bucket_files', { bucket_id: 'bkt_conso', path: '/raw' });
    expect(listed.payload.files.map((file: { name: string }) => file.name)).toContain('echantillon.csv');
    const read = await call(harness, 'read_bucket_file', {
      bucket_id: 'bkt_conso',
      path: '/raw/echantillon.csv',
    });
    expect(read.payload.content).toBe('a;b\n1;2\n');
  });

  it('set_table_description : `add` puis `replace`, et rien si c’est déjà la même', async () => {
    const table = { layer: 'gold', database: 'previsions', table: 'conso_temp_daily' };
    const first = await call(harness, 'set_table_description', {
      ...table,
      description: 'Conso × température',
    });
    expect(first.payload.patch[0].op).toBe('add');
    expect(first.payload.table.description).toBe('Conso × température');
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

  it('create_workspace démarre un espace avec les défauts et le propriétaire du jeton machine', async () => {
    const { payload, isError } = await call(harness, 'create_workspace', { name: 'analyse', type: 'vscode' });
    expect(isError).toBe(false);
    expect(payload).toMatchObject({ instance_type: 'standard-2', infrastructure_id: 'inf_k3d' });
    expect(payload.workspace.status).toBe('pending');
    const created = fakeExtra.workspaces().find((workspace) => workspace.id === payload.workspace_id);
    expect(created?.['owner']).toBe(FAKE_CLIENT_ID);
    expect(created?.['labels']).toMatchObject({ 'graal.systems/agent': 'agent-mcp' });
  });

  it('create_workspace refuse, avant le réseau, un type dont l’image n’est pas épinglée (docker.io, dette C13)', async () => {
    const before = fakeExtra.workspaces().length;
    const result = await harness.client.callTool({
      name: 'create_workspace',
      arguments: { name: 'tableau', type: 'superset' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('Input validation error');
    expect(fakeExtra.workspaces()).toHaveLength(before);
  });

  it('create_workspace rend le refus de quota du backend tel quel', async () => {
    await call(harness, 'create_workspace', { name: 'a', type: 'jupyter' });
    await call(harness, 'create_workspace', { name: 'b', type: 'jupyter' });
    const { payload, isError } = await call(harness, 'create_workspace', { name: 'c', type: 'jupyter' });
    expect(isError).toBe(true);
    expect(payload.code).toBe('QUOTA_EXCEEDED');
  });
});

describe('endpoints de serving (F7.4, ADR 0063)', () => {
  it('list_endpoints et get_endpoint : la version servie, les répliques, le statut ; metadata sur demande', async () => {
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

  it('predict relaie le corps tel quel et rend la réponse du modèle ; une entrée refusée rend le 400 du modèle', async () => {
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

  it('create_endpoint sert une version du registre, avec les défauts et le propriétaire du jeton machine', async () => {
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
    // Le modèle d'un autre projet : le refus du backend, tel quel.
    const foreign = await call(harness, 'create_endpoint', {
      project_id: FAKE_PROJECT,
      name: 'autre',
      model_id: 'prj_meteo.prevision',
      model_version: '1',
    });
    expect(foreign.payload.code).toBe('ENDPOINT_INVALID');
  });

  it('scale_endpoint : 0 arrête (predict rend alors 503), une borne hors de 0..10 est refusée avant le réseau', async () => {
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
  it('cancel_run arrête un run en cours, et laisse un run terminé tel quel', async () => {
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

  it('cancel_workflow_run arrête un run de workflow', async () => {
    const { payload } = await call(destructive, 'cancel_workflow_run', {
      workflow_id: 'wf_daily',
      run_id: 'wfr_0002',
    });
    expect(payload.cancelled).toBe(true);
    expect(fakeExtra.workflowRuns().find((run) => run.id === 'wfr_0002')?.status).toBe('killed');
  });

  it('delete_workspace arrête et supprime, et notifie', async () => {
    const { payload } = await call(destructive, 'delete_workspace', { workspace_id: 'wks_jupyter' });
    expect(payload).toMatchObject({ deleted: true, name: 'exploration' });
    expect(fakeExtra.workspaces()).toHaveLength(0);
    const missing = await call(destructive, 'delete_workspace', { workspace_id: 'wks_jupyter' });
    expect(missing.payload.kind).toBe('not_found');
  });

  it('delete_bucket_file supprime des fichiers, et refuse un répertoire avant tout appel', async () => {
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

  it('un destructif passe par la même garde de projet que les écritures', async () => {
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

describe('garde de projet sur les lectures ajoutées', () => {
  it('un agent limité à un projet ne voit que ses runs et ses workflows, et pas un autre projet', async () => {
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

describe('aucune valeur de secret ne sort', () => {
  it('même quand une erreur du backend en porte une, le filet la masque', async () => {
    fake.respond('findQuotas', {
      status: 500,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNKNOWN', message: 'boom', password: 'fuite', details: { secret_key: 'fuite' } },
    });
    const { payload } = await call(harness, 'list_quotas');
    expect(JSON.stringify(payload)).not.toContain('fuite');
    expect(payload.details.password).toBe('[redacted]');
  });
});

describe('galerie de gabarits et actions low-code (ADR 0033)', () => {
  const VALUES = {
    bucket: 'energie-demo',
    input_path: 'raw/eco2mix/',
    column: 'code_insee_region',
    value: '11',
  };

  it('list_templates : la galerie, puis les paramètres de la DERNIÈRE version d’un gabarit', async () => {
    const all = await call(harness, 'list_templates');
    expect(all.isError).toBe(false);
    expect(all.payload.templates).toEqual([
      expect.objectContaining({ name: 'filtrer-parquet-s3', latest_version: '1.1.0' }),
    ]);
    const one = await call(harness, 'list_templates', { name: 'filtrer-parquet-s3' });
    expect(one.payload).toMatchObject({ versions: ['1.0.0', '1.1.0'], version: '1.1.0' });
    expect(one.payload.template.parameters.map((p: { name: string }) => p.name)).toEqual([
      'bucket',
      'input_path',
      'column',
      'value',
    ]);
    const missing = await call(harness, 'list_templates', { name: 'inconnu' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'TEMPLATE_NOT_FOUND' });
  });

  it('list_templates refuse avant le réseau un nom qui changerait le chemin', async () => {
    const result = await harness.client.callTool({
      name: 'list_templates',
      arguments: { name: '../secrets' },
    });
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain('Input validation error');
  });

  it('render_template rend le DAG rempli (dernière version par défaut), sans rien créer ni notifier', async () => {
    const before = fake.notifications().length;
    const { payload, isError } = await call(harness, 'render_template', {
      name: 'filtrer-parquet-s3',
      values: VALUES,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.version).toBe('1.1.0');
    expect(payload.dag.tasks[0].params.connector.options.bucket).toBe('energie-demo');
    expect(fake.notifications()).toHaveLength(before);
  });

  it('render_template rend le refus de valeurs du backend tel quel (400 TEMPLATE_INVALID_VALUES)', async () => {
    const { payload, isError } = await call(harness, 'render_template', {
      name: 'filtrer-parquet-s3',
      version: '1.0.0',
      values: { bucket: 'b' },
    });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ kind: 'api_error', status: 400, code: 'TEMPLATE_INVALID_VALUES' });
  });

  it('sans /lowcode/execute, le 403 nomme le rôle manquant', async () => {
    fake.respond('GenerateTemplate', {
      status: 403,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
      body: { code: 'UNAUTHORIZED', message: 'Not authorized, /lowcode/execute required' },
    });
    const { payload } = await call(harness, 'render_template', {
      name: 'filtrer-parquet-s3',
      values: VALUES,
    });
    expect(payload.kind).toBe('forbidden');
    expect(payload.hint).toContain('/lowcode/execute');
  });

  it('verify_dag rend le rapport du moteur (schéma par tâche, frameworks), puis un refus en valid: false', async () => {
    const dag = { id: 'd', tasks: [{ id: 'lecture', type: 'read' }] };
    const ok = await call(harness, 'verify_dag', { dag, language: 'pandas' });
    expect(ok.payload).toMatchObject({ valid: true, frameworks: ['pandas', 'pyspark'] });
    expect(ok.payload.schema.lecture).toEqual([{ name: 'c', type: 'str' }]);
    expect(fakeExtra.taskActions().at(-1)).toEqual({ type: 'verify', language: 'pandas', dag });
    const refused = await call(harness, 'verify_dag', {
      dag: { id: 'd', tasks: [{ id: 'x', type: 'inconnu' }] },
      language: 'pyspark',
    });
    expect(refused.payload).toMatchObject({ valid: false, code: 'INVALID_DEFINITION' });
    const malformed = await call(harness, 'verify_dag', { dag: { id: 'd' }, language: 'pandas' });
    expect(malformed.isError).toBe(true);
    expect(fakeExtra.taskActions()).toHaveLength(2);
  });
});

describe('espaces de travail : démarrer, arrêter (ADR 0033)', () => {
  it('stop_workspace puis start_workspace : 202, notification signée par l’agent, fichiers gardés', async () => {
    const stop = await call(harness, 'stop_workspace', { workspace_id: 'wks_jupyter' });
    expect(stop.isError, JSON.stringify(stop.payload)).toBe(false);
    expect(stop.payload).toMatchObject({ accepted: true, previous_status: 'running', notified: true });
    const start = await call(harness, 'start_workspace', { workspace_id: 'wks_jupyter' });
    expect(start.payload.previous_status).toBe('stopped');
    expect(fakeExtra.workspaceActions()).toEqual([
      { workspace_id: 'wks_jupyter', action: 'stop' },
      { workspace_id: 'wks_jupyter', action: 'start' },
    ]);
    // L'espace n'est pas supprimé : arrêter n'est pas détruire.
    expect(fakeExtra.workspaces().some((workspace) => workspace.id === 'wks_jupyter')).toBe(true);
    const last = fake.notifications().at(-1) as { vars?: Record<string, string> };
    expect(last.vars).toMatchObject({ action: 'start_workspace', actor_kind: 'agent', actor: 'agent-mcp' });
  });

  it('un espace inconnu rend le 404 du contrat ; un espace d’un autre projet est refusé avant la bascule', async () => {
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

describe('volet social : timeline, commentaire, abonnement (ADR 0033)', () => {
  it('list_activity kind project : la timeline du projet, paginée par X-Cursor', async () => {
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

  it('list_activity kind project : un agent limité à un projet ne lit pas la timeline d’un autre', async () => {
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

  it('comment_activity ajoute le commentaire et notifie ; activité inconnue → 404', async () => {
    const { payload, isError } = await call(harness, 'comment_activity', {
      activity_id: 'act_0003',
      comment: 'Run relu : les valeurs ND sont attendues.',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.total).toBe(1);
    expect(fakeExtra.comments('act_0003')[0]).toMatchObject({
      comment: 'Run relu : les valeurs ND sont attendues.',
    });
    // Sans projet configuré ni GRAAL_MCP_NOTIFY_TO, personne à prévenir : l'écriture passe, et le dit.
    expect(payload).toMatchObject({ notified: false, notified_users: [] });
    const missing = await call(harness, 'comment_activity', { activity_id: 'act_absente', comment: 'x' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'ACTIVITY_NOT_FOUND' });
    const empty = await call(harness, 'comment_activity', { activity_id: 'act_0003', comment: '   ' });
    expect(empty.isError).toBe(true);
    expect(fakeExtra.comments('act_0003')).toHaveLength(1);
  });

  it('follow_resource : 201 puis idempotent (already_following), sur le bon chemin par type', async () => {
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

describe('limite de débit : 429 et Retry-After (dette 4)', () => {
  it('un 429 avec un Retry-After court est rejoué UNE fois, et l’appel aboutit', async () => {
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

  it('un second 429, ou un Retry-After trop long, remonte en rate_limited avec le délai', async () => {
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

describe('query_sql : SQL de lecture sur un entrepôt (ADR 0020 §5)', () => {
  it('sans entrepôt nommé, prend celui de type trino ; rend colonnes typées, lignes bornées et page suivante', async () => {
    const { payload, isError } = await call(harness, 'query_sql', {
      sql: '-- les régions\nSELECT code_insee_region, libelle, consommation FROM conso_regionale',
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
    // La première cellule fait 5 000 caractères : coupée à 1 000 pour le contexte du modèle.
    expect(payload.rows[0][1]).toHaveLength(1001);
    expect(payload).toMatchObject({ cells_cut: 1, cell_limit_chars: 1000 });
    expect(fakeExtra.queries().at(-1)).toMatchObject({ limit: 10, page: 0 });
    // Aucune valeur sensible de l'entrepôt ne sort.
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.warehousePassword);
  });

  it('la page suivante, puis la dernière (has_more faux)', async () => {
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
    ['/* commentaire */ CREATE TABLE x (a int)', 'only SELECT'],
  ])('refuse avant le réseau : %s', async (sql, reason) => {
    const result = await harness.client.callTool({ name: 'query_sql', arguments: { sql } });
    exercised.add('query_sql');
    expect(result.isError).toBe(true);
    expect(JSON.stringify(result.content)).toContain(reason);
    expect(fakeExtra.queries()).toHaveLength(0);
  });

  it('admet SELECT, WITH, SHOW, DESCRIBE, EXPLAIN et un point-virgule final', async () => {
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

  it('un refus hors entrepôt et une erreur du moteur sont des kinds nommés, pas des pannes', async () => {
    const forbidden = await call(harness, 'query_sql', { sql: 'SELECT * FROM t_autre.conso' });
    expect(forbidden.payload).toMatchObject({
      kind: 'query_refused',
      status: 400,
      code: 'DATAWAREHOUSE_QUERY_FORBIDDEN',
    });
    expect(forbidden.payload.hint).toContain('SHOW TABLES');
    const failed = await call(harness, 'query_sql', { sql: 'SELECT colonne_inconnue FROM conso_regionale' });
    expect(failed.payload).toMatchObject({ kind: 'query_failed', code: 'DATAWAREHOUSE_QUERY_FAILED' });
    const unknown = await call(harness, 'query_sql', { sql: 'SELECT 1', datawarehouse_id: 'dwh_absent' });
    expect(unknown.payload.kind).toBe('not_found');
  });

  const warehouses = (content: unknown[]) => ({
    status: 200,
    headers: { 'Content-Type': 'application/vnd.graal.systems.v1.datawarehouse+json' },
    body: { content, number: 0, size: 200, total: content.length, pages: 1 },
  });

  it('forme de dev (2026-10-15) : `type: managed`, moteur dans `options.type` — c’est lui qu’on prend', async () => {
    // `entrepot-dev` : l'entrepôt Trino de la plateforme, tel que GET /datawarehouses le rend sur dev.
    // Un entrepôt externe PostgreSQL le précède dans la liste : il ne doit pas être choisi.
    fake.respond(
      'findDataWarehouses',
      warehouses([
        { id: 'dwh_pg', name: 'pg-externe', type: 'external', options: { type: 'postgresql' } },
        { id: 'dwh_trino', name: 'entrepot-dev', type: 'managed', options: { type: 'trino' } },
      ]),
    );
    const { payload, isError } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datawarehouse).toEqual({
      id: 'dwh_trino',
      name: 'entrepot-dev',
      type: 'managed',
      engine: 'trino',
    });
    expect(fakeExtra.queries()).toHaveLength(1);
  });

  it('plusieurs Trino : le `managed` (celui de la plateforme) passe avant un autre, puis la forme ancienne', async () => {
    fake.respond(
      'findDataWarehouses',
      warehouses([
        { id: 'dwh_ancien', type: 'trino' },
        { id: 'dwh_ext', type: 'external', options: { type: 'trino' } },
        { id: 'dwh_trino', type: 'managed', options: { type: 'trino' } },
      ]),
    );
    const { payload, isError } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datawarehouse).toMatchObject({ id: 'dwh_trino', type: 'managed' });
  });

  it('forme ancienne seule (`type: trino`, sans `options.type`) : encore acceptée', async () => {
    fake.respond('findDataWarehouses', warehouses([{ id: 'dwh_trino', name: 'trino-conso', type: 'trino' }]));
    const { payload, isError } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.datawarehouse).toMatchObject({ id: 'dwh_trino', type: 'trino', engine: 'trino' });
  });

  it('un `managed` dont le moteur n’est pas Trino (Starburst) n’est pas un défaut : precondition_failed', async () => {
    fake.respond(
      'findDataWarehouses',
      warehouses([{ id: 'dwh_sb', type: 'managed', options: { type: 'starburst' } }]),
    );
    const { payload } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(payload.kind).toBe('precondition_failed');
    expect(fakeExtra.queries()).toHaveLength(0);
  });

  it('sans entrepôt trino lisible : precondition_failed, sans requête', async () => {
    fake.respond('findDataWarehouses', {
      status: 200,
      headers: { 'Content-Type': 'application/vnd.graal.systems.v1.datawarehouse+json' },
      body: { content: [{ id: 'dwh_pg', type: 'postgresql' }], number: 0, size: 200, total: 1, pages: 1 },
    });
    const { payload } = await call(harness, 'query_sql', { sql: 'SELECT 1' });
    expect(payload.kind).toBe('precondition_failed');
    expect(fakeExtra.queries()).toHaveLength(0);
  });

  it('un entrepôt dont le moteur est absent rend le 501 feature_disabled tel quel', async () => {
    fake.disable('queryDataWarehouse');
    const { payload } = await call(harness, 'query_sql', { sql: 'SELECT 1', datawarehouse_id: 'dwh_trino' });
    expect(payload.kind).toBe('feature_disabled');
  });
});

describe('search : recherche globale filtrée par droit (ADR 0043)', () => {
  it('GET /search : résultats typés, filtre de types ; un terme vide est refusé avant le réseau', async () => {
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

  it('un agent limité à un projet ne reçoit rien d’un autre projet', async () => {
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

describe('get_usage_metrics : usage CPU et mémoire (ADR 0053)', () => {
  it('un run : résumé (dernière, min, max, moyenne) et points ; un périmètre incomplet est refusé avant le réseau', async () => {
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

describe('sessions interactives et registre de modèles (ADR 0042)', () => {
  it('list_sessions liste, puis lit une session par son identifiant', async () => {
    const all = await call(harness, 'list_sessions');
    expect(all.isError).toBe(false);
    expect(all.payload.total).toBe(1);
    const one = await call(harness, 'list_sessions', { session_id: 'ses_analyse' });
    expect(one.payload.session).toMatchObject({ id: 'ses_analyse', kernel: 'python3', status: 'running' });
  });

  it('create_session démarre une session (infrastructure et type résolus), puis run_session_cell y exécute du code', async () => {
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

  it('run_session_cell sur une session inconnue rend le 404 du backend', async () => {
    const { isError, payload } = await call(harness, 'run_session_cell', {
      session_id: 'ses_absente',
      code: '1',
    });
    expect(isError).toBe(true);
    expect(payload.code).toBe('SESSION_NOT_FOUND');
  });

  it('register_model_version crée le modèle du projet au besoin, puis la version depuis le run', async () => {
    const first = await call(harness, 'register_model_version', {
      project_id: FAKE_PROJECT,
      name: 'nouveau',
      source: 'runs:/abc123/model',
      run_id: 'abc123',
    });
    expect(first.isError, JSON.stringify(first.payload)).toBe(false);
    expect(first.payload).toMatchObject({
      model_id: `${FAKE_PROJECT}.nouveau`,
      model_created: true,
      version: { id: '1' },
    });
    const second = await call(harness, 'register_model_version', {
      project_id: FAKE_PROJECT,
      name: 'nouveau',
      source: 'runs:/def456/model',
    });
    expect(second.payload).toMatchObject({ model_created: false, version: { id: '2' } });
    // Une source hors du projet (s3://) est refusée AVANT le réseau (schéma de l'outil).
    const refused = await harness.client.callTool({
      name: 'register_model_version',
      arguments: { project_id: FAKE_PROJECT, name: 'nouveau', source: 's3://bucket/poids' },
    });
    expect(refused.isError).toBe(true);
  });

  it('set_model_version_stage passe une version en Production avec un alias', async () => {
    const { isError, payload } = await call(harness, 'set_model_version_stage', {
      model_id: `${FAKE_PROJECT}.prevision`,
      version_id: '1',
      stage: 'Production',
      aliases: ['champion'],
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.version).toMatchObject({ stage: 'Production', aliases: ['champion'] });
  });

  it('delete_session (destructif) supprime la session et son noyau', async () => {
    const { isError, payload } = await call(destructive, 'delete_session', { session_id: 'ses_analyse' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload.deleted).toBe(true);
    expect(fakeExtra.sessions()).toHaveLength(0);
  });
});

describe('facturation (lot L01) : lecture seule', () => {
  it('list_invoices : la page, filtrée par statut côté serveur', async () => {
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
    // `metadata` (lignes internes) n'entre pas dans la projection.
    expect(all.payload.invoices[0].metadata).toBeUndefined();
    const unpaid = await call(harness, 'list_invoices', { status: 'UNPAID' });
    expect(unpaid.payload.invoices.map((invoice: { id: string }) => invoice.id)).toEqual(['GS41']);
  });

  it('un avoir se voit : kind credit_note, la facture qu’il annule, et la facture pointe son avoir', async () => {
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

  it('list_invoices refuse un statut inconnu avant le réseau', async () => {
    const result = await harness.client.callTool({ name: 'list_invoices', arguments: { status: 'DRAFT' } });
    expect(result.isError).toBe(true);
  });

  it('get_invoice : la facture ; avec include_pdf, le PDF en base64', async () => {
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

  it('get_invoice : un rendu PDF coupé rend le 501 feature_disabled tel quel', async () => {
    fake.disable('downloadInvoiceById');
    const { payload } = await call(harness, 'get_invoice', { invoice_id: 'GS41', include_pdf: true });
    expect(payload.kind).toBe('feature_disabled');
  });

  it('list_transactions / get_transaction : statut, référence de paiement, sans identifiant distant', async () => {
    const pending = await call(harness, 'list_transactions', { status: 'pending' });
    expect(pending.payload.transactions).toEqual([
      expect.objectContaining({ id: 'txn_gs41', invoice_id: 'GS41', payment_reference: 'GS41' }),
    ]);
    const one = await call(harness, 'get_transaction', { transaction_id: 'txn_gs40' });
    expect(one.payload.transaction).toMatchObject({ status: 'succeeded', invoice_id: 'GS40' });
    expect(JSON.stringify(pending.payload)).not.toContain('remote-ne-doit-pas-sortir');
  });

  it('list_payment_methods : le favori nommé, l’IBAN masqué même si le serveur le rendait en clair', async () => {
    const { payload } = await call(harness, 'list_payment_methods');
    expect(payload.favorite).toBe('pm_sepa');
    expect(payload.payment_methods[0].details).toMatchObject({
      type: 'sepa',
      iban: 'FR76 •••• •••• 0189',
      mandate_reference: 'GRAAL-K7MW3QX9PZ4TB2HD',
    });
    expect(JSON.stringify(payload)).not.toContain(PLANTED_IBAN);
  });

  it('get_payment_provider : manual par défaut, coordonnées de virement de l’opérateur', async () => {
    const { payload } = await call(harness, 'get_payment_provider');
    expect(payload).toMatchObject({ provider: 'manual', sepa_creditor_identifier: 'FR12ZZZ123456' });
    expect(payload.bank_transfer.bic).toBe('GRALFRPPXXX');
  });

  it('sans /tenant/admin : forbidden, et le hint nomme le rôle', async () => {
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

/** Appel dont la réponse peut être un refus du schéma zod (texte « MCP error … », pas du JSON). */
async function raw(session: Harness, name: string, args: Record<string, unknown>) {
  exercised.add(name);
  const result = await session.client.callTool({ name, arguments: args });
  const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
  return { isError: result.isError === true, text };
}

describe('orchestration : planifier un workflow, backfills, tentatives d’étape (2026-10-10)', () => {
  it('schedule_workflow remplace le cron d’un workflow, résout l’infrastructure absente et pose catch_up', async () => {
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
    // Rejouer la même planification n'émet rien.
    const again = await call(harness, 'schedule_workflow', {
      workflow_id: 'wf_daily',
      cron_expression: '0 4 * * *',
    });
    expect(again.payload.kind).toBe('out_of_scope');
  });

  it('create_backfill rejoue un cron passé, en application/json, et notifie', async () => {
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
    // Les dates partent normalisées en UTC (le backend lit un Instant).
    expect(fakeOrchestration.backfills().at(-1)).toMatchObject({
      start: '2026-09-01T00:00:00.000Z',
      end: '2026-09-02T22:00:00.000Z',
      max_parallel: 2,
    });
    const post = fakeOrchestration.media().find((request) => request.method === 'POST');
    expect(post).toMatchObject({ accept: 'application/json', contentType: 'application/json' });
    expect(payload.notified).toBe(true);
  });

  it('create_backfill refuse avant le réseau : fin future, début ≥ fin, parallélisme hors 1-5, date sans décalage', async () => {
    const future = new Date(Date.now() + 86_400_000).toISOString();
    const cases: Array<[Record<string, unknown>, RegExp | undefined]> = [
      [{ start: '2026-09-01T00:00:00Z', end: future }, /futur/],
      [{ start: '2026-09-03T00:00:00Z', end: '2026-09-03T00:00:00Z' }, /précéder/],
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

  it('create_backfill : une cible sans cron est refusée en nommant le geste ; un chevauchement rend le 400 du backend', async () => {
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

  it('get_backfill rend un backfill, ou la liste de la cible sans backfill_id', async () => {
    const one = await call(harness, 'get_backfill', {
      kind: 'job',
      target_id: 'job_8f2c',
      backfill_id: 'bkf_aout',
    });
    expect(one.payload.backfill).toMatchObject({
      id: 'bkf_aout',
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

  it('cancel_backfill (destructif) arrête, RELIT le backfill (202 non lu par le client), et laisse un backfill fini tel quel', async () => {
    const absent = await harness.client
      .callTool({
        name: 'cancel_backfill',
        arguments: { kind: 'job', target_id: 'job_8f2c', backfill_id: 'bkf_aout' },
      })
      .then(
        (result) => result.isError === true,
        () => true,
      );
    expect(absent).toBe(true);
    const { payload, isError } = await call(destructive, 'cancel_backfill', {
      kind: 'job',
      target_id: 'job_8f2c',
      backfill_id: 'bkf_aout',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ cancelled: true, status: 'cancelled' });
    expect(payload.backfill).toMatchObject({ pending: 0, cancelled: 6 });
    expect(payload.notified).toBe(true);
    // La relecture après le DELETE : GET, DELETE, GET sur le backfill.
    expect(
      fakeOrchestration
        .media()
        .filter((request) => request.path.endsWith('/bkf_aout'))
        .map((request) => request.method),
    ).toEqual(['GET', 'DELETE', 'GET']);
    const again = await call(destructive, 'cancel_backfill', {
      kind: 'job',
      target_id: 'job_8f2c',
      backfill_id: 'bkf_aout',
    });
    expect(again.payload).toMatchObject({ cancelled: false, status: 'cancelled' });
  });

  it('get_workflow_run_steps rend chaque tentative et, par tâche, la dernière avec ses sorties (raccourcies) et sa progression', async () => {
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
    // Sorties raccourcies en gardant leur forme : nombre intact, liste et chaîne coupées et comptées.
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

describe('orchestration : déclencheurs (2026-10-10)', () => {
  it('list_triggers rend les déclencheurs du projet, l’URL des webhooks, et jamais un secret', async () => {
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
    // Le faux PLANTE un secret dans la liste (régression simulée du backend) : rien ne sort.
    expect(text).not.toContain(PLANTED_TRIGGER_SECRET);
  });

  it('create_trigger webhook : le secret sort UNE fois, explicitement, avec l’URL et la signature', async () => {
    const result = await destructive.client.callTool({
      name: 'create_trigger',
      arguments: {
        project_id: FAKE_PROJECT,
        name: 'relance signée',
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
    // Une seule occurrence dans toute la sortie : la copie enveloppée, pas le champ du déclencheur.
    expect(text.split(secret!).length - 1).toBe(1);
    expect(payload.trigger.secret).toBeUndefined();
    expect(payload.webhook.url).toBe(`${FAKE_API_URL}/triggers/${payload.trigger_id}/hooks`);
    expect(payload.webhook.signature.headers['X-Graal-Signature']).toContain('HMAC-SHA256');
    expect(payload.webhook.secret_notice).toMatch(/ONCE/);
    // La notification ne porte jamais le secret.
    expect(JSON.stringify(fake.notifications())).not.toContain(secret);
    // Relu ensuite par n'importe quel outil, il n'existe plus.
    const listed = await call(harness, 'list_triggers', { project_id: FAKE_PROJECT });
    expect(JSON.stringify(listed.payload)).not.toContain(secret);
  });

  it('create_trigger run_completed et object_created : pas de webhook dans la réponse, sources transmises', async () => {
    const chained = await call(harness, 'create_trigger', {
      project_id: FAKE_PROJECT,
      name: 'après ingestion',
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
      name: 'dépôt brut',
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

  it('create_trigger valide chaque type avant le réseau', async () => {
    const base = { project_id: FAKE_PROJECT, name: 't', target_kind: 'job', target_id: 'job_8f2c' };
    const refused: Array<[Record<string, unknown>, string | undefined]> = [
      [{ type: 'run_completed', source_id: 'job_1a7e' }, 'source_kind'],
      [{ type: 'run_completed', source_kind: 'job' }, 'source_id'],
      [{ type: 'run_completed', source_kind: 'job', source_id: 'job_8f2c' }, 'boucle'],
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

  it('list_trigger_events rend les événements, le plus récent d’abord', async () => {
    const { payload } = await call(harness, 'list_trigger_events', { trigger_id: 'trg_chain' });
    expect(payload.trigger).toMatchObject({ id: 'trg_chain', type: 'run_completed' });
    expect(payload.events.map((event: { status: string }) => event.status)).toEqual(['fired', 'failed']);
    expect(payload.events[0]).toMatchObject({ run_id: 'wfr_0001' });
  });

  it('delete_trigger (destructif) supprime le déclencheur et notifie', async () => {
    const { payload, isError } = await call(destructive, 'delete_trigger', { trigger_id: 'trg_hook' });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ deleted: true, name: 'relance externe', notified: true });
    expect(fakeOrchestration.triggers().map((trigger) => trigger.id)).not.toContain('trg_hook');
    const missing = await call(destructive, 'delete_trigger', { trigger_id: 'trg_hook' });
    expect(missing.payload.kind).toBe('not_found');
  });

  it('garde de projet : un agent limité à prj_meteo ne lit ni ne crée rien dans prj_conso', async () => {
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
      ['cancel_backfill', { kind: 'job', target_id: 'job_8f2c', backfill_id: 'bkf_aout' }],
    ] as const) {
      const { payload } = await restricted.call(name, args);
      expect(payload.kind, name).toBe('out_of_scope');
    }
    expect(fakeOrchestration.triggers().map((trigger) => trigger.id)).toContain('trg_chain');
    expect(fakeOrchestration.backfills()[0]?.status).toBe('running');
    await restricted.close();
  });

  it('le filet : un RevealedSecret n’est honoré que sur option, et seule l’enveloppe passe', () => {
    const payload = {
      trigger: { secret: 'brut' },
      webhook: { secret: new RevealedSecret('montre', 'test') },
    };
    expect(redactSecrets(payload)).toEqual({ trigger: { secret: REDACTED }, webhook: { secret: REDACTED } });
    expect(redactSecrets(payload, 0, { allowReveal: true })).toEqual({
      trigger: { secret: REDACTED },
      webhook: { secret: 'montre' },
    });
  });
});

/** Une session limitée à un projet (GRAAL_MCP_PROJECT_ID), comme l'Application de la démo. */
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

describe('connexions de données (lot L07)', () => {
  it('list_connections : les connexions du projet, réduites aux champs du contrat, sans aucune valeur secrète', async () => {
    const { payload, isError } = await call(harness, 'list_connections', { project_id: FAKE_PROJECT });
    expect(isError).toBe(false);
    expect(payload).toMatchObject({ project_id: FAKE_PROJECT, total: 2 });
    expect(payload.connections[0]).toEqual({
      id: 'cnx_pg',
      name: 'pg-ventes',
      description: 'Base des ventes (lecture).',
      type: 'postgresql',
      project_id: FAKE_PROJECT,
      host: 'pg.ventes.internal',
      port: 5432,
      database: 'ventes',
      schema: 'public',
      username: 'lecteur',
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

  it('list_connections : une seule par connection_id ; inconnue → not_found avec le code du contrat et un hint', async () => {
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
      connection_id: 'cnx_absente',
    });
    expect(missing.isError).toBe(true);
    expect(missing.payload).toMatchObject({ kind: 'not_found', status: 404, code: 'CONNECTION_NOT_FOUND' });
    expect(missing.payload.hint).toContain('list_connections');
  });

  it('list_connections sans projet : refusé avant le réseau ; un agent limité prend son projet, et pas un autre', async () => {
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

  it('test_connection rend ok, latence, serveur (et l’empreinte SFTP), la notification, rien d’autre', async () => {
    const pg = await call(harness, 'test_connection', { project_id: FAKE_PROJECT, connection_id: 'cnx_pg' });
    expect(pg.payload).toEqual({
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_pg',
      ok: true,
      latency_ms: 12,
      message: 'Connected',
      server: 'PostgreSQL 16.4',
      // Une écriture (2026-11-26) : elle notifie, comme toute écriture.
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
      connection_id: 'cnx_absente',
    });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'CONNECTION_NOT_FOUND' });
  });

  it('test_connection est une écriture qui le dit : readOnlyHint false, « starts a test run », infrastructure_id transmis', async () => {
    // Le test d'une connexion kerbérisée (ADR 0114 K4) ou http en run (ADR 0071) LANCE UN RUN : quota, pod, 10 à 60 s.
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
    // Notifiée comme toute écriture.
    expect(fake.notifications().some((n) => JSON.stringify(n).includes('test_connection'))).toBe(true);
  });

  it('inspect_connection : la base, puis un objet (colonnes et lignes bornées), sans les propriétés du pilote', async () => {
    const base = await call(harness, 'inspect_connection', {
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_pg',
    });
    expect(base.payload.objects).toEqual([
      { name: 'public.commandes', kind: 'table' },
      { name: 'public.v_commandes_2026', kind: 'view' },
    ]);
    const table = await call(harness, 'inspect_connection', {
      project_id: FAKE_PROJECT,
      connection_id: 'cnx_pg',
      object: 'public.commandes',
      limit: 2,
    });
    expect(table.payload).toMatchObject({ object: 'public.commandes', format: 'table', truncated: true });
    expect(table.payload.columns).toEqual([
      { name: 'region', type: 'text', nullable: false },
      { name: 'montant', type: 'numeric', nullable: true },
    ]);
    expect(table.payload.rows).toHaveLength(2);
    expect(fakeData.inspections().at(-1)).toEqual({ object: 'public.commandes', limit: 2 });
    const text = JSON.stringify([base.payload, table.payload]);
    expect(text).not.toContain(PLANTED_SECRETS.inspectionPassword);
    expect(text).not.toContain('driver_properties');
  });

  it.each<[Record<string, unknown>, string]>([
    [{ limit: 0 }, 'limit hors bornes'],
    [{ limit: 101 }, 'limit hors bornes'],
    [{ object: '../../etc/passwd' }, 'objet avec ..'],
    [{ connection_id: 'cnx/../x' }, 'identifiant qui change le chemin'],
  ])('inspect_connection refuse avant le réseau : %o (%s)', async (override) => {
    const result = await harness.client.callTool({
      name: 'inspect_connection',
      arguments: { project_id: FAKE_PROJECT, connection_id: 'cnx_pg', ...override },
    });
    expect(result.isError).toBe(true);
    expect(fakeData.inspections()).toHaveLength(0);
  });

  it('create_connection déclare la connexion avec un secret_id, notifie, et ne rend que les champs du contrat', async () => {
    const { payload, isError } = await call(harness, 'create_connection', {
      project_id: FAKE_PROJECT,
      name: 'mysql-crm',
      type: 'mysql',
      host: 'mysql.crm.internal',
      database: 'crm',
      username: 'lecteur',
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
    // Le corps envoyé : les champs fournis, ni projet (il est dans le chemin) ni propriétaire.
    expect(fakeData.createdBodies().at(-1)).toEqual({
      name: 'mysql-crm',
      type: 'mysql',
      host: 'mysql.crm.internal',
      database: 'crm',
      username: 'lecteur',
      secret_id: 'mysql-crm',
    });
  });

  it('create_connection avec kerberos_identity_id (ADR 0114, K2) : le corps la porte, la sortie aussi', async () => {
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
  ])('create_connection refuse avant le réseau kerberos_identity_id avec %o → %s', async (fields, named) => {
    const { payload, isError } = await call(harness, 'create_connection', {
      project_id: FAKE_PROJECT,
      name: 'mixed',
      kerberos_identity_id: 'kid_svc',
      ...fields,
    });
    expect(isError).toBe(true);
    expect(payload.message).toContain(named);
    expect(fakeData.createdBodies()).toHaveLength(0);
  });

  it('create_connection, kerberos_identity_id non servi : 501 nommé, rien de créé, voie dépréciée indiquée', async () => {
    fake.respond('createConnection', {
      status: 501,
      headers: { 'Content-Type': 'application/json' },
      body: {
        code: 'feature_disabled',
        message: "La fonction « kerberos.identities » n'est pas activée sur cette installation.",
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
  ])('create_connection REFUSE un champ %s (une valeur de secret) avant le réseau', async (_name, extra) => {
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
    'create_connection refuse avant le réseau un champ manquant ou de trop par type : %o → %s',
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
    [{ secret_id: 'Secret Avec Espaces' }],
  ])(
    'create_connection refuse en zod un type hors enum, une URL qui porte des identifiants, un port ou un secret_id hors forme : %o',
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

  it('create_connection : la garde de projet refuse un autre projet avant le réseau', async () => {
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

describe('catalogue, lignage et qualité (lot L07)', () => {
  it('search_catalog : recherche sur le nom de table et les champs, bornée par limit', async () => {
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

  it('list_lineage_datasets filtre par search ; get_lineage rend nœuds, arêtes, colonnes, URI masquées', async () => {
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
    expect(payload.columns[0]).toMatchObject({ from_field: 'montant', to_field: 'montant' });
    expect(JSON.stringify(payload)).not.toContain(PLANTED_SECRETS.lineagePassword);
    expect(payload.nodes[0].namespace).toBe('postgres://etl:[redacted]@pg.ventes.internal:5432');
  });

  it('get_lineage : un jeu inconnu → not_found LINEAGE_DATASET_NOT_FOUND, avec le hint ; depth hors bornes refusé avant le réseau', async () => {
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

  it('get_run_lineage rend les événements OpenLineage bruts, bornés, URI masquées ; run inconnu → not_found', async () => {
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

  it('get_run_report : étapes à issue normalisée, échecs d’abord, URI masquées ; sans rapport → available false', async () => {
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

  it('get_run_quality rend le statut et le rapport ; un run sans rapport → not_found avec un hint', async () => {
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

describe('aperçu d’une étape low-code (lot L07)', () => {
  it('preview_lowcode_step lance l’aperçu (202), notifie ; get_preview le suit jusqu’à complete', async () => {
    const { payload, isError } = await call(harness, 'preview_lowcode_step', {
      job_id: 'job_lc01',
      task: 'filtrer',
      limit: 2,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ status: 'running', notified: true });
    expect(payload.preview_id).toMatch(/^prv_/);
    expect(payload.run_id).toMatch(/^run_prv_/);
    // Sans infrastructure nommée ni GRAAL_MCP_INFRASTRUCTURE_ID, le backend prend celle du dernier run.
    expect(fakeData.previewBodies().at(-1)).toEqual({ task: 'filtrer', limit: 2 });
    expect(fake.notifications().at(-1)?.['vars']).toMatchObject({
      action: 'preview_lowcode_step',
      task: 'filtrer',
      actor: 'agent-mcp',
    });
    const done = await call(harness, 'get_preview', { job_id: 'job_lc01', preview_id: payload.preview_id });
    expect(done.payload.done).toBe(true);
    expect(done.payload.preview).toMatchObject({ status: 'complete', task_id: 'filtrer' });
    expect(done.payload.preview.result.rows).toHaveLength(2);
    expect(done.payload.preview.result.truncated).toBe(true);
  });

  it('preview_lowcode_step refuse avant le POST : une étape absente du DAG, un job qui n’est pas low-code, une limite hors bornes', async () => {
    const unknown = await call(harness, 'preview_lowcode_step', { job_id: 'job_lc01', task: 'inconnue' });
    expect(unknown.isError).toBe(true);
    expect(unknown.payload.message).toContain('lire, filtrer, ecrire');
    const spark = await call(harness, 'preview_lowcode_step', { job_id: 'job_8f2c', task: 'lire' });
    expect(spark.payload.kind).toBe('precondition_failed');
    const limit = await harness.client.callTool({
      name: 'preview_lowcode_step',
      arguments: { job_id: 'job_lc01', task: 'lire', limit: 501 },
    });
    expect(limit.isError).toBe(true);
    const task = await harness.client.callTool({
      name: 'preview_lowcode_step',
      arguments: { job_id: 'job_lc01', task: '../lire' },
    });
    expect(task.isError).toBe(true);
    expect(fakeData.previewBodies()).toHaveLength(0);
  });

  it('preview_lowcode_step : la garde de projet refuse un job d’un autre projet ; get_preview inconnu → not_found', async () => {
    const restricted = await restrictedTo('prj_meteo');
    const { payload } = await restricted.call('preview_lowcode_step', { job_id: 'job_lc01', task: 'lire' });
    expect(payload.kind).toBe('out_of_scope');
    expect(fakeData.previewBodies()).toHaveLength(0);
    await restricted.close();
    const missing = await call(harness, 'get_preview', { job_id: 'job_lc01', preview_id: 'prv_absent' });
    expect(missing.payload).toMatchObject({ kind: 'not_found', code: 'PREVIEW_NOT_FOUND' });
  });

  it('preview_lowcode_step passe l’infrastructure demandée au backend', async () => {
    await call(harness, 'preview_lowcode_step', {
      job_id: 'job_lc01',
      task: 'ecrire',
      infrastructure_id: 'inf_k3d',
    });
    expect(fakeData.previewBodies().at(-1)).toEqual({ task: 'ecrire', infrastructure_id: 'inf_k3d' });
  });
});

describe('alertes d’un job (chantier P2, 2026-10-19)', () => {
  it('set_job_notifications : webhook nouveau → id et secret rendus UNE fois ; le job gardé n’a pas de secret', async () => {
    const result = await harness.client.callTool({
      name: 'set_job_notifications',
      arguments: {
        job_id: 'job_1a7e',
        on_failure: [
          {
            type: 'webhook',
            url: 'https://hooks.example.com/graal?token=jeton-factice',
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
    // Une seule occurrence : la copie enveloppée, jamais le champ du job.
    expect(text.split(secret).length - 1).toBe(1);
    expect(payload.secret_notice).toMatch(/ONCE/u);
    expect(payload.signature.header).toContain('t=<unix seconds>,v1=');
    expect(text).not.toContain('jeton-factice');
    expect(payload.notifications.on_failure[0]).toMatchObject({ type: 'webhook', include_log_tail: true });
    expect(payload.notifications.on_failure[0].secret).toBeUndefined();
    const stored = fake.jobs().find((job) => job.id === 'job_1a7e')!;
    expect(JSON.stringify(stored.notifications)).not.toContain(secret);
    expect(stored.notifications?.['on_failure']?.[0]?.['id']).toBe(payload.new_webhooks[0].id);
    expect(JSON.stringify(fake.notifications())).not.toContain(secret);
  });

  it('un webhook désigné par son id garde secret et en-têtes ; un Event Hub en place est gardé ; un id inconnu vaut un nouveau', async () => {
    const stored = fake.jobs().find((job) => job.id === 'job_1a7e')!;
    stored.notifications = {
      on_failure: [
        {
          type: 'webhook',
          id: 'ntf_existant',
          url: 'https://old.example.com',
          headers: { Authorization: 'Bearer jeton-factice' },
        },
        { type: 'eventhub', connection_string: 'Endpoint=sb://x/;SharedAccessKey=cle-factice' },
      ],
    };
    const { payload, isError } = await call(harness, 'set_job_notifications', {
      job_id: 'job_1a7e',
      on_failure: [{ type: 'webhook', id: 'ntf_existant', url: 'https://new.example.com/hook' }],
      on_success: [{ type: 'webhook', id: 'ntf_d_un_autre_job', url: 'https://other.example.com' }],
    });
    expect(isError).toBe(false);
    const after = fake.jobs().find((job) => job.id === 'job_1a7e')!.notifications!;
    expect(after['on_failure']?.[0]).toMatchObject({
      id: 'ntf_existant',
      url: 'https://new.example.com/hook',
      headers: { Authorization: 'Bearer jeton-factice' },
    });
    expect(after['on_failure']?.[1]?.['type']).toBe('eventhub');
    expect(after['on_success']?.[0]?.['id']).not.toBe('ntf_d_un_autre_job');
    expect(payload.new_webhooks.map((item: { event: string }) => item.event)).toEqual(['on_success']);
    expect(JSON.stringify(payload)).not.toContain('jeton-factice');
    expect(JSON.stringify(payload)).not.toContain('cle-factice');
  });

  it('un webhook d’avant (sans id) renvoyé tel quel reste non signé : aucun secret invisible créé', async () => {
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

  it('refus avant le réseau : fin du journal hors échec ; type ai inconnu de l’outil', async () => {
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
      arguments: { job_id: 'job_1a7e', on_failure: [{ type: 'ai', key: 'cle-factice' }] },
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

  it('list_devices : nom, id, lieu, mode, présence, version, trusted — et rien de ce que le faux a planté', async () => {
    const { payload, isError } = await call(harness, 'list_devices');
    expect(isError).toBe(false);
    expect(payload).toMatchObject({ total: 2, page: 0, pages: 1 });
    expect(payload.devices).toEqual([
      {
        id: 'dev_metz01',
        name: 'poste-source-metz',
        location: 'Metz',
        country: 'FR',
        mode: 'agent',
        online: true,
        last_seen: '2026-10-19T08:59:30Z',
        agent_version: '0.1.0',
        trusted: false,
        labels: { site: 'metz', role: 'capteurs' },
      },
      {
        id: 'dev_nancy02',
        name: 'atelier-nancy',
        location: 'Nancy',
        country: 'FR',
        // Un device poussé par kubeconfig n'a pas de présence signée : `null`, pas `false`.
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
    // `kubeconfig` est aussi une VALEUR de `mode` : on cherche la clé, suivie de ses deux-points.
    for (const key of ['private_key', 'kubeconfig', 'properties', 'metadata', 'context', 'target'])
      expect(text).not.toContain(`"${key}":`);
  });

  it('list_devices passe page et size au contrat', async () => {
    const seen = await capturedQueries(async () => {
      await call(harness, 'list_devices', { page: 0, size: 1 });
    });
    expect(seen['/devices']).toEqual({ page: '0', size: '1' });
  });

  it('get_device : la fiche, sans clé, certificat, kubeconfig ni commande d’installation', async () => {
    const agent = await call(harness, 'get_device', { device_id: 'dev_metz01' });
    expect(agent.isError).toBe(false);
    expect(agent.payload.device).toEqual({
      id: 'dev_metz01',
      name: 'poste-source-metz',
      type: 'edge',
      description: 'Boîtier du poste source de Metz.',
      location: 'Metz',
      country: 'FR',
      mode: 'agent',
      online: true,
      last_seen: '2026-10-19T08:59:30Z',
      agent_version: '0.1.0',
      trusted: false,
      labels: { site: 'metz', role: 'capteurs' },
      allowed_instance_types: ['edge-small'],
      created: '2026-10-19T07:00:00Z',
      updated: '2026-10-19T07:00:00Z',
    });
    const pushed = await call(harness, 'get_device', { device_id: 'dev_nancy02' });
    expect(pushed.payload.device).toMatchObject({ mode: 'kubeconfig', target: { type: 'kubernetes' } });
    const text = JSON.stringify([agent.payload, pushed.payload]);
    for (const value of planted) expect(text).not.toContain(value);
  });

  it('get_device inconnu → not_found avec le code du contrat et un hint vers list_devices', async () => {
    const { payload, isError } = await call(harness, 'get_device', { device_id: 'dev_absent' });
    expect(isError).toBe(true);
    // Le filet ne masque PAS le `code` d'une erreur : seul un code d'enrôlement (XXXX-XXXX) l'est.
    expect(payload).toMatchObject({ kind: 'not_found', code: 'DEVICE_NOT_FOUND' });
    expect(payload.hint).toContain('list_devices');
  });

  it('get_device refuse un identifiant qui changerait le chemin, avant le réseau (schéma zod)', async () => {
    const seen = await capturedQueries(async () => {
      // Un refus du schéma rend un texte d'erreur du protocole (« MCP error … »), pas une charge JSON.
      const result = await harness.client.callTool({
        name: 'get_device',
        arguments: { device_id: '../jobs' },
      });
      expect(result.isError).toBe(true);
      expect(JSON.stringify(result.content)).toContain('device_id');
    });
    expect(Object.keys(seen)).toEqual([]);
  });

  it('run_job sur un device : device_id part SEUL (sans infrastructure), et les deux ensemble sont refusés avant le réseau', async () => {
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

  it('le filet masque les secrets d’un enrôlement (ADR 0085), pas le code d’une erreur', () => {
    const enrollment = {
      id: 'enr_1',
      code: 'K7QM-3XRT',
      install_command: 'curl … | sudo sh -s -- --code K7QM-3XRT',
      device_certificate: 'certificat',
      platform_public_key: 'clé publique',
      device: { private_key: 'clé', target: { kubeconfig: 'apiVersion: v1', 'client-key-data': 'abc' } },
    };
    expect(redactSecrets(enrollment)).toEqual({
      id: 'enr_1',
      code: REDACTED,
      install_command: REDACTED,
      device_certificate: REDACTED,
      platform_public_key: 'clé publique',
      device: { private_key: REDACTED, target: { kubeconfig: REDACTED, 'client-key-data': REDACTED } },
    });
    for (const code of ['DEVICE_NOT_FOUND', 'feature_disabled', 'ENROLLMENT_REFUSED', 'AB1O-2345']) {
      expect(redactSecrets({ code })).toEqual({ code });
    }
  });
});

describe('import Oozie (ADR 0105, H5)', () => {
  it('import_oozie : essai à blanc par défaut, rapport rendu ; appliquer sans type d’instance est refusé avant le réseau', async () => {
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

  it('import_oozie : un coordinateur appliqué part avec une infrastructure (un cron sans cible est refusé)', async () => {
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

describe('couverture', () => {
  it('chaque outil ajouté par l’ADR 0022 a été appelé par ce fichier', () => {
    // Les outils de l'ADR 0080 ont leurs propres fichiers (`tools-ia.test.ts`, `agents.test.ts`).
    // Ceux de la couche de gouvernance du catalogue aussi (`tools-catalog.test.ts`), et ceux de
    // l'écriture des workflows (`tools-workflows.test.ts`, ADR 0102).
    const added = TOOLS.map((tool) => tool.name).filter(
      (name) =>
        !(LIVE_TOOLS as readonly string[]).includes(name) &&
        !(IA_TOOLS as readonly string[]).includes(name) &&
        !CATALOG_TOOL_NAMES.includes(name) &&
        !WORKFLOW_TOOL_NAMES.includes(name) &&
        // ADR 0120 : les magasins gérés ont leur fichier (`tools-datastores.test.ts`).
        !DATASTORE_TOOL_NAMES.includes(name),
    );
    expect(added.filter((name) => !exercised.has(name))).toEqual([]);
  });
});

describe('lecteur ZIP', () => {
  it('refuse ce qui n’est pas une archive', () => {
    expect(() => readZip(new Uint8Array(40))).toThrow(/ZIP/);
  });
});
