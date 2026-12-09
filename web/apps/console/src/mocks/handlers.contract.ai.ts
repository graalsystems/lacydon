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
 * Cas du test de contrat du lot L08 (`handlers.contract.test.ts` les ajoute à `CASES`) : passerelle
 * LLM, RAG, assistants, agents gouvernés. Les corps de requête sortent des MÊMES encodeurs que les
 * écrans (`ai-forms.ts`) : ce que la console envoie est validé contre le contrat du backend.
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
/** Un jeton fictif émis il y a une heure : au-delà des 5 minutes exigées pour décider. */
const STALE = `Bearer mock.energie-demo.${Math.floor(Date.now() / 1000) - 3_600}`;

export function aiCases(): AiCase[] {
  // Le flux SSE du mock se ferme tout de suite en test : `response.text()` le lit en entier.
  agentStreamTiming.intervalMs = 0;
  agentStreamTiming.closeAfterMs = 0;
  return [
    // --- passerelle -------------------------------------------------------------------------
    { name: 'AI fournisseurs', method: 'GET', path: '/llm/providers', status: 200 },
    {
      name: 'AI créer un fournisseur',
      method: 'POST',
      path: '/llm/providers',
      body: toProviderPayload({
        name: 'vLLM de test',
        kind: 'vllm',
        baseUrl: 'http://vllm.test:8000/v1',
        apiKey: 'cle-factice',
        enabled: true,
        description: '',
      }),
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'AI fournisseur', method: 'GET', path: '/llm/providers/prv_ollama_dc', status: 200 },
    { name: 'AI fournisseur inconnu', method: 'GET', path: '/llm/providers/prv_inconnu', status: 404 },
    {
      name: 'AI modifier un fournisseur',
      method: 'PUT',
      path: '/llm/providers/prv_ollama_dc',
      body: { name: 'Ollama salle B', api_key: null },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI fournisseur de la plateforme en lecture seule',
      method: 'PUT',
      path: `/llm/providers/${PLATFORM_PROVIDER_ID}`,
      body: { name: 'autre' },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'AI tester un fournisseur',
      method: 'POST',
      path: '/llm/providers/prv_ollama_dc/check',
      status: 200,
    },
    {
      name: 'AI supprimer un fournisseur',
      method: 'DELETE',
      path: '/llm/providers/prv_ollama_dc',
      status: 204,
    },
    { name: 'AI modèles', method: 'GET', path: '/llm/models', status: 200 },
    { name: 'AI modèles de la passerelle', method: 'GET', path: '/llm/v1/models', status: 200 },
    {
      name: 'AI créer un modèle',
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
      name: 'AI modèle en double',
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
    { name: 'AI modèle', method: 'GET', path: '/llm/models/mdl_qwen_coder', status: 200 },
    {
      name: 'AI modifier un modèle',
      method: 'PUT',
      path: '/llm/models/mdl_qwen_coder',
      body: { enabled: false },
      contentType: JSON_TYPE,
      status: 200,
    },
    { name: 'AI supprimer un modèle', method: 'DELETE', path: '/llm/models/mdl_qwen_coder', status: 204 },
    {
      name: 'AI clés du projet',
      method: 'GET',
      path: '/llm/keys',
      query: `project_id=${MOCK_PROJECT_ID}`,
      status: 200,
    },
    {
      name: 'AI créer une clé (rendue une fois)',
      method: 'POST',
      path: '/llm/keys',
      body: toKeyPayload(MOCK_PROJECT_ID, { ...keyDefaults(), name: 'job-essai' }),
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'AI révoquer une clé', method: 'DELETE', path: `/llm/keys/${MOCK_KEY_ID}`, status: 204 },
    { name: 'AI budgets écrits', method: 'GET', path: '/llm/budgets', status: 200 },
    { name: 'AI budget du projet', method: 'GET', path: `/llm/budgets/${MOCK_PROJECT_ID}`, status: 200 },
    { name: 'AI budget par défaut', method: 'GET', path: '/llm/budgets/prj_meteo', status: 200 },
    {
      name: 'AI écrire un budget',
      method: 'PUT',
      path: '/llm/budgets/prj_meteo',
      body: toBudgetPayload({ period: 'day', tokenLimit: 100_000, piiMasking: true }),
      contentType: JSON_TYPE,
      status: 200,
    },
    { name: 'AI revenir au défaut', method: 'DELETE', path: `/llm/budgets/${MOCK_PROJECT_ID}`, status: 204 },
    {
      name: 'AI journal des appels',
      method: 'GET',
      path: '/llm/usages',
      query: `project_id=${MOCK_PROJECT_ID}&since=2020-01-01T00:00:00.000Z&limit=200`,
      status: 200,
    },

    // --- RAG --------------------------------------------------------------------------------
    {
      name: 'AI index du projet',
      method: 'GET',
      path: '/rag/indexes',
      query: `project_id=${MOCK_PROJECT_ID}`,
      status: 200,
    },
    {
      name: 'AI créer un index',
      method: 'POST',
      path: '/rag/indexes',
      body: toIndexPayload(MOCK_PROJECT_ID, { ...indexDefaults(), name: 'notes', embeddingModel: 'bge-m3' }),
      contentType: JSON_TYPE,
      status: 201,
    },
    { name: 'AI index', method: 'GET', path: INDEX, status: 200 },
    { name: 'AI index inconnu', method: 'GET', path: '/rag/indexes/rag_inconnu', status: 404 },
    { name: 'AI documents', method: 'GET', path: `${INDEX}/documents`, status: 200 },
    {
      name: 'AI ajouter un texte',
      method: 'POST',
      path: `${INDEX}/documents`,
      body: toTextDocumentPayload({
        title: 'Note',
        source: '',
        content: 'Le poste de Saint-Denis est en maintenance.',
      }),
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'AI déposer un fichier',
      method: 'POST',
      path: `${INDEX}/files`,
      parts: [{ name: 'file', filename: 'note.md', type: 'text/markdown', content: '# Note\nUn texte.' }],
      status: 201,
    },
    {
      name: 'AI indexer une table',
      method: 'POST',
      path: `${INDEX}/tables`,
      body: toTableDocumentPayload({
        query: 'SELECT region FROM energie_demo.eco2mix',
        title: 'Régions',
        maxRows: 100,
      }),
      contentType: JSON_TYPE,
      status: 201,
    },
    {
      name: 'AI indexer une écriture (refusée)',
      method: 'POST',
      path: `${INDEX}/tables`,
      body: { query: 'DELETE FROM energie_demo.eco2mix' },
      contentType: JSON_TYPE,
      status: 400,
    },
    {
      name: 'AI retirer un document',
      method: 'DELETE',
      path: `${INDEX}/documents/doc_guide_consommation`,
      status: 204,
    },
    {
      name: 'AI chercher',
      method: 'POST',
      path: `${INDEX}/query`,
      body: { query: 'remise sous tension', top_k: 3 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI conversation sourcée',
      method: 'POST',
      path: `${INDEX}/chat`,
      body: { question: 'Que faire en cas d’incident sur un poste source ?', top_k: 4 },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI conversation, budget épuisé (429)',
      method: 'POST',
      path: `${INDEX}/chat`,
      body: { question: 'budget épuisé ?' },
      contentType: JSON_TYPE,
      status: 429,
    },
    { name: 'AI supprimer un index', method: 'DELETE', path: '/rag/indexes/rag_contrats', status: 204 },

    // --- assistants -------------------------------------------------------------------------
    {
      name: 'AI expliquer du code',
      method: 'POST',
      path: '/assist/code',
      body: toCodeAssistPayload(MOCK_PROJECT_ID, codeAssistDefaults('print(1)', 'python')),
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI pipeline en langage naturel',
      method: 'POST',
      path: '/graphs/generate',
      body: {
        project_id: MOCK_PROJECT_ID,
        description: 'Moyenne de la consommation par région',
        language: 'pandas',
      },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI décrire une table',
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
      name: 'AI décrire et écrire au catalogue',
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
    { name: 'AI politiques', method: 'GET', path: '/agent-policies', status: 200 },
    {
      name: 'AI créer une politique',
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
    { name: 'AI politique', method: 'GET', path: `/agent-policies/${MOCK_POLICY_ID}`, status: 200 },
    {
      name: 'AI modifier une politique',
      method: 'PUT',
      path: `/agent-policies/${MOCK_POLICY_ID}`,
      body: { max_requests_per_hour: 60, active_hours: null },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI révoquer un agent',
      method: 'POST',
      path: `/agent-policies/${MOCK_POLICY_ID}/revocation`,
      body: { reason: 'Boucle de relances' },
      contentType: JSON_TYPE,
      status: 200,
    },
    {
      name: 'AI rétablir un agent',
      method: 'DELETE',
      path: '/agent-policies/pol_ci_bot/revocation',
      status: 200,
    },
    { name: 'AI supprimer une politique', method: 'DELETE', path: '/agent-policies/pol_ci_bot', status: 204 },
    {
      name: 'AI validations en attente',
      method: 'GET',
      path: '/approvals',
      query: `status=pending&project_id=${MOCK_PROJECT_ID}`,
      status: 200,
    },
    {
      name: 'AI validation (corps figé)',
      method: 'GET',
      path: `/approvals/${MOCK_APPROVAL_CREATE_ID}`,
      status: 200,
    },
    {
      name: 'AI approuver sans ré-authentification (401)',
      method: 'POST',
      path: `/approvals/${MOCK_APPROVAL_ID}/approve`,
      body: { comment: 'ok' },
      contentType: JSON_TYPE,
      headers: { Authorization: STALE },
      status: 401,
    },
    {
      name: 'AI approuver',
      method: 'POST',
      path: `/approvals/${MOCK_APPROVAL_ID}/approve`,
      body: { comment: 'Job obsolète, d’accord.' },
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
      name: 'AI décider une validation déjà exécutée (409)',
      method: 'POST',
      path: `/approvals/${MOCK_DECIDED_APPROVAL_ID}/reject`,
      body: {},
      contentType: JSON_TYPE,
      status: 409,
    },
    {
      name: 'AI fil des appels',
      method: 'GET',
      path: '/agent-activity',
      query: `project_id=${MOCK_PROJECT_ID}&limit=50`,
      status: 200,
    },
    {
      name: 'AI fil des appels en direct (SSE)',
      method: 'GET',
      path: '/agent-activity/stream',
      query: `project_id=${MOCK_PROJECT_ID}`,
      accept: 'text/event-stream',
      status: 200,
    },
  ];
}

/** Les événements d'un corps SSE complet, lus par le MÊME analyseur que la console. */
export function parseSseBody(text: string) {
  const messages: SseMessage[] = [];
  createSseParser((message) => messages.push(message))(text);
  return messages.map(toAgentEvent).filter((event) => event !== undefined);
}
