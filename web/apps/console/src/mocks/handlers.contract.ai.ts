// SPDX-License-Identifier: Apache-2.0
import { toAgentEvent, createSseParser, type SseMessage } from '@/features/ai/agents/agent-stream';
import {
  codeAssistDefaults,
  indexDefaults,
  keyDefaults,
  policyDefaults,
  toBudgetPayload,
  toCodeAssistPayload,
  toIndexPayload,
  toKeyPayload,
  toModelPayload,
  toPolicyPayload,
  toProviderPayload,
  toTableDocumentPayload,
  toTextDocumentPayload,
} from '@/features/ai/ai-forms';
import {
  MOCK_APPROVAL_CREATE_ID,
  MOCK_APPROVAL_ID,
  MOCK_DECIDED_APPROVAL_ID,
  MOCK_INDEX_ID,
  MOCK_KEY_ID,
  MOCK_POLICY_ID,
  PLATFORM_PROVIDER_ID,
} from './ai-db';
import { agentStreamTiming } from './ai-handlers';
import { MOCK_PROJECT_ID } from './db';

/**
 * Cases of the lot L08 contract test (`handlers.contract.test.ts` adds them to `CASES`): LLM
 * gateway, RAG, assistants, governed agents. The request bodies come from the SAME encoders as the
 * screens (`ai-forms.ts`): what the console sends is validated against the backend contract.
 */
export type AiCase = {
  name: string;
  method: 'GET' | 'POST' | 'PUT' | 'PATCH' | 'DELETE';
  path: string;
  query?: string;
  body?: unknown;
  contentType?: string;
  accept?: string;
  headers?: Record<string, string>;
  parts?: { name: string; filename: string; type: string; content: string }[];
  status: number;
};

const JSON_TYPE = 'application/json';
const INDEX = `/rag/indexes/${MOCK_INDEX_ID}`;
/** A fictitious token issued an hour ago: beyond the 5 minutes required to decide. */
const STALE = `Bearer mock.energie-demo.${Math.floor(Date.now() / 1000) - 3_600}`;

