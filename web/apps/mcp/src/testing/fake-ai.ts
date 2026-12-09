// SPDX-License-Identifier: Apache-2.0
import { createHash, randomUUID } from 'node:crypto';
import type { FakeRequest, FakeResponse } from './fake-api.ts';

/**
 * Routes du faux `graal-api` pour l'ADR 0080 : passerelle LLM (avec un MODÈLE DÉTERMINISTE scripté),
 * RAG, assistants, dérive, agents et validations — et une **gouvernance simulée** qui rejoue ce que
 * fait `AgentPolicyWebFilter` : 202 `approval_required` (requête figée par son empreinte), rejeu avec
 * `X-Graal-Approval` (409 `APPROVAL_PENDING` / `APPROVAL_MISMATCH` / `APPROVAL_ALREADY_USED`), refus
 * nommés (403 `AGENT_REVOKED`…).
 *
 * Formes : celles du contrat (`merged.yaml`, tags `llm`, `rag`, `assistant`, `agent`, `drift`) ; les
 * erreurs de `/llm/v1/**` au format OpenAI. Un faux n'est pas une preuve : il dit que le serveur MCP
 * parle au contrat, rien de ce que fera le vrai backend.
 */

const JSON_HEADERS = { 'Content-Type': 'application/json' };
const json = (body: unknown, status = 200, headers: Record<string, string> = {}): FakeResponse => ({
  status,
  headers: { ...JSON_HEADERS, ...headers },
  body,
});
const graalError = (
  status: number,
  code: string,
  message: string,
  extra: Record<string, unknown> = {},
): FakeResponse & { headers: Record<string, string> } => ({
  status,
  headers: { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' },
  body: { code, message, ...extra },
});
const openAiError = (
  status: number,
  code: string,
  message: string,
  headers: Record<string, string> = {},
) => ({
  status,
  headers: { ...JSON_HEADERS, ...headers },
  body: { error: { message, type: status === 429 ? 'rate_limit_error' : 'invalid_request_error', code } },
});

/** Une étape scriptée du faux modèle : des appels d'outils, ou une réponse finale. */
export type ScriptedReply =
  | { tool_calls: Array<{ name: string; arguments: Record<string, unknown> | string }>; content?: string }
  | { content: string };

type Approval = {
  id: string;
  principal_id: string;
  operation_id: string;
  method: string;
  path: string;
  project_id: string | null;
  fingerprint: string;
  status: 'pending' | 'approved' | 'rejected' | 'consumed' | 'expired';
  summary: string;
  requested: string;
  expires: string;
  decided_by?: string;
  decided_at?: string;
  comment?: string;
  consumed_at?: string;
};

type Rule = { method: string; pattern: RegExp; operationId: string };

type AiState = {
  script: ScriptedReply[];
  repeatLast: boolean;
  llmRequests: Array<{ project: string | undefined; body: Record<string, unknown> }>;
  quotaExhausted: boolean;
  approvalRules: Rule[];
  approvals: Map<string, Approval>;
  /** Refus imposé à toute requête d'agent (`AGENT_REVOKED`, `AGENT_OUTSIDE_HOURS`…). */
  denial: { status: number; code: string; message: string; retryAfter?: number } | undefined;
  describeRequests: Array<Record<string, unknown>>;
  driftQueries: Array<Record<string, string>>;
  replays: string[];
};

function seed(): AiState {
  return {
    script: [],
    repeatLast: false,
    llmRequests: [],
    quotaExhausted: false,
    approvalRules: [],
    approvals: new Map(),
    denial: undefined,
    describeRequests: [],
    driftQueries: [],
    replays: [],
  };
}

let ai = seed();

const NOW = '2026-10-10T09:00:00Z';
const PROJECT = 'prj_conso';

/** Valeur sensible plantée dans une réponse (liste des modèles) : elle ne doit pas sortir. */
export const PLANTED_AI_SECRET = 'cle-fournisseur-llm-ne-doit-pas-sortir';

export const MODELS = [
  {
    id: 'qwen2.5-0.5b',
    object: 'model',
    created: 1760000000,
    owned_by: 'graal-platform',
    capability: 'chat',
    api_key: PLANTED_AI_SECRET,
  },
  {
    id: 'nomic-embed-text',
    object: 'model',
    created: 1760000000,
    owned_by: 'graal-platform',
    capability: 'embedding',
  },
];

const INDEXES = [
  {
    id: 'rag_runbooks',
    project_id: PROJECT,
    name: 'runbooks-exploitation',
    description: 'Procédures d’exploitation de la plateforme.',
    embedding_model: 'nomic-embed-text',
    dimension: 768,
    chunk_size: 800,
    chunk_overlap: 100,
    backend: 'portable',
    document_count: 2,
    chunk_count: 3,
    created: '2026-10-01T08:00:00Z',
    updated: '2026-10-09T08:00:00Z',
  },
  {
    id: 'rag_meteo',
    project_id: 'prj_meteo',
    name: 'notes-meteo',
    embedding_model: 'nomic-embed-text',
    backend: 'pgvector',
    document_count: 1,
    chunk_count: 1,
    created: '2026-10-01T08:00:00Z',
    updated: '2026-10-01T08:00:00Z',
  },
];

const CHUNKS = [
  {
    chunk_id: 'chk_1',
    document_id: 'doc_oom',
    title: 'Run en échec : mémoire',
    source: 'runbooks/oom.md',
    ordinal: 0,
    content:
      'Un run Spark qui échoue avec OutOfMemoryError manque de mémoire : passer au type d’instance supérieur (standard-8) ou réduire la partition.',
  },
  {
    chunk_id: 'chk_2',
    document_id: 'doc_oom',
    title: 'Run en échec : mémoire',
    source: 'runbooks/oom.md',
    ordinal: 1,
    content: 'Relancer le run avec rerun_run une fois le type d’instance changé.',
  },
  {
    chunk_id: 'chk_3',
    document_id: 'doc_s3',
    title: 'Accès S3 refusé',
    source: 'runbooks/s3.md',
    ordinal: 0,
    content: 'Une erreur AccessDenied sur un bucket vient d’une identité sans droit de lecture.',
  },
];

function words(text: string): Set<string> {
  return new Set(
    text
      .toLowerCase()
      .split(/[^\p{L}\p{N}]+/u)
      .filter((w) => w.length > 2),
  );
}

function search(query: string, topK: number) {
  const wanted = words(query);
  return CHUNKS.map((chunk) => {
    const have = words(`${chunk.title} ${chunk.content}`);
    const common = [...wanted].filter((w) => have.has(w)).length;
    return { ...chunk, score: wanted.size ? common / wanted.size : 0 };
  })
    .sort((a, b) => b.score - a.score)
    .slice(0, topK)
    .map((chunk, index) => ({ n: index + 1, ...chunk }));
}

const DAG = {
  name: 'conso-filtree',
  tasks: [
    { id: 'read', type: 'read_file', params: { path: 's3://raw/eco2mix.csv', format: 'csv' } },
    { id: 'filter', type: 'filter', depends: ['read'], params: { condition: "region == 'Grand Est'" } },
    { id: 'write', type: 'write_file', depends: ['filter'], params: { path: 's3://gold/grand-est.parquet' } },
  ],
};

const DRIFT = {
  endpoint_id: 'ep_conso',
  status: 'warning',
  min_samples: 30,
  reference: { from: '2026-10-02T09:00:00Z', to: '2026-10-09T09:00:00Z', count: 1200 },
  current: { from: '2026-10-09T09:00:00Z', to: '2026-10-10T09:00:00Z', count: 180 },
  features: [
    {
      name: 'temperature',
      kind: 'numeric',
      psi: 0.18,
      ks: 0.21,
      p_value: 0.0001,
      status: 'warning',
      reference_count: 1200,
      current_count: 180,
    },
    {
      name: 'region',
      kind: 'categorical',
      psi: 0.02,
      ks: null,
      p_value: null,
      status: 'stable',
      reference_count: 1200,
      current_count: 180,
    },
    {
      name: 'prediction',
      kind: 'numeric',
      psi: 0.31,
      ks: 0.33,
      p_value: 0.00001,
      status: 'drift',
      reference_count: 1200,
      current_count: 180,
    },
  ],
};

const AGENT_LIST = [
  {
    principal_id: 'agent-mcp',
    name: 'agent-mcp',
    governed: true,
    revoked: false,
    policy: {
      id: 'pol_mcp',
      principal_id: 'agent-mcp',
      name: 'Agent MCP de la démo',
      allowed_operations: ['find*', 'createChatCompletion', 'createJobForProject', 'createRunForJob'],
      allowed_projects: [PROJECT],
      max_requests_per_hour: 600,
      active_hours: { from: 6, to: 22, days: [1, 2, 3, 4, 5] },
      approval_operations: ['createJobForProject'],
      compute_limits: {
        allowed_instance_types: ['Standard_Development_*'],
        allowed_job_types: ['bash', 'python', 'ray'],
        max_run_duration_seconds: 3600,
        max_concurrent_runs: 2,
        max_run_cost: 5,
        max_daily_cost: 40,
      },
      created_by: 'usr_camille',
      created: '2026-10-09T08:00:00Z',
      updated: '2026-10-09T08:00:00Z',
    },
    last_seen: '2026-10-10T08:59:00Z',
    calls_last_hour: 42,
    denied_last_hour: 1,
    pending_approvals: 0,
  },
  {
    principal_id: 'etl-nightly',
    name: 'etl-nightly',
    governed: false,
    revoked: false,
    policy: null,
    calls_last_hour: 3,
    denied_last_hour: 0,
    pending_approvals: 0,
  },
];

const ACTIVITY = [
  {
    id: 'evt_3',
    principal_id: 'agent-mcp',
    operation_id: 'createJobForProject',
    method: 'POST',
    path: '/api/v1/projects/prj_conso/jobs',
    project_id: PROJECT,
    outcome: 'approval_required',
    status: 202,
    approval_id: 'apr_demo',
    created: '2026-10-10T08:58:00Z',
  },
  {
    id: 'evt_2',
    principal_id: 'agent-mcp',
    operation_id: 'deleteJobById',
    method: 'DELETE',
    path: '/api/v1/jobs/job_8f2c',
    project_id: PROJECT,
    outcome: 'denied',
    status: 403,
    reason: 'AGENT_OPERATION_NOT_ALLOWED',
    created: '2026-10-10T08:57:00Z',
  },
  {
    id: 'evt_1',
    principal_id: 'etl-nightly',
    operation_id: 'findJobs',
    method: 'GET',
    path: '/api/v1/jobs',
    project_id: null,
    outcome: 'allowed',
    status: 200,
    created: '2026-10-10T02:00:00Z',
  },
];

/** Empreinte de la requête figée : méthode, chemin, requête et corps, comme `AgentGovernanceManager`. */
function fingerprint(request: FakeRequest): string {
  const body =
    request.body === undefined
      ? ''
      : typeof request.body === 'string'
        ? request.body
        : JSON.stringify(request.body);
  return createHash('sha256')
    .update(`${request.method}\n${request.path}\n${request.query.toString()}\n`)
    .update(body)
    .digest('hex');
}

/** Contrôle des tests sur la partie IA du faux. */
export const fakeAi = {
  reset: () => {
    ai = seed();
  },
  /** Le faux modèle rendra ces réponses, dans l'ordre (la dernière en boucle si `repeatLast`). */
  scriptLlm: (replies: ScriptedReply[], options: { repeatLast?: boolean } = {}) => {
    ai.script = [...replies];
    ai.repeatLast = options.repeatLast === true;
  },
  llmRequests: () => ai.llmRequests,
  exhaustQuota: (exhausted = true) => {
    ai.quotaExhausted = exhausted;
  },
  /** Soumet à validation humaine les requêtes qui correspondent (comme `approval_operations`). */
  requireApproval: (method: string, pattern: RegExp, operationId = `${method} ${pattern.source}`) => {
    ai.approvalRules.push({ method, pattern, operationId });
  },
  approvals: () => [...ai.approvals.values()],
  approve: (id: string) => {
    const approval = ai.approvals.get(id);
    if (approval) Object.assign(approval, { status: 'approved', decided_by: 'usr_camille', decided_at: NOW });
  },
  reject: (id: string, comment?: string) => {
    const approval = ai.approvals.get(id);
    if (approval)
      Object.assign(approval, {
        status: 'rejected',
        decided_by: 'usr_camille',
        decided_at: NOW,
        ...(comment ? { comment } : {}),
      });
  },
  /** Toute requête de l'agent est refusée ainsi (révocation, heures, débit). `undefined` lève le refus. */
  deny: (denial: AiState['denial']) => {
    ai.denial = denial;
  },
  describeRequests: () => ai.describeRequests,
  driftQueries: () => ai.driftQueries,
  /** Requêtes rejouées avec succès (`X-Graal-Approval` valide) : `METHOD chemin`. */
  replays: () => ai.replays,
};

/**
 * La gouvernance, avant toute route : un refus imposé, une validation exigée (202) ou un rejeu.
 * Rend `undefined` pour laisser la requête passer.
 */
export function governAi(request: FakeRequest): FakeResponse | undefined {
  if (ai.denial) {
    const refusal = graalError(ai.denial.status, ai.denial.code, ai.denial.message);
    if (ai.denial.retryAfter !== undefined) refusal.headers['Retry-After'] = String(ai.denial.retryAfter);
    return refusal;
  }
  const approvalId = request.headers['x-graal-approval'];
  if (approvalId) {
    const approval = ai.approvals.get(approvalId);
    if (!approval) return graalError(404, 'APPROVAL_NOT_FOUND', `Approval ${approvalId} does not exist`);
    if (approval.status === 'pending') {
      return graalError(409, 'APPROVAL_PENDING', `Approval ${approvalId} is still pending`, {
        approval_id: approvalId,
      });
    }
    if (approval.status === 'rejected')
      return graalError(403, 'APPROVAL_REJECTED', `Approval ${approvalId} was rejected`);
    if (approval.status !== 'approved') {
      return graalError(409, 'APPROVAL_ALREADY_USED', `Approval ${approvalId} is ${approval.status}`);
    }
    if (approval.fingerprint !== fingerprint(request)) {
      return graalError(
        409,
        'APPROVAL_MISMATCH',
        'This request is not the one that was approved (method, path, query and body must be identical)',
      );
    }
    approval.status = 'consumed';
    approval.consumed_at = NOW;
    ai.replays.push(`${request.method} ${request.path}`);
    return undefined;
  }
  const rule = ai.approvalRules.find(
    (item) => item.method === request.method && item.pattern.test(request.path),
  );
  if (!rule) return undefined;
  const id = `apr_${randomUUID().slice(0, 8)}`;
  ai.approvals.set(id, {
    id,
    principal_id: 'agent-mcp',
    operation_id: rule.operationId,
    method: request.method,
    path: `/api/v1${request.path}`,
    project_id: request.headers['x-graal-project'] ?? PROJECT,
    fingerprint: fingerprint(request),
    status: 'pending',
    summary: `${request.method} /api/v1${request.path}`,
    requested: NOW,
    expires: '2026-10-11T09:00:00Z',
  });
  return json(
    {
      code: 'approval_required',
      message: `A human must approve ${rule.operationId} for this agent`,
      approval_id: id,
      status: 'pending',
      approval_url: `/api/v1/approvals/${id}`,
      replay_header: 'X-Graal-Approval',
    },
    202,
  );
}

function estimateTokens(messages: unknown): number {
  return Math.ceil(JSON.stringify(messages ?? '').length / 4);
}

function chat(request: FakeRequest): FakeResponse {
  const project = request.headers['x-graal-project'];
  if (!project) return openAiError(400, 'MISSING_PROJECT', 'X-Graal-Project is required with a graal token');
  if (ai.quotaExhausted) {
    return openAiError(
      429,
      'llm_quota_exceeded',
      `The daily token budget of project ${project} is exhausted`,
      {
        'Retry-After': '3600',
      },
    );
  }
  const body = (request.body ?? {}) as Record<string, unknown>;
  ai.llmRequests.push({ project, body });
  const messages = Array.isArray(body['messages']) ? (body['messages'] as Array<{ content?: unknown }>) : [];
  // Masquage simulé : chaque adresse électronique du prompt compte pour une donnée masquée.
  const masked = (JSON.stringify(messages).match(/[\w.+-]+@[\w-]+\.[\w.]+/g) ?? []).length;
  const next = ai.script.length > 1 || !ai.repeatLast ? ai.script.shift() : ai.script[0];
  const lastUser = [...messages].reverse().find((m) => (m as { role?: string }).role === 'user');
  const reply: ScriptedReply = next ?? {
    content: `Réponse du faux modèle à : ${String(lastUser?.content ?? '')}`,
  };
  const toolCalls =
    'tool_calls' in reply
      ? reply.tool_calls.map((call, index) => ({
          id: `call_${ai.llmRequests.length}_${index}`,
          type: 'function',
          function: {
            name: call.name,
            arguments: typeof call.arguments === 'string' ? call.arguments : JSON.stringify(call.arguments),
          },
        }))
      : undefined;
  const prompt = estimateTokens(messages);
  const completion = 20;
  return json(
    {
      id: `chatcmpl-${ai.llmRequests.length}`,
      object: 'chat.completion',
      created: 1760086800,
      model: typeof body['model'] === 'string' ? body['model'] : 'qwen2.5-0.5b',
      choices: [
        {
          index: 0,
          message: {
            role: 'assistant',
            content: reply.content ?? null,
            ...(toolCalls ? { tool_calls: toolCalls } : {}),
          },
          finish_reason: toolCalls ? 'tool_calls' : 'stop',
        },
      ],
      usage: { prompt_tokens: prompt, completion_tokens: completion, total_tokens: prompt + completion },
    },
    200,
    { 'X-Graal-Pii-Masked': String(masked) },
  );
}

type Route = {
  method: string;
  pattern: RegExp;
  handle: (request: FakeRequest, params: string[]) => FakeResponse;
};

const ROUTES: Route[] = [
  { method: 'POST', pattern: /^\/llm\/v1\/chat\/completions$/, handle: chat },
  {
    method: 'GET',
    pattern: /^\/llm\/v1\/models$/,
    handle: (request) =>
      request.headers['x-graal-project']
        ? json({ object: 'list', data: MODELS })
        : openAiError(400, 'MISSING_PROJECT', 'X-Graal-Project is required with a graal token'),
  },
  {
    method: 'GET',
    pattern: /^\/rag\/indexes$/,
    handle: (request) => {
      const project = request.query.get('project_id');
      return json(project ? INDEXES.filter((index) => index.project_id === project) : INDEXES);
    },
  },
  {
    method: 'POST',
    pattern: /^\/rag\/indexes\/([^/]+)\/query$/,
    handle: (request, [indexId]) => {
      if (!INDEXES.some((index) => index.id === indexId))
        return graalError(404, 'RAG_INDEX_NOT_FOUND', `Index ${indexId} does not exist`);
      const body = (request.body ?? {}) as { query?: string; top_k?: number };
      return json(search(String(body.query ?? ''), body.top_k ?? 5));
    },
  },
  {
    method: 'POST',
    pattern: /^\/rag\/indexes\/([^/]+)\/chat$/,
    handle: (request, [indexId]) => {
      if (!INDEXES.some((index) => index.id === indexId))
        return graalError(404, 'RAG_INDEX_NOT_FOUND', `Index ${indexId} does not exist`);
      const body = (request.body ?? {}) as { question?: string; top_k?: number };
      const sources = search(String(body.question ?? ''), body.top_k ?? 3);
      return json({
        answer: `D'après [1], ${sources[0]?.content ?? 'rien de pertinent.'}`,
        model: 'qwen2.5-0.5b',
        sources,
        cited: sources.length ? [1] : [],
        usage: { prompt_tokens: 300, completion_tokens: 40, total_tokens: 340 },
      });
    },
  },
  {
    method: 'POST',
    pattern: /^\/graphs\/generate$/,
    handle: (request) => {
      const body = (request.body ?? {}) as { description?: string; project_id?: string };
      if (!body.project_id) return graalError(400, 'MISSING_PARAMETER', 'project_id is required');
      const invalid = /invalide|impossible/i.test(String(body.description ?? ''));
      return json({
        status: invalid ? 'invalid' : 'valid',
        dag: DAG,
        report: invalid
          ? { tasks: { filter: 'unknown column' } }
          : { tasks: { read: 'ok', filter: 'ok', write: 'ok' } },
        error: invalid ? 'column region does not exist' : null,
        model: 'qwen2.5-0.5b',
        attempts: invalid ? 3 : 1,
        history: invalid ? ['unknown column', 'unknown column', 'unknown column'] : [],
      });
    },
  },
  {
    method: 'POST',
    pattern: /^\/assist\/tables\/describe$/,
    handle: (request) => {
      const body = (request.body ?? {}) as Record<string, unknown>;
      ai.describeRequests.push(body);
      return json({
        table_id: 'tbl_conso_temp_daily',
        table: String(body['table'] ?? ''),
        description:
          'Consommation électrique quotidienne par région, jointe aux températures (une ligne par jour et par région).',
        status: body['apply'] === true ? 'applied' : 'generated',
        profile: [{ column: 'region', type: 'string', nulls: 0, distinct: 12 }],
        sample_rows: 50,
        sample_error: null,
        model: 'qwen2.5-0.5b',
      });
    },
  },
  {
    method: 'GET',
    pattern: /^\/endpoints\/([^/]+)\/drift$/,
    handle: (request, [endpointId]) => {
      ai.driftQueries.push(Object.fromEntries(request.query.entries()));
      if (endpointId !== 'ep_conso')
        return graalError(404, 'ENDPOINT_NOT_FOUND', `Endpoint ${endpointId} does not exist`);
      return json(DRIFT);
    },
  },
  { method: 'GET', pattern: /^\/agents$/, handle: () => json(AGENT_LIST) },
  {
    method: 'GET',
    pattern: /^\/agent-activity$/,
    handle: (request) => {
      const principal = request.query.get('principal_id');
      const project = request.query.get('project_id');
      const limit = Number(request.query.get('limit') ?? 50);
      return json(
        ACTIVITY.filter(
          (event) =>
            (!principal || event.principal_id === principal) && (!project || event.project_id === project),
        ).slice(0, limit),
      );
    },
  },
  {
    method: 'GET',
    pattern: /^\/approvals\/([^/]+)$/,
    handle: (_request, [approvalId]) => {
      const approval = ai.approvals.get(approvalId!);
      if (!approval) return graalError(404, 'APPROVAL_NOT_FOUND', `Approval ${approvalId} does not exist`);
      // Le vrai backend rend le corps scellé ; le faux en plante un pour prouver que l'outil le tait.
      const { fingerprint: _fingerprint, ...visible } = approval;
      return json({ ...visible, body: 'eyJzY2VsbGUiOnRydWV9' });
    },
  },
];

/** Rend la réponse d'une route de l'ADR 0080, ou `undefined` pour laisser les autres répondre. */
export function handleAi(request: FakeRequest): FakeResponse | undefined {
  for (const route of ROUTES) {
    if (route.method !== request.method) continue;
    const match = route.pattern.exec(request.path);
    if (!match) continue;
    return route.handle(
      request,
      match.slice(1).map((segment) => decodeURIComponent(segment)),
    );
  }
  return undefined;
}
