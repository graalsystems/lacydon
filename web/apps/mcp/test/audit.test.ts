// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { fake } from '../src/testing/fake-api.ts';
import { FAKE_API_URL } from '../src/testing/msw.ts';
import { writeTools } from '../src/tools/index.ts';
import { connect, FAKE_PROJECT, msw, testConfig, type Harness } from './harness.ts';

/**
 * R2.4 — chaque outil d'ÉCRITURE laisse une ligne `principal_type = CLIENT` dans le journal
 * d'audit des actions de `graal-api` (`GET /audit/actions`).
 *
 * Le journal est écrit par le backend, pas par ce serveur : `AuditActionWebFilter` écrit une ligne
 * pour TOUTE requête `POST`, `PUT`, `PATCH` ou `DELETE` authentifiée, et classe l'appelant `USER`
 * si et seulement si `azp` = le client de la console (`graal-ui`), `CLIENT` sinon
 * (`TenantBasedReactiveAuthenticationManagerResolver#authenticationTypeOf`). Ce test prouve, côté
 * MCP, les deux conditions dont la ligne dépend : chaque outil d'écriture émet au moins une
 * requête d'écriture, et chacune porte un jeton MACHINE (`azp` ≠ `graal-ui`). Le pendant backend,
 * sur le vrai contexte (chaîne de sécurité, RBAC, table), est
 * `AuditActionContextTest#everyMcpWriteOperationLeavesAClientLine` ; la preuve de bout en bout sur
 * la pile locale est consignée dans le rapport du chantier.
 */
const AUDITED = new Set(['POST', 'PUT', 'PATCH', 'DELETE']);
const CONSOLE_CLIENT = 'graal-ui';

type Seen = { method: string; path: string; azp: string | undefined };
const seen: Seen[] = [];

function azpOf(authorization: string | null): string | undefined {
  const token = /^Bearer (.+)$/u.exec(authorization ?? '')?.[1];
  const payload = token?.split('.')[1];
  if (!payload) return undefined;
  return (JSON.parse(Buffer.from(payload, 'base64url').toString('utf8')) as { azp?: string }).azp;
}

let harness: Harness;

beforeAll(() => {
  msw.listen({ onUnhandledRequest: 'error' });
  msw.events.on('request:start', ({ request }) => {
    const url = new URL(request.url);
    // Seules les requêtes vers l'API comptent (pas l'obtention du jeton auprès de Keycloak).
    if (url.origin !== new URL(FAKE_API_URL).origin) return;
    seen.push({
      method: request.method,
      path: url.pathname,
      azp: azpOf(request.headers.get('authorization')),
    });
  });
});
afterEach(() => msw.resetHandlers());
afterAll(() => {
  msw.events.removeAllListeners();
  msw.close();
});

beforeEach(async () => {
  fake.reset();
  seen.length = 0;
  // Les six destructifs n'existent que sur option (ADR 0022) : le banc les ouvre pour les couvrir.
  harness = await connect(testConfig({ GRAAL_MCP_ALLOW_DESTRUCTIVE: '1' }));
});
afterEach(async () => {
  await harness.close();
});

