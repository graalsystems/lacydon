// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { fake } from '../src/testing/fake-api.ts';
import { fakeAi, PLANTED_AI_SECRET } from '../src/testing/fake-ai.ts';
import { FAKE_API_URL } from '../src/testing/msw.ts';
import { TOOLS } from '../src/tools/index.ts';
import { IA_TOOLS } from './ia-tools.ts';
import { connect, FAKE_PROJECT, msw, testConfig, type Harness } from './harness.ts';

/**
 * Les outils de l'ADR 0080 §7 et la gouvernance des agents vue du MCP, par un vrai client MCP contre
 * le faux `graal-api` (`fake-ai.ts`). `run_agent` est éprouvé à part (`agents.test.ts`).
 *
 * ⚠️ Rien ici n'a été éprouvé contre le vrai backend : c'est le rôle de `live-ia.test.ts`.
 */

let harness: Harness;
const exercised = new Set<string>();
type Seen = { method: string; path: string; approval: string | null; project: string | null };
const seen: Seen[] = [];

async function call(name: string, args: Record<string, unknown> = {}, session: Harness = harness) {
  exercised.add(name);
  return session.call(name, args);
}

beforeAll(() => {
  msw.listen({ onUnhandledRequest: 'error' });
  msw.events.on('request:start', ({ request }) => {
    const url = new URL(request.url);
    if (url.origin !== new URL(FAKE_API_URL).origin) return;
    seen.push({
      method: request.method,
      path: url.pathname,
      approval: request.headers.get('x-graal-approval'),
      project: request.headers.get('x-graal-project'),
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
  harness = await connect();
});
afterEach(async () => {
  await harness.close();
});

describe('passerelle LLM', () => {
  it('llm_chat : texte, modèle, usage et pii_masked ; le projet part en X-Graal-Project', async () => {
    const { isError, payload } = await call('llm_chat', {
      project_id: FAKE_PROJECT,
      prompt: 'Résume ce ticket de camille.martin@example.fr',
      max_tokens: 64,
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({ project_id: FAKE_PROJECT, model: 'qwen2.5-0.5b', pii_masked: 1 });
    expect(payload.text).toContain('Réponse du faux modèle');
    expect(payload.usage.total_tokens).toBeGreaterThan(0);
    expect(fakeAi.llmRequests()[0]).toMatchObject({
      project: FAKE_PROJECT,
      body: { max_tokens: 64, messages: [{ role: 'user' }] },
    });
  });

  it('llm_chat : prompt XOR messages, refusé avant le réseau', async () => {
    const both = await call('llm_chat', {
      project_id: FAKE_PROJECT,
      prompt: 'a',
      messages: [{ role: 'user', content: 'b' }],
    });
    expect(both.isError).toBe(true);
    const none = await call('llm_chat', { project_id: FAKE_PROJECT });
    expect(none.isError).toBe(true);
    expect(fakeAi.llmRequests()).toHaveLength(0);
  });

  it('llm_chat : un budget épuisé est le kind llm_quota_exceeded (format OpenAI lu), pas une panne', async () => {
    fakeAi.exhaustQuota();
    const { isError, payload } = await call('llm_chat', { project_id: FAKE_PROJECT, prompt: 'bonjour' });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({
      kind: 'llm_quota_exceeded',
      status: 429,
      code: 'llm_quota_exceeded',
      retry_after_seconds: 3600,
    });
    expect(payload.message).toContain('budget');
  });

  it('llm_chat : un projet hors du garde-fou client est refusé avant le réseau', async () => {
    const limited = await connect(
      testConfig({
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: 'energie-demo',
            realm: 'energie-demo',
            clientId: 'agent-mcp',
            clientSecret: 'secret-de-test-non-reel',
            projectId: FAKE_PROJECT,
          },
        ]),
      }),
    );
    const { payload } = await call('llm_chat', { project_id: 'prj_meteo', prompt: 'x' }, limited);
    expect(payload.kind).toBe('out_of_scope');
    expect(fakeAi.llmRequests()).toHaveLength(0);
    await limited.close();
  });

  it('list_llm_models : alias et capacité, aucune clé de fournisseur en sortie', async () => {
    const { isError, payload } = await call('list_llm_models', { project_id: FAKE_PROJECT });
    expect(isError).toBe(false);
    expect(payload.models).toEqual([
      expect.objectContaining({ id: 'qwen2.5-0.5b', capability: 'chat' }),
      expect.objectContaining({ id: 'nomic-embed-text', capability: 'embedding' }),
    ]);
    expect(JSON.stringify(payload)).not.toContain(PLANTED_AI_SECRET);
    expect(seen.find((request) => request.path === '/llm/v1/models')?.project).toBe(FAKE_PROJECT);
  });
});

describe('RAG', () => {
  it('list_rag_indexes : filtrés par projet', async () => {
    const { payload } = await call('list_rag_indexes', { project_id: FAKE_PROJECT });
    expect(payload.total).toBe(1);
    expect(payload.indexes[0]).toMatchObject({ id: 'rag_runbooks', backend: 'portable', chunk_count: 3 });
    const all = await call('list_rag_indexes');
    expect(all.payload.total).toBe(2);
  });

  it('search_documents : morceaux numérotés, le plus proche d’abord', async () => {
    const { payload } = await call('search_documents', {
      index_id: 'rag_runbooks',
      query: 'run échoue OutOfMemoryError mémoire',
      top_k: 2,
    });
    expect(payload.total).toBe(2);
    expect(payload.hits[0]).toMatchObject({ n: 1, document_id: 'doc_oom', source: 'runbooks/oom.md' });
    expect(payload.hits[0].content).toContain('OutOfMemoryError');
    const missing = await call('search_documents', { index_id: 'rag_absent', query: 'x' });
    expect(missing.payload.kind).toBe('not_found');
  });

  it('ask_documents : réponse, sources numérotées et cited', async () => {
    const { payload } = await call('ask_documents', {
      index_id: 'rag_runbooks',
      question: 'Que faire quand un run Spark manque de mémoire ?',
    });
    expect(payload.answer).toContain('[1]');
    expect(payload.cited).toEqual([1]);
    expect(payload.sourced).toBe(true);
    expect(payload.sources[0]).toMatchObject({ n: 1, title: 'Run en échec : mémoire' });
  });
});

describe('assistants et dérive', () => {
  it('generate_pipeline : DAG vérifié par le moteur, et le geste suivant nommé', async () => {
    const { payload } = await call('generate_pipeline', {
      project_id: FAKE_PROJECT,
      description: 'Lire eco2mix.csv, garder le Grand Est, écrire en parquet',
      language: 'pandas',
    });
    expect(payload).toMatchObject({ status: 'valid', attempts: 1 });
    expect(payload.dag.tasks).toHaveLength(3);
    expect(payload.next_step).toContain('create_job');
    const invalid = await call('generate_pipeline', {
      project_id: FAKE_PROJECT,
      description: 'un pipeline impossible',
    });
    expect(invalid.payload).toMatchObject({ status: 'invalid', error: 'column region does not exist' });
  });

  it('describe_table : PROPOSE seulement (apply: false envoyé), status generated', async () => {
    const { payload } = await call('describe_table', {
      project_id: FAKE_PROJECT,
      layer_id: 'gold',
      database_id: 'previsions',
      table: 'conso_temp_daily',
      sample_rows: 20,
    });
    expect(payload).toMatchObject({ status: 'generated', table: 'conso_temp_daily', sample_rows: 50 });
    expect(payload.next_step).toContain('set_table_description');
    expect(fakeAi.describeRequests()[0]).toMatchObject({ apply: false, sample_rows: 20, layer_id: 'gold' });
  });

  it('get_drift : statut, entrées en dérive, fenêtres transmises ; endpoint inconnu → not_found', async () => {
    const { payload } = await call('get_drift', {
      endpoint_id: 'ep_conso',
      current_from: '2026-10-09T09:00:00Z',
      bins: 12,
    });
    expect(payload).toMatchObject({ endpoint_id: 'ep_conso', status: 'warning', current: { count: 180 } });
    expect(payload.drifting).toEqual(['temperature', 'prediction']);
    expect(payload.features).toHaveLength(3);
    expect(fakeAi.driftQueries()[0]).toEqual({ current_from: '2026-10-09T09:00:00Z', bins: '12' });
    const missing = await call('get_drift', { endpoint_id: 'ep_absent' });
    expect(missing.payload.kind).toBe('not_found');
  });
});

describe('gouvernance : lectures', () => {
  it('list_agents : politique projetée, activité de l’heure', async () => {
    const { payload } = await call('list_agents');
    expect(payload.total).toBe(2);
    expect(payload.agents[0]).toMatchObject({
      principal_id: 'agent-mcp',
      governed: true,
      policy: { approval_operations: ['createJobForProject'], allowed_projects: [FAKE_PROJECT] },
    });
    // Les garde-fous de calcul de la politique : ce que l'agent peut lancer, lisible par lui avant de se heurter à un refus.
    expect(payload.agents[0].policy.compute_limits).toMatchObject({
      allowed_instance_types: ['Standard_Development_*'],
      max_run_duration_seconds: 3600,
      max_concurrent_runs: 2,
      max_run_cost: 5,
    });
    expect(payload.agents[0].policy.created_by).toBeUndefined();
    expect(payload.agents[1].policy).toBeNull();
  });

  it('list_agent_activity : filtre par agent et plafond transmis', async () => {
    const { payload } = await call('list_agent_activity', { principal_id: 'agent-mcp', limit: 5 });
    expect(payload.total).toBe(2);
    expect(payload.events.map((event: { outcome: string }) => event.outcome)).toEqual([
      'approval_required',
      'denied',
    ]);
  });
});

describe('gouvernance : validation humaine et rejeu', () => {
  const CREATE = {
    project_id: FAKE_PROJECT,
    name: 'agregat-grand-est',
    type: 'bash',
    lines: ['echo ok'],
  };

  it('202 approval_required → résultat pending_approval (pas une erreur), rien d’exécuté ni notifié', async () => {
    fakeAi.requireApproval('POST', /^\/projects\/[^/]+\/jobs$/, 'createJobForProject');
    const jobsBefore = fake.jobs().length;
    const { isError, payload } = await call('create_job', CREATE);
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({
      status: 'pending_approval',
      pending_approval: true,
      tool: 'create_job',
      replay_header: 'X-Graal-Approval',
      operation: `POST /projects/${FAKE_PROJECT}/jobs`,
    });
    expect(payload.approval_id).toMatch(/^apr_/);
    expect(payload.next_steps).toContain('get_approval_status');
    expect(fake.jobs()).toHaveLength(jobsBefore);
    expect(fake.notifications()).toHaveLength(0);
  });

  it('rejeu : en attente → approval_pending ; validé → passe UNE fois, en-tête sur l’écriture seule ; puis approval_invalid', async () => {
    fakeAi.requireApproval('POST', /^\/projects\/[^/]+\/jobs$/, 'createJobForProject');
    const first = await call('create_job', CREATE);
    const approvalId = first.payload.approval_id as string;

    const status = await call('get_approval_status', { approval_id: approvalId });
    expect(status.payload).toMatchObject({
      id: approvalId,
      status: 'pending',
      operation_id: 'createJobForProject',
    });
    expect(status.payload.body).toBeUndefined();
    expect(status.payload.next_step).toContain('do not replay');

    const early = await call('create_job', { ...CREATE, approval_id: approvalId });
    expect(early.isError).toBe(true);
    expect(early.payload).toMatchObject({ kind: 'approval_pending', status: 409, code: 'APPROVAL_PENDING' });

    fakeAi.approve(approvalId);
    const approved = await call('get_approval_status', { approval_id: approvalId });
    expect(approved.payload.next_step).toContain('EXACTLY the same arguments');

    const other = await call('create_job', { ...CREATE, name: 'un-autre-nom', approval_id: approvalId });
    expect(other.payload).toMatchObject({ kind: 'approval_invalid', code: 'APPROVAL_MISMATCH' });

    seen.length = 0;
    const replay = await call('create_job', { ...CREATE, approval_id: approvalId });
    expect(replay.isError, JSON.stringify(replay.payload)).toBe(false);
    expect(replay.payload.job_id ?? replay.payload.id).toBeDefined();
    expect(fakeAi.replays()).toEqual([`POST /projects/${FAKE_PROJECT}/jobs`]);
    // L'en-tête part sur la requête d'écriture, jamais sur les lectures préalables ni la notification.
    const carrying = seen.filter((request) => request.approval);
    expect(carrying).toEqual([
      { method: 'POST', path: `/projects/${FAKE_PROJECT}/jobs`, approval: approvalId, project: null },
    ]);
    expect(seen.some((request) => request.path === '/notifications')).toBe(true);
    expect(fake.notifications().length).toBeGreaterThan(0);

    const again = await call('create_job', { ...CREATE, approval_id: approvalId });
    expect(again.payload).toMatchObject({ kind: 'approval_invalid', code: 'APPROVAL_ALREADY_USED' });
  });

  it('rejetée par un humain : approval_rejected, ne pas rejouer', async () => {
    fakeAi.requireApproval('POST', /^\/jobs\/[^/]+\/runs$/, 'createRunForJob');
    const first = await call('run_job', { job_id: 'job_1a7e' });
    expect(first.payload.status).toBe('pending_approval');
    fakeAi.reject(first.payload.approval_id, 'pas en production');
    const replay = await call('run_job', { job_id: 'job_1a7e', approval_id: first.payload.approval_id });
    expect(replay.payload).toMatchObject({ kind: 'approval_rejected', code: 'APPROVAL_REJECTED' });
    expect(replay.payload.hint).toContain('ne pas la rejouer');
  });

  it('le dépôt multipart (upload_code) rend aussi pending_approval', async () => {
    fakeAi.requireApproval('POST', /^\/libraries$/, 'uploadLibrary');
    const { isError, payload } = await call('upload_code', {
      filename: 'agregat.py',
      content: Buffer.from('print("ok")\n').toString('base64'),
    });
    expect(isError).toBe(false);
    expect(payload).toMatchObject({
      status: 'pending_approval',
      tool: 'upload_code',
      operation: 'POST /libraries',
    });
    expect(fake.libraries().some((library) => library['filename'] === 'agregat.py')).toBe(false);
  });

  it('une lecture soumise à validation rend pending_approval, sans rejeu proposé', async () => {
    fakeAi.requireApproval('GET', /^\/agents$/, 'findAgents');
    const { isError, payload } = await call('list_agents');
    expect(isError).toBe(false);
    expect(payload.status).toBe('pending_approval');
    expect(payload.next_steps).toContain('ne sait pas la rejouer');
  });
});

describe('gouvernance : refus nommés', () => {
  it.each([
    [403, 'AGENT_REVOKED', 'agent_revoked', undefined],
    [403, 'AGENT_OPERATION_NOT_ALLOWED', 'agent_not_allowed', undefined],
    [403, 'AGENT_PROJECT_NOT_ALLOWED', 'agent_not_allowed', undefined],
    [403, 'AGENT_OUTSIDE_HOURS', 'agent_outside_hours', undefined],
    [429, 'AGENT_RATE_LIMITED', 'agent_rate_limited', 60],
    // Garde-fous de calcul de la politique, jugés au lancement d'un run.
    [403, 'AGENT_JOB_TYPE_NOT_ALLOWED', 'agent_compute_not_allowed', undefined],
    [403, 'AGENT_INSTANCE_TYPE_NOT_ALLOWED', 'agent_compute_not_allowed', undefined],
    [403, 'AGENT_RUN_DURATION_UNENFORCEABLE', 'agent_compute_not_allowed', undefined],
    [403, 'AGENT_RUN_COST_EXCEEDED', 'agent_cost_limit', undefined],
    [403, 'AGENT_RUN_COST_UNBOUNDED', 'agent_cost_limit', undefined],
    [403, 'AGENT_RUN_COST_UNKNOWN', 'agent_cost_limit', undefined],
    [429, 'AGENT_CONCURRENT_RUNS_EXCEEDED', 'agent_capacity_limit', 60],
    [429, 'AGENT_DAILY_COST_EXCEEDED', 'agent_capacity_limit', 3600],
  ] as const)('%i %s → kind %s', async (status, code, kind, retryAfter) => {
    fakeAi.deny({ status, code, message: `refus ${code}`, ...(retryAfter ? { retryAfter } : {}) });
    const { isError, payload } = await call('list_jobs');
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ kind, status, code, message: `refus ${code}` });
    if (retryAfter) expect(payload.retry_after_seconds).toBe(retryAfter);
    // Un 429 de gouvernance à 60 s n'est pas rejoué par le client (plafond 10 s).
    expect(seen.filter((request) => request.path === '/jobs')).toHaveLength(1);
  });
});

describe('couverture', () => {
  it('chaque outil de l’ADR 0080 sauf run_agent a été appelé par ce fichier', () => {
    expect(IA_TOOLS.filter((name) => name !== 'run_agent' && !exercised.has(name))).toEqual([]);
    for (const name of IA_TOOLS)
      expect(
        TOOLS.some((tool) => tool.name === name),
        name,
      ).toBe(true);
  });
});
