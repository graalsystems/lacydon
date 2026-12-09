// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { AGENTS, AGENT_NAMES } from '../src/agents/definitions.ts';
import { AgentCliUsageError, parseAgentArgs } from '../src/agents/cli.ts';
import { directTransport } from '../src/agents/llm.ts';
import { extractJson, functionOf, runAgent } from '../src/agents/runtime.ts';
import { TokenProvider } from '../src/auth/token.ts';
import { createToolContext } from '../src/server.ts';
import { fake } from '../src/testing/fake-api.ts';
import { fakeAi } from '../src/testing/fake-ai.ts';
import { TOOLS } from '../src/tools/index.ts';
import { connect, FAKE_PROJECT, msw, testConfig, type Harness } from './harness.ts';

/**
 * Les agents intégrés (ADR 0080 §6, F8.7) contre un faux modèle DÉTERMINISTE : le faux graal-api
 * rend des `tool_calls` scriptés puis une réponse finale (`fakeAi.scriptLlm`). On prouve que la
 * boucle appelle les outils (mêmes handlers, même client), s'arrête au plafond, refuse un outil hors
 * de la liste blanche, et remonte un 202 `pending_approval`.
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

function context() {
  const config = testConfig();
  const tenant = [...config.tenants.values()][0]!;
  return createToolContext({ config, tenant, tokens: new TokenProvider(config) });
}

const DIAGNOSTIC = JSON.stringify({
  probable_cause: 'La colonne eolien contient des valeurs ND.',
  evidence: ['WARN  colonne `eolien` : 3 valeurs `ND` converties en null'],
  proposed_action: 'Nettoyer la source puis relancer le run.',
  run_id: 'run_8f2c_1284',
  job_id: 'job_8f2c',
});

describe('définitions', () => {
  it('deux agents, des listes blanches de LECTURES qui existent au catalogue, sans run_agent', () => {
    expect([...AGENT_NAMES]).toEqual(['exploitation', 'data-engineer']);
    for (const agent of Object.values(AGENTS)) {
      for (const name of agent.tools) {
        const tool = TOOLS.find((item) => item.name === name);
        expect(tool, `${agent.name} → ${name}`).toBeDefined();
        expect(tool!.readOnly, `${agent.name} → ${name}`).toBe(true);
        expect(name).not.toBe('run_agent');
      }
    }
    expect(AGENTS['data-engineer'].tools).not.toContain('create_job');
  });

  it('les fonctions dérivent des schémas zod, sans project_id (posé par le runtime)', () => {
    const fn = functionOf(TOOLS.find((tool) => tool.name === 'get_run_logs')!);
    expect(fn.function.name).toBe('get_run_logs');
    expect(fn.function.parameters).toMatchObject({
      type: 'object',
      required: expect.arrayContaining(['job_id', 'run_id']),
    });
    const generate = functionOf(TOOLS.find((tool) => tool.name === 'generate_pipeline')!);
    expect(Object.keys(generate.function.parameters['properties'] as object)).not.toContain('project_id');
    expect(generate.function.parameters['$schema']).toBeUndefined();
  });

  it('extractJson tolère une clôture de code et de la prose autour', () => {
    expect(extractJson('Voici :\n```json\n{"a": {"b": 1}}\n```\nFin.')).toEqual({ a: { b: 1 } });
    expect(extractJson('pas de json')).toBeNull();
  });
});

describe('agent exploitation (via run_agent, en processus)', () => {
  it('appelle les outils demandés par le modèle, puis rend un diagnostic structuré', async () => {
    fakeAi.scriptLlm([
      { tool_calls: [{ name: 'get_run', arguments: { job_id: 'job_8f2c', run_id: 'run_8f2c_1284' } }] },
      {
        tool_calls: [
          { name: 'get_run_logs', arguments: { job_id: 'job_8f2c', run_id: 'run_8f2c_1284', limit: 50 } },
        ],
      },
      { content: `Diagnostic :\n${DIAGNOSTIC}` },
    ]);
    const { isError, payload } = await harness.call('run_agent', {
      agent: 'exploitation',
      project_id: FAKE_PROJECT,
      input: 'Pourquoi le dernier run de job_8f2c a-t-il échoué ?',
    });
    expect(isError, JSON.stringify(payload)).toBe(false);
    expect(payload).toMatchObject({
      agent: 'exploitation',
      project_id: FAKE_PROJECT,
      status: 'completed',
      steps: 3,
      llm: { kind: 'gateway' },
      result: {
        probable_cause: 'La colonne eolien contient des valeurs ND.',
        proposed_action: 'Nettoyer la source puis relancer le run.',
        run_id: 'run_8f2c_1284',
      },
      refused_tools: [],
    });
    expect(
      payload.tool_calls.map((call: { tool: string; outcome: string }) => [call.tool, call.outcome]),
    ).toEqual([
      ['get_run', 'ok'],
      ['get_run_logs', 'ok'],
    ]);
    expect(payload.usage.total_tokens).toBeGreaterThan(0);

    const requests = fakeAi.llmRequests();
    expect(requests).toHaveLength(3);
    // Le modèle passe par la passerelle, facturé au projet de l'agent, avec SA liste blanche seulement.
    for (const request of requests) expect(request.project).toBe(FAKE_PROJECT);
    const offered = (requests[0]!.body['tools'] as Array<{ function: { name: string } }>).map(
      (t) => t.function.name,
    );
    expect(offered.sort()).toEqual([...AGENTS.exploitation.tools].sort());
    // Le résultat réel de l'outil est rendu au modèle à l'étape suivante.
    const messages = requests[2]!.body['messages'] as Array<{ role: string; content: string }>;
    const toolMessages = messages.filter((message) => message.role === 'tool');
    expect(toolMessages).toHaveLength(2);
    expect(toolMessages[1]!.content).toContain('agrégation quotidienne');
  });

  it('s’arrête au plafond d’étapes (max_steps)', async () => {
    fakeAi.scriptLlm([{ tool_calls: [{ name: 'list_runs', arguments: { job_id: 'job_8f2c' } }] }], {
      repeatLast: true,
    });
    const { payload } = await harness.call('run_agent', {
      agent: 'exploitation',
      project_id: FAKE_PROJECT,
      input: 'boucle',
      max_steps: 3,
    });
    expect(payload).toMatchObject({ status: 'max_steps', steps: 3, max_steps: 3, result: null });
    expect(fakeAi.llmRequests()).toHaveLength(3);
    expect(payload.tool_calls).toHaveLength(3);
  });

  it('refuse un outil hors de sa liste blanche : rien n’est exécuté, le modèle en est informé', async () => {
    const jobsBefore = fake.jobs().length;
    fakeAi.scriptLlm([
      {
        tool_calls: [
          { name: 'create_job', arguments: { name: 'x', type: 'bash', lines: ['echo pwned'] } },
          { name: 'cancel_run', arguments: { job_id: 'job_8f2c', run_id: 'run_8f2c_1284' } },
        ],
      },
      { content: DIAGNOSTIC },
    ]);
    const { payload } = await harness.call('run_agent', {
      agent: 'exploitation',
      project_id: FAKE_PROJECT,
      input: 'crée un job',
    });
    expect(payload.status).toBe('completed');
    expect(payload.refused_tools).toEqual(['create_job', 'cancel_run']);
    expect(payload.tool_calls.every((call: { outcome: string }) => call.outcome === 'refused')).toBe(true);
    expect(fake.jobs()).toHaveLength(jobsBefore);
    expect(fake.notifications()).toHaveLength(0);
    const second = fakeAi.llmRequests()[1]!.body['messages'] as Array<{ role: string; content: string }>;
    expect(second.filter((message) => message.role === 'tool')[0]!.content).toContain('tool_not_allowed');
  });

  it('refuse un autre projet que celui du run, et des arguments invalides, sans appel réseau', async () => {
    fakeAi.scriptLlm([
      {
        tool_calls: [
          { name: 'list_runs', arguments: { project_id: 'prj_meteo' } },
          { name: 'get_run', arguments: { job_id: '../../secrets' } },
          { name: 'get_job', arguments: '{pas du json' },
        ],
      },
      { content: DIAGNOSTIC },
    ]);
    const { payload } = await harness.call('run_agent', {
      agent: 'exploitation',
      project_id: FAKE_PROJECT,
      input: 'regarde ailleurs',
    });
    expect(
      payload.tool_calls.map((call: { outcome: string; kind?: string }) => [call.outcome, call.kind]),
    ).toEqual([
      ['refused', 'out_of_scope'],
      ['invalid_arguments', undefined],
      ['invalid_arguments', undefined],
    ]);
  });
});

describe('agent data engineer', () => {
  it('rend le DAG vu par le MOTEUR (pas celui que recopie le modèle) et ne crée aucun job', async () => {
    const jobsBefore = fake.jobs().length;
    fakeAi.scriptLlm([
      { tool_calls: [{ name: 'list_catalog', arguments: {} }] },
      {
        tool_calls: [
          {
            name: 'generate_pipeline',
            arguments: { description: 'Lire eco2mix.csv, garder le Grand Est, écrire en parquet' },
          },
        ],
      },
      {
        content: JSON.stringify({
          explanation: 'Lecture du CSV brut, filtre sur la région, écriture parquet en gold.',
          tables_used: ['raw.eco2mix'],
          dag: { tasks: [] },
        }),
      },
    ]);
    const { payload } = await harness.call('run_agent', {
      agent: 'data-engineer',
      project_id: FAKE_PROJECT,
      input: 'Je veux la conso du Grand Est en parquet',
    });
    expect(payload.status).toBe('completed');
    expect(payload.result).toMatchObject({
      explanation: 'Lecture du CSV brut, filtre sur la région, écriture parquet en gold.',
      dag_status: 'valid',
      dag_source: 'generate_pipeline',
      model_dag_differs: true,
    });
    expect(payload.result.dag.tasks).toHaveLength(3);
    expect(payload.result.next_step).toContain('create_job');
    expect(fake.jobs()).toHaveLength(jobsBefore);
    // generate_pipeline a reçu le projet de l'agent, posé par le runtime.
    expect(payload.tool_calls[1].arguments.project_id).toBe(FAKE_PROJECT);
  });

  it('remonte un 202 de gouvernance : pending_approval, la boucle s’arrête', async () => {
    fakeAi.requireApproval('POST', /^\/graphs\/generate$/, 'generateGraph');
    fakeAi.scriptLlm([
      { tool_calls: [{ name: 'generate_pipeline', arguments: { description: 'un pipeline' } }] },
      { content: '{"explanation": "ne doit pas arriver"}' },
    ]);
    const { isError, payload } = await harness.call('run_agent', {
      agent: 'data-engineer',
      project_id: FAKE_PROJECT,
      input: 'un pipeline',
    });
    expect(isError).toBe(false);
    expect(payload.status).toBe('pending_approval');
    expect(payload.pending_approval).toMatchObject({
      status: 'pending_approval',
      tool: 'generate_pipeline',
      operation: 'POST /graphs/generate',
    });
    expect(payload.pending_approval.approval_id).toMatch(/^apr_/);
    expect(payload.tool_calls.at(-1)).toMatchObject({
      tool: 'generate_pipeline',
      outcome: 'pending_approval',
    });
    expect(fakeAi.llmRequests()).toHaveLength(1);
  });
});

describe('runtime : plafonds et erreurs du modèle', () => {
  it('budget de jetons cumulé atteint : token_limit', async () => {
    fakeAi.scriptLlm([{ tool_calls: [{ name: 'list_runs', arguments: {} }] }], { repeatLast: true });
    const result = await runAgent(context(), {
      agent: 'exploitation',
      projectId: FAKE_PROJECT,
      input: 'x',
      tools: TOOLS,
      maxTotalTokens: 10,
    });
    expect(result.status).toBe('token_limit');
    expect(result.steps).toBe(1);
  });

  it('budget du projet épuisé à la passerelle : llm_error nommé', async () => {
    fakeAi.exhaustQuota();
    const result = await runAgent(context(), {
      agent: 'exploitation',
      projectId: FAKE_PROJECT,
      input: 'x',
      tools: TOOLS,
    });
    expect(result.status).toBe('llm_error');
    expect(result.error).toMatchObject({ kind: 'llm_quota_exceeded' });
  });

  it('agent révoqué : la passerelle refuse dès le premier appel du modèle', async () => {
    fakeAi.deny({ status: 403, code: 'AGENT_REVOKED', message: 'revoked' });
    const result = await runAgent(context(), {
      agent: 'data-engineer',
      projectId: FAKE_PROJECT,
      input: 'x',
      tools: TOOLS,
    });
    expect(result).toMatchObject({ status: 'llm_error', error: { kind: 'agent_revoked' } });
  });

  it('le modèle choisi : argument, sinon GRAAL_AGENT_MODEL', async () => {
    fakeAi.scriptLlm([{ content: '{}' }, { content: '{}' }]);
    await runAgent(context(), {
      agent: 'exploitation',
      projectId: FAKE_PROJECT,
      input: 'x',
      tools: TOOLS,
      env: { GRAAL_AGENT_MODEL: 'qwen-env' },
    });
    await runAgent(context(), {
      agent: 'exploitation',
      projectId: FAKE_PROJECT,
      input: 'x',
      tools: TOOLS,
      model: 'qwen-arg',
      env: { GRAAL_AGENT_MODEL: 'qwen-env' },
    });
    expect(fakeAi.llmRequests().map((request) => request.body['model'])).toEqual(['qwen-env', 'qwen-arg']);
  });

  it('GRAAL_AGENT_LLM_URL hors de la boucle locale est refusée', () => {
    expect(() => directTransport('http://llm.exemple.fr/v1')).toThrow(/boucle locale/);
    expect(directTransport('http://127.0.0.1:11435/v1').target).toBe(
      'http://127.0.0.1:11435/v1/chat/completions',
    );
  });
});

describe('commande agent', () => {
  it('lit nom, projet, demande et options', () => {
    expect(
      parseAgentArgs([
        '--agent',
        'exploitation',
        '--project',
        'prj',
        '--input',
        'pourquoi ?',
        '--max-steps',
        '4',
      ]),
    ).toEqual({ agent: 'exploitation', projectId: 'prj', input: 'pourquoi ?', maxSteps: 4 });
    expect(() => parseAgentArgs(['--agent', 'inconnu'])).toThrow(AgentCliUsageError);
    expect(() => parseAgentArgs(['--agent', 'exploitation', '--project', 'p'])).toThrow(AgentCliUsageError);
    expect(() =>
      parseAgentArgs(['--agent', 'exploitation', '--project', 'p', '--input', 'x', '--max-steps', '0']),
    ).toThrow(AgentCliUsageError);
  });
});