/** Un appel valide par outil d'écriture — les mêmes arguments que `tools.test.ts`. */
const CALLS: Record<string, Record<string, unknown>> = {
  import_oozie: {
    project_id: FAKE_PROJECT,
    workflow_xml: '<workflow-app name="w"><start to="a"/></workflow-app>',
    instance_type: 'Standard_General_G4_v1',
    dry_run: false,
  },
  upload_code: { filename: 'agregat_grand_est.py', content: Buffer.from('print("ok")\n').toString('base64') },
  create_job: {
    project_id: FAKE_PROJECT,
    name: 'agregat-grand-est',
    type: 'python',
    module: 'agregat_grand_est.py',
    code_key: 'lib_test',
  },
  run_job: { job_id: 'job_1a7e' },
  schedule_job: { job_id: 'job_1a7e', cron_expression: '0 7 * * 1', timezone: 'Europe/Paris' },
  set_job_notifications: {
    job_id: 'job_1a7e',
    on_failure: [{ type: 'webhook', url: 'https://hooks.example.com/graal', include_log_tail: true }],
  },
  rerun_run: { job_id: 'job_1a7e', run_id: 'run_1a7e_3310' },
  run_workflow: { workflow_id: 'wf_daily' },
  upload_bucket_file: {
    bucket_id: 'bkt_conso',
    directory: '/raw',
    filename: 'echantillon.csv',
    content: Buffer.from('a;b\n1;2\n').toString('base64'),
  },
  set_table_description: {
    layer: 'gold',
    database: 'previsions',
    table: 'conso_temp_daily',
    description: 'Conso × température',
  },
  set_table_owner: {
    layer: 'bronze',
    database: 'eco2mix',
    table: 'temperature',
    owner: 'group:grp_meteo',
  },
  set_table_tags: { layer: 'bronze', database: 'eco2mix', table: 'temperature', add: ['officiel'] },
  set_column_classification: {
    layer: 'bronze',
    database: 'eco2mix',
    table: 'temperature',
    column: 'temperature_c',
    classification: 'internal',
  },
  certify_table: { layer: 'bronze', database: 'eco2mix', table: 'temperature', status: 'certified' },
  synchronize_catalog: {},
  create_workspace: { name: 'analyse', type: 'vscode' },
  start_workspace: { workspace_id: 'wks_jupyter' },
  stop_workspace: { workspace_id: 'wks_jupyter' },
  create_datastore: {
    project_id: FAKE_PROJECT,
    name: 'vecteurs-faq',
    engine: 'qdrant',
    infrastructure_id: 'inf_entrepots',
    instance_type: 'Standard_General_G4_v1',
    storage_class: 'csi-rbd-sc',
    replicas: 3,
    copies: 2,
  },
  scale_datastore: { datastore_id: 'ds_qdrant_docs', replicas: 4 },
  start_datastore: { datastore_id: 'ds_qdrant_docs' },
  stop_datastore: { datastore_id: 'ds_qdrant_docs' },
  comment_activity: { activity_id: 'act_0003', comment: 'Run relu par l’agent.' },
  follow_resource: { resource_type: 'project', resource_id: FAKE_PROJECT },
  create_endpoint: {
    project_id: FAKE_PROJECT,
    name: 'prevision-v4',
    model_id: 'prj_conso.prevision',
    model_version: '4',
  },
  scale_endpoint: { project_id: FAKE_PROJECT, endpoint_id: 'ept_prevision', replicas: 2 },
  schedule_workflow: { workflow_id: 'wf_daily', cron_expression: '0 4 * * *', catch_up: 'last' },
  create_backfill: {
    kind: 'job',
    target_id: 'job_8f2c',
    start: '2026-09-01T00:00:00Z',
    end: '2026-09-03T00:00:00Z',
  },
  create_trigger: {
    project_id: FAKE_PROJECT,
    name: 'relance signée',
    type: 'webhook',
    target_kind: 'job',
    target_id: 'job_8f2c',
  },
  create_connection: {
    project_id: FAKE_PROJECT,
    name: 's3-gold',
    type: 's3',
    bucket_id: 'bkt_conso',
  },
  preview_lowcode_step: { job_id: 'job_lc01', task: 'filtrer' },
  // 2026-11-26 : `test_connection` est une écriture (le test d'une connexion kerbérisée ou http en run lance un run).
  test_connection: { project_id: FAKE_PROJECT, connection_id: 'cnx_pg' },
  create_workflow: {
    project_id: FAKE_PROJECT,
    name: 'chaine-agent',
    tasks: [{ name: 'ingest', type: 'job', ref: 'job_1a7e' }],
  },
  update_workflow: {
    project_id: FAKE_PROJECT,
    name: 'conso-daily-pipeline',
    tasks: [{ name: 'ingest', type: 'job', ref: 'job_1a7e' }],
  },
  decide_workflow_step: { workflow_id: 'wf_daily', run_id: 'wfr_0002', task_name: 'publish', approved: true },
  cancel_run: { job_id: 'job_8f2c', run_id: 'run_8f2c_1284' },
  cancel_workflow_run: { workflow_id: 'wf_daily', run_id: 'wfr_0002' },
  delete_workspace: { workspace_id: 'wks_jupyter' },
  delete_bucket_file: { bucket_id: 'bkt_conso', paths: ['/README.md'] },
  create_session: { name: 'exploration', project_id: FAKE_PROJECT },
  run_session_cell: { session_id: 'ses_analyse', code: 'print(1)' },
  register_model_version: { project_id: FAKE_PROJECT, name: 'prevision', source: 'runs:/abc/model' },
  set_model_version_stage: { model_id: 'prj_conso.prevision', version_id: '1', stage: 'Staging' },
  delete_session: { session_id: 'ses_analyse' },
  cancel_backfill: { kind: 'job', target_id: 'job_8f2c', backfill_id: 'bkf_aout' },
  delete_trigger: { trigger_id: 'trg_hook' },
};

describe('journal d’audit des actions (R2.4)', () => {
  it('le banc couvre TOUS les outils d’écriture', () => {
    expect(Object.keys(CALLS).sort()).toEqual(writeTools.map((tool) => tool.name).sort());
  });

  it('chaque opération d’écriture déclarée par un outil est d’une méthode que le backend journalise', () => {
    for (const tool of writeTools) {
      const writes = tool.operations.filter((operation) => operation.method !== 'GET');
      expect(writes.length, `${tool.name} ne déclare aucune écriture`).toBeGreaterThan(0);
      for (const operation of writes) expect(AUDITED.has(operation.method)).toBe(true);
    }
  });

  it.each(Object.entries(CALLS))(
    '%s : au moins une requête d’écriture, toutes sous un jeton MACHINE (ligne principal_type=CLIENT)',
    async (name, args) => {
      const { isError, payload } = await harness.call(name, args);
      expect(isError, JSON.stringify(payload)).toBe(false);
      const writes = seen.filter((request) => AUDITED.has(request.method));
      expect(writes.length, `${name} n’a émis aucune écriture`).toBeGreaterThan(0);
      for (const request of writes) {
        expect(request.azp, `${request.method} ${request.path} sans jeton`).toBeDefined();
        expect(request.azp, `${request.method} ${request.path} serait journalisé USER`).not.toBe(
          CONSOLE_CLIENT,
        );
      }
    },
  );
});
