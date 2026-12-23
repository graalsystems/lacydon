// SPDX-License-Identifier: Apache-2.0
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { TokenProvider } from '../src/auth/token.ts';
import { loadConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';
import { IA_TOOLS } from './ai-tools.ts';

/**
 * **Live** suite of the ADR 0080 tools (`ai-tools.ts`) against the REAL `graal-api`
 * (`ai` context, gateway on the chart's `llm` component) and the REAL Keycloak.
 *
 * Skipped without `GRAAL_MCP_LIVE=1`: `pnpm -C web/apps/mcp test:live:ia`. It WRITES nothing on the
 * platform (no write tool is called; `describe_table` sends `apply: false`), but
 * it **consumes tokens** from the project budget (llm_chat, ask_documents, generate_pipeline,
 * describe_table, run_agent).
 *
 * Variables (in addition to those of `live.test.ts`: `GRAAL_API_URL`, `GRAAL_KEYCLOAK_URL`,
 * `GRAAL_MCP_TENANT`, `GRAAL_MCP_REALM`, `GRAAL_MCP_CLIENT_ID`, `GRAAL_MCP_CLIENT_SECRET`):
 * - `GRAAL_MCP_LIVE_PROJECT_ID` (**mandatory**): the billed project, where the Application has `/llm/use`;
 * - `GRAAL_MCP_LIVE_RAG_INDEX_ID`: a RAG index of the project WITH at least one document; failing that, the
 *   first index `list_rag_indexes` returns for that project (none → explicit failure);
 * - `GRAAL_MCP_LIVE_RAG_QUESTION`: the question asked of the index (default: generic);
 * - `GRAAL_MCP_LIVE_MODEL`: the model alias (default: the gateway's default model);
 * - `GRAAL_MCP_LIVE_ENDPOINT_ID`: a served model with samples; failing that, an unknown identifier
 *   must answer **404** (the route is served, not a 501);
 * - `GRAAL_MCP_LIVE_TABLE` = `layer/database/table`: the table to describe; failing that, the test is skipped
 *   (and says so).
 *
 * What this suite does NOT prove: the full human approval loop (202 → decision of a
 * re-authenticated approver in the console → `X-Graal-Approval` replay). It requires a human;
 * the automated counterpart is `AgentGovernanceContextTest` on the backend side and `tools-ai.test.ts` here.
 */
const LIVE = process.env['GRAAL_MCP_LIVE'] === '1';
const env = process.env;
const TENANT = env['GRAAL_MCP_TENANT'] ?? 'graal-admin';
const PROJECT = env['GRAAL_MCP_LIVE_PROJECT_ID'] ?? '';
const MODEL = env['GRAAL_MCP_LIVE_MODEL'];
const ENDPOINT = env['GRAAL_MCP_LIVE_ENDPOINT_ID'];
const TABLE = env['GRAAL_MCP_LIVE_TABLE'];
const QUESTION = env['GRAAL_MCP_LIVE_RAG_QUESTION'] ?? 'What are these documents about?';

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- tool payloads: free-form JSON, read in the assertions
type Payload = any;
type Result = { payload: Payload; isError: boolean };

let client: Client;
let closeAll: () => Promise<void>;
const greens = new Set<string>();

async function call(name: string, args: Record<string, unknown> = {}): Promise<Result> {
  const result = await client.callTool({ name, arguments: args });
  const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
  return { payload: text ? JSON.parse(text) : undefined, isError: result.isError === true };
}

/** A call that MUST succeed: any error (501 included) makes it fail, with enough to understand. */
function ok(tool: string, result: Result): Payload {
  if (result.isError) {
    const p = result.payload ?? {};
    throw new Error(
      `${tool}: HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''}: ${p.message ?? JSON.stringify(p)}`,
    );
  }
  if (result.payload?.status === 'pending_approval') {
    throw new Error(
      `${tool}: the agent’s policy requires an approval (${result.payload.approval_id}) — lift this rule for the rest.`,
    );
  }
  return result.payload;
}

const model = MODEL ? { model: MODEL } : {};

describe.skipIf(!LIVE)('AI tools against the REAL graal-api (ADR 0080)', () => {
  beforeAll(async () => {
    if (!PROJECT)
      throw new Error('GRAAL_MCP_LIVE_PROJECT_ID is required (project where the Application has /llm/use).');
    const config = loadConfig();
    const server = openSession(config, new TokenProvider(config), TENANT);
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    client = new Client({ name: 'suite-live-ia', version: '0.0.0' });
    await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
    closeAll = async () => {
      await client.close();
      await server.close();
    };
  });
  afterAll(async () => {
    await closeAll?.();
  });

  it('list_llm_models: at least one chat model', async () => {
    const payload = ok('list_llm_models', await call('list_llm_models', { project_id: PROJECT }));
    expect(payload.models.some((m: { capability?: string }) => m.capability === 'chat')).toBe(true);
    greens.add('list_llm_models');
  });

  it('llm_chat: a non-empty answer, usage, and the masking counted', async () => {
    const payload = ok(
      'llm_chat',
      await call('llm_chat', {
        project_id: PROJECT,
        prompt: 'Answer in one word: what is the capital of France? Contact: test.live@example.fr',
        max_tokens: 32,
        temperature: 0,
        ...model,
      }),
    );
    expect(payload.text.trim().length).toBeGreaterThan(0);
    expect(payload.usage?.total_tokens).toBeGreaterThan(0);
    expect(payload.pii_masked).toBeGreaterThanOrEqual(1);
    greens.add('llm_chat');
  });

  let indexId = env['GRAAL_MCP_LIVE_RAG_INDEX_ID'];

  it('list_rag_indexes: the indexes of the project', async () => {
    const payload = ok('list_rag_indexes', await call('list_rag_indexes', { project_id: PROJECT }));
    indexId ??= payload.indexes[0]?.id;
    if (!indexId)
      throw new Error(
        'No RAG index in the project: create one (POST /rag/indexes + a document) or set GRAAL_MCP_LIVE_RAG_INDEX_ID.',
      );
    greens.add('list_rag_indexes');
  });

  it('search_documents: at least one chunk', async () => {
    const payload = ok(
      'search_documents',
      await call('search_documents', { index_id: indexId, query: QUESTION, top_k: 3 }),
    );
    expect(payload.total).toBeGreaterThan(0);
    greens.add('search_documents');
  });

  it('ask_documents: an answer and numbered sources', async () => {
    const payload = ok(
      'ask_documents',
      await call('ask_documents', { index_id: indexId, question: QUESTION, ...model }),
    );
    expect(payload.answer.trim().length).toBeGreaterThan(0);
    expect(payload.sources.length).toBeGreaterThan(0);
    greens.add('ask_documents');
  });

  it('generate_pipeline: a DAG and an engine status', async () => {
    const payload = ok(
      'generate_pipeline',
      await call('generate_pipeline', {
        project_id: PROJECT,
        description:
          'Read the CSV file s3://raw/eco2mix.csv, keep the rows where region is Grand Est, write as parquet to s3://gold/grand-est.parquet',
        ...model,
      }),
    );
    expect(['valid', 'invalid', 'unverified']).toContain(payload.status);
    // A small model can return unreadable JSON twice in a row: `invalid` without a DAG is then the
    // HONEST answer, with the reason (measured on 11/10 with Qwen2.5-0.5B: one try in two). Otherwise, a DAG.
    if (payload.status === 'invalid') {
      expect(String(payload.error ?? '').length, JSON.stringify(payload)).toBeGreaterThan(0);
      expect(payload.attempts).toBe(2);
    } else {
      expect(payload.dag).toBeTruthy();
    }
    greens.add('generate_pipeline');
  }, 180_000); // CPU model then verification by the low-code engine: up to two round trips

  it.skipIf(!TABLE)('describe_table: a PROPOSED description (status generated)', async () => {
    const [layer, database, table] = (TABLE ?? '').split('/');
    const payload = ok(
      'describe_table',
      await call('describe_table', {
        project_id: PROJECT,
        layer_id: layer,
        database_id: database,
        table,
        ...model,
      }),
    );
    expect(payload.status).toBe('generated');
    expect(payload.description.trim().length).toBeGreaterThan(0);
    greens.add('describe_table');
  });

  it('get_drift: a report, or 404 for an unknown served model (route served, not 501)', async () => {
    if (ENDPOINT) {
      const payload = ok('get_drift', await call('get_drift', { endpoint_id: ENDPOINT }));
      expect(['stable', 'warning', 'drift', 'insufficient_data']).toContain(payload.status);
    } else {
      const { isError, payload } = await call('get_drift', { endpoint_id: 'ep-unknown-live-suite' });
      expect(isError).toBe(true);
      expect(payload.status, JSON.stringify(payload)).toBe(404);
    }
    greens.add('get_drift');
  });

  it('list_agents and list_agent_activity: served (list, or explicit RBAC refusal for an agent without /agent/read)', async () => {
    // Reading governance requires /agent/read or /agent/admin on the tenant: an agent does not carry them
    // by default (Tenant Administrator only). A 403 that NAMES this permission proves the route and the check;
    // a 501 or a 404 would stay red.
    for (const [tool, field, args] of [
      ['list_agents', 'agents', {}],
      ['list_agent_activity', 'events', { limit: 10 }],
    ] as const) {
      const result = await call(tool, args);
      if (result.isError) {
        expect(result.payload.status, JSON.stringify(result.payload)).toBe(403);
        expect(JSON.stringify(result.payload)).toContain('/agent/read');
      } else {
        expect(Array.isArray(ok(tool, result)[field])).toBe(true);
      }
      greens.add(tool);
    }
  });

  it('get_approval_status: an unknown approval → explicit 404', async () => {
    const { isError, payload } = await call('get_approval_status', {
      approval_id: 'apr-unknown-live-suite',
    });
    expect(isError).toBe(true);
    expect(payload).toMatchObject({ status: 404 });
    greens.add('get_approval_status');
  });

  it('run_agent data-engineer: the loop runs on the gateway, without a model error', async () => {
    const payload = ok(
      'run_agent',
      await call('run_agent', {
        agent: 'data-engineer',
        project_id: PROJECT,
        input:
          'A pipeline that reads s3://raw/eco2mix.csv, keeps the Grand Est region and writes as parquet.',
        max_steps: 4,
        ...model,
      }),
    );
    expect(payload.llm.kind).toBe('gateway');
    expect(payload.status, JSON.stringify(payload.error ?? {})).not.toBe('llm_error');
    expect(payload.status).not.toBe('pending_approval');
    greens.add('run_agent');
  }, 180_000);

  it('summary: every tool of ADR 0080 has a green test (describe_table only if GRAAL_MCP_LIVE_TABLE)', () => {
    const expected = IA_TOOLS.filter((name) => name !== 'describe_table' || TABLE);
    expect(expected.filter((name) => !greens.has(name))).toEqual([]);
  });
});