export function aiCases(): AiCase[] {
  // The mock's SSE stream closes right away in tests: `response.text()` reads it in full.
  agentStreamTiming.intervalMs = 0;
  agentStreamTiming.closeAfterMs = 0;
  return [
    // --- gateway -------------------------------------------------------------------------
    { name: 'AI suppliers', method: 'GET', path: '/llm/providers', status: 200 },
    {
      name: 'AI create a provider',
      method: 'POST',
      path: '/llm/providers',
      body: toProviderPayload({
        name: 'vLLM de test',
        kind: 'vllm',
        baseUrl: 'http://vllm.test:8000/v1',
        apiKey: 'dummy-key',
        enabled: true,
        description: '',
      }),
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'AI supplier', method: 'GET', path: '/llm/providers/prv_ollama_dc', status: 200 },
    { name: 'AI unknown provider', method: 'GET', path: '/llm/providers/prv_unknown', status: 404 },
    {
      name: 'AI edit a provider',
      method: 'PUT',
      path: '/llm/providers/prv_ollama_dc',
      body: { name: 'Ollama salle B', api_key: null },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI platform provider, read-only',
      method: 'PUT',
      path: `/llm/providers/${PLATFORM_PROVIDER_ID}`,
      body: { name: 'other' },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'AI test a provider',
      method: 'POST',
      path: '/llm/providers/prv_ollama_dc/check',
      status: 200,
    },
    {
      name: 'AI delete a provider',
      method: 'DELETE',
      path: '/llm/providers/prv_ollama_dc',
      status: 204,
    },
    { name: 'AI models', method: 'GET', path: '/llm/models', status: 200 },
    { name: 'AI gateway models', method: 'GET', path: '/llm/v1/models', status: 200 },
    {
      name: 'AI create a model',
      method: 'POST',
      path: '/llm/models',
      body: toModelPayload({
        name: 'llama-local',
        providerId: PLATFORM_PROVIDER_ID,
        upstreamModel: 'meta-llama/Llama-3.1-8B-Instruct',
        capability: 'chat',
        contextWindow: 8192,
        enabled: true,
      }),
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'AI duplicate model',
      method: 'POST',
      path: '/llm/models',
      body: {
        name: 'mistral-small',
        provider_id: PLATFORM_PROVIDER_ID,
        upstream_model: 'x',
        capability: 'chat',
      },
      contentType: JSON_TYPE,
      status: 409,
    },
    { name: 'AI model', method: 'GET', path: '/llm/models/mdl_qwen_coder', status: 200 },
    {
      name: 'AI edit a model',
      method: 'PUT',
      path: '/llm/models/mdl_qwen_coder',
      body: { enabled: false },
      contentType: JSON_TYPE,
      status: 200,
    },
    { name: 'AI delete a model', method: 'DELETE', path: '/llm/models/mdl_qwen_coder', status: 204 },
    {
      name: 'AI project keys',
      method: 'GET',
      path: '/llm/keys',
      query: `project_id=${MOCK_PROJECT_ID}`,
      status: 200,
    },
    {
      name: 'AI create a key (returned once)',
      method: 'POST',
      path: '/llm/keys',
      body: toKeyPayload(MOCK_PROJECT_ID, { ...keyDefaults(), name: 'trial-job' }),
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'AI revoke a key', method: 'DELETE', path: `/llm/keys/${MOCK_KEY_ID}`, status: 204 },
    { name: 'AI written budgets', method: 'GET', path: '/llm/budgets', status: 200 },
    { name: 'AI project budget', method: 'GET', path: `/llm/budgets/${MOCK_PROJECT_ID}`, status: 200 },
    { name: 'AI default budget', method: 'GET', path: '/llm/budgets/prj_meteo', status: 200 },
    {
      name: 'AI write a budget',
      method: 'PUT',
      path: '/llm/budgets/prj_meteo',
      body: toBudgetPayload({ period: 'day', tokenLimit: 100_000, piiMasking: true }),
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI back to the default',
      method: 'DELETE',
      path: `/llm/budgets/${MOCK_PROJECT_ID}`,
      status: 204,
    },
    {
      name: 'AI call log',
      method: 'GET',
      path: '/llm/usages',
      query: `project_id=${MOCK_PROJECT_ID}&since=2020-01-01T00:00:00.000Z&limit=200`,
      status: 200,
    },

    // --- RAG --------------------------------------------------------------------------------
    {
      name: 'AI project indexes',
      method: 'GET',
      path: '/rag/indexes',
      query: `project_id=${MOCK_PROJECT_ID}`,
      status: 200,
    },
    {
      name: 'AI create an index',
      method: 'POST',
      path: '/rag/indexes',
      body: toIndexPayload(MOCK_PROJECT_ID, { ...indexDefaults(), name: 'notes', embeddingModel: 'bge-m3' }),
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'AI index', method: 'GET', path: INDEX, status: 200 },
    { name: 'AI index unknown', method: 'GET', path: '/rag/indexes/rag_unknown', status: 404 },
    { name: 'AI documents', method: 'GET', path: `${INDEX}/documents`, status: 200 },
    {
      name: 'AI add a text',
      method: 'POST',
      path: `${INDEX}/documents`,
      body: toTextDocumentPayload({
        title: 'Note',
        source: '',
        content: 'The Saint-Denis substation is under maintenance.',
      }),
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'AI upload a file',
      method: 'POST',
      path: `${INDEX}/files`,
      parts: [{ name: 'file', filename: 'note.md', type: 'text/markdown', content: '# Note\nUn text.' }],
      status: 201,
    },
    {
      name: 'AI index a table',
      method: 'POST',
      path: `${INDEX}/tables`,
      body: toTableDocumentPayload({
        query: 'SELECT region FROM energie_demo.eco2mix',
        title: 'Regions',
        maxRows: 100,
      }),
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'AI index a write (refused)',
      method: 'POST',
      path: `${INDEX}/tables`,
      body: { query: 'DELETE FROM energie_demo.eco2mix' },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'AI remove a document',
      method: 'DELETE',
      path: `${INDEX}/documents/doc_guide_consommation`,
      status: 204,
    },
    {
      name: 'AI chercher',
      method: 'POST',
      path: `${INDEX}/query`,
      body: { query: 'restoring power', top_k: 3 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI sourced conversation',
      method: 'POST',
      path: `${INDEX}/chat`,
      body: { question: 'What to do in case of an incident on a substation?', top_k: 4 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI conversation, budget exhausted (429)',
      method: 'POST',
      path: `${INDEX}/chat`,
      body: { question: 'quota exceeded?' },
      contentType: JSON_TYPE,
      status: 429,
    },
    { name: 'AI delete an index', method: 'DELETE', path: '/rag/indexes/rag_contracts', status: 204 },

    // --- assistants -------------------------------------------------------------------------
    {
      name: 'AI explain code',
      method: 'POST',
      path: '/assist/code',
      body: toCodeAssistPayload(MOCK_PROJECT_ID, codeAssistDefaults('print(1)', 'python')),
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI pipeline in natural language',
      method: 'POST',
      path: '/graphs/generate',
      body: {
        project_id: MOCK_PROJECT_ID,
        description: 'Average consumption by region',
        language: 'pandas',
      },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI describe a table',
      method: 'POST',
      path: '/assist/tables/describe',
      body: {
        project_id: MOCK_PROJECT_ID,
        layer_id: 'raw',
        database_id: 'energie_demo',
        table: 'eco2mix',
        sample_rows: 20,
      },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI describe and write to the catalog',
      method: 'POST',
      path: '/assist/tables/describe',
      body: {
        project_id: MOCK_PROJECT_ID,
        layer_id: 'raw',
        database_id: 'energie_demo',
        table: 'eco2mix',
        apply: true,
      },
      contentType: JSON_TYPE,
      status: 200,
    },

    // --- agents -----------------------------------------------------------------------------
    { name: 'AI agents', method: 'GET', path: '/agents', status: 200 },
    { name: 'AI policies', method: 'GET', path: '/agent-policies', status: 200 },
    {
      name: 'AI create a policy',
      method: 'POST',
      path: '/agent-policies',
      body: toPolicyPayload({
        ...policyDefaults(),
        principalId: 'notebook-sync',
        hoursFrom: 8,
        hoursTo: 18,
        days: ['1', '5'],
      }),
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'AI policy', method: 'GET', path: `/agent-policies/${MOCK_POLICY_ID}`, status: 200 },
    {
      name: 'AI edit a policy',
      method: 'PUT',
      path: `/agent-policies/${MOCK_POLICY_ID}`,
      body: { max_requests_per_hour: 60, active_hours: null },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI revoke an agent',
      method: 'POST',
      path: `/agent-policies/${MOCK_POLICY_ID}/revocation`,
      body: { reason: 'Retry loop' },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI restore an agent',
      method: 'DELETE',
      path: '/agent-policies/pol_ci_bot/revocation',
      status: 200,
    },
    { name: 'AI delete a policy', method: 'DELETE', path: '/agent-policies/pol_ci_bot', status: 204 },
    {
      name: 'AI pending approvals',
      method: 'GET',
      path: '/approvals',
      query: `status=pending&project_id=${MOCK_PROJECT_ID}`,
      status: 200,
    },
    {
      name: 'AI approval (frozen body)',
      method: 'GET',
      path: `/approvals/${MOCK_APPROVAL_CREATE_ID}`,
      status: 200,
    },
    {
      name: 'AI approve without re-authentication (401)',
      method: 'POST',
      path: `/approvals/${MOCK_APPROVAL_ID}/approve`,
      body: { comment: 'ok' },
      contentType: JSON_TYPE,
      headers: { Authorization: STALE },
      status: 401,
    },
    {
      name: 'AI approve',
      method: 'POST',
      path: `/approvals/${MOCK_APPROVAL_ID}/approve`,
      body: { comment: 'Obsolete job, agreed.' },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI refuser',
      method: 'POST',
      path: `/approvals/${MOCK_APPROVAL_CREATE_ID}/reject`,
      body: {},
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI decide an already executed approval (409)',
      method: 'POST',
      path: `/approvals/${MOCK_DECIDED_APPROVAL_ID}/reject`,
      body: {},
      contentType: JSON_TYPE,
      status: 409,
    },
    {
      name: 'AI call feed',
      method: 'GET',
      path: '/agent-activity',
      query: `project_id=${MOCK_PROJECT_ID}&limit=50`,
      status: 200,
    },
    {
      name: 'AI live call feed (SSE)',
      method: 'GET',
      path: '/agent-activity/stream',
      query: `project_id=${MOCK_PROJECT_ID}`,
      accept: 'text/event-stream',
      status: 200,
    },
  ];
}

/** The events of a complete SSE body, read by the SAME parser as the console. */
export function parseSseBody(text: string) {
  const messages: SseMessage[] = [];
  createSseParser((message) => messages.push(message))(text);
  return messages.map(toAgentEvent).filter((event) => event !== undefined);
}
