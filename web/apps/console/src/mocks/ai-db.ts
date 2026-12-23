// SPDX-License-Identifier: Apache-2.0
import type { AgentApproval, AgentEvent, AgentPolicy, AgentSummary } from '@/features/ai/agents/agents-api';
import type { LlmBudget, LlmKey, LlmModel, LlmProvider, LlmUsage } from '@/features/ai/llm/llm-api';
import type { RagDocument, RagHit, RagIndex } from '@/features/ai/rag/rag-api';
import { CURRENT_USER, MOCK_PROJECT_ID } from './db';

/**
 * MSW state of lot L08 (ADR 0080): LLM gateway, RAG, governed agents. Shapes strictly
 * those of the contract (`handlers.contract.ai.ts` validates them). Timestamps are relative to
 * the instant of the `reset`: a budget's consumption and an agent's "last call" stay
 * plausible whatever the day of the screenshot.
 */
const minutesAgo = (base: number, n: number) => new Date(base - n * 60_000).toISOString();

export const MOCK_INDEX_ID = 'rag_doc_exploitation';
export const MOCK_POLICY_ID = 'pol_agent_mcp';
export const MOCK_APPROVAL_ID = 'apr_delete_job';
export const MOCK_APPROVAL_CREATE_ID = 'apr_create_job';
export const MOCK_DECIDED_APPROVAL_ID = 'apr_run_decided';
export const MOCK_KEY_ID = 'key_conso_resume';
export const PLATFORM_PROVIDER_ID = 'platform';
export const PLATFORM_DEFAULT_BUDGET = { period: 'day' as const, token_limit: 200_000, pii_masking: true };

type Chunk = { id: string; document_id: string; ordinal: number; content: string };
type State = {
  now: number;
  providers: LlmProvider[];
  models: LlmModel[];
  keys: LlmKey[];
  budgets: LlmBudget[];
  usages: LlmUsage[];
  indexes: RagIndex[];
  documents: RagDocument[];
  chunks: Chunk[];
  policies: AgentPolicy[];
  approvals: AgentApproval[];
  events: AgentEvent[];
  sequence: number;
};

const DOCS: { id: string; title: string; source: string; mime: string; text: string[] }[] = [
  {
    id: 'doc_procedure_incident',
    title: 'Substation incident procedure',
    source: 's3://energie-demo/docs/procedure-incident.pdf',
    mime: 'application/pdf',
    text: [
      'When a substation trips, the control operator isolates the faulty feeder and then notifies the on-call operations manager within 15 minutes.',
      'Power is restored in stages: first priority customers (hospitals, Seveso sites), then urban feeders, and finally rural feeders.',
      'Every incident is recorded in the operations register with the start time, end time, affected feeders and estimated energy not supplied.',
    ],
  },
  {
    id: 'doc_guide_consommation',
    title: 'Guide to reading consumption data',
    source: 'https://intranet.energie-demo.example/guide-conso',
    mime: 'text/markdown',
    text: [
      'Regional consumption is published every half hour by éCO2mix; the demo dataset keeps the daily average per region.',
      'A value of "ND" means the data was not available at publication: it is excluded from averages, never replaced with zero.',
    ],
  },
  {
    id: 'doc_charte_ia',
    title: 'Generative AI usage charter',
    source: 'charte-ia-2026.md',
    mime: 'text/markdown',
    text: [
      'The models used are hosted on the organization’s infrastructure; no data goes to an outside provider.',
      'Recognized personal data (emails, phone numbers, IBANs) is masked by the gateway before being sent to the model.',
      'Any agent action that deletes or creates a production resource waits for a person’s approval.',
    ],
  },
];

function seed(now: number): State {
  const at = (n: number) => minutesAgo(now, n);
  const documents: RagDocument[] = DOCS.map((doc, index) => ({
    id: doc.id,
    index_id: MOCK_INDEX_ID,
    title: doc.title,
    source: doc.source,
    mime_type: doc.mime,
    size_bytes: doc.text.join('\n').length * 2,
    chunk_count: doc.text.length,
    metadata: {},
    created: at(60 * 24 * (5 - index)),
  }));
  const chunks: Chunk[] = DOCS.flatMap((doc) =>
    doc.text.map((content, ordinal) => ({
      id: `${doc.id}_c${ordinal}`,
      document_id: doc.id,
      ordinal,
      content,
    })),
  );
  const usage = (n: number, minutes: number, extra: Partial<LlmUsage> = {}): LlmUsage => ({
    id: `use_${String(n).padStart(3, '0')}`,
    project_id: MOCK_PROJECT_ID,
    key_id: null,
    principal_type: 'user',
    principal_id: CURRENT_USER.id ?? 'usr_camille',
    model: 'mistral-small',
    operation: 'chat.completions',
    prompt_tokens: 820,
    completion_tokens: 240,
    total_tokens: 1060,
    latency_ms: 1840,
    status: 200,
    error_code: null,
    pii_masked: 0,
    created: at(minutes),
    ...extra,
  });
  const policy: AgentPolicy = {
    id: MOCK_POLICY_ID,
    principal_id: 'agent-mcp',
    name: 'agent-mcp',
    description: 'Demo MCP agent: unrestricted reads, job execution, deletions subject to approval.',
    allowed_operations: ['find*', 'get*', 'createRunForJob', 'createJob', 'deleteJobById'],
    allowed_projects: [MOCK_PROJECT_ID],
    max_requests_per_hour: 120,
    active_hours: { from: 7, to: 20, days: [1, 2, 3, 4, 5] },
    approval_operations: ['delete*', 'createJob'],
    revoked: null,
    revoked_by: null,
    revoked_reason: null,
    created_by: 'usr_yanis',
    created: at(60 * 24 * 7),
    updated: at(60 * 24 * 2),
  };
  const revoked: AgentPolicy = {
    id: 'pol_ci_bot',
    principal_id: 'ci-deploy-bot',
    name: 'ci-deploy-bot',
    description: 'Deployment bot — revoked after a rerun loop.',
    allowed_operations: ['createRun*', 'find*'],
    allowed_projects: null,
    max_requests_per_hour: 30,
    active_hours: null,
    approval_operations: null,
    revoked: at(60 * 3),
    revoked_by: CURRENT_USER.id ?? 'usr_camille',
    revoked_reason: '412 reruns in one hour on the same job.',
    created_by: CURRENT_USER.id ?? 'usr_camille',
    created: at(60 * 24 * 30),
    updated: at(60 * 3),
  };
  const event = (n: number, minutes: number, extra: Partial<AgentEvent>): AgentEvent => ({
    id: `evt_${String(n).padStart(4, '0')}`,
    principal_id: 'agent-mcp',
    policy_id: MOCK_POLICY_ID,
    operation_id: 'findJobsByProjectId',
    method: 'GET',
    path: `/api/v1/projects/${MOCK_PROJECT_ID}/jobs`,
    project_id: MOCK_PROJECT_ID,
    outcome: 'allowed',
    status: 200,
    reason: null,
    approval_id: null,
    created: at(minutes),
    ...extra,
  });
  return {
    now,
    sequence: 100,
    providers: [
      {
        id: PLATFORM_PROVIDER_ID,
        name: 'Platform models',
        kind: 'vllm',
        base_url: 'http://graal-llm.graal.svc:8000/v1',
        has_api_key: false,
        enabled: true,
        description: 'Model server shipped with graal (llm component of the chart).',
        platform: true,
        created: at(60 * 24 * 20),
        updated: at(60 * 24 * 20),
      },
      {
        id: 'prv_ollama_dc',
        name: 'Ollama du datacenter',
        kind: 'ollama',
        base_url: 'http://ollama.internal.energie-demo.example:11434/v1',
        has_api_key: true,
        enabled: true,
        description: 'L40S GPU in room B.',
        platform: false,
        created: at(60 * 24 * 9),
        updated: at(60 * 24 * 9),
      },
    ],
    models: [
      {
        id: 'mdl_mistral_small',
        name: 'mistral-small',
        provider_id: PLATFORM_PROVIDER_ID,
        upstream_model: 'mistralai/Mistral-Small-3.2-24B-Instruct-2506',
        capability: 'chat',
        context_window: 32_768,
        enabled: true,
        platform: true,
        created: at(60 * 24 * 20),
        updated: at(60 * 24 * 20),
      },
      {
        id: 'mdl_bge_m3',
        name: 'bge-m3',
        provider_id: PLATFORM_PROVIDER_ID,
        upstream_model: 'BAAI/bge-m3',
        capability: 'embedding',
        context_window: 8_192,
        enabled: true,
        platform: true,
        created: at(60 * 24 * 20),
        updated: at(60 * 24 * 20),
      },
      {
        id: 'mdl_qwen_coder',
        name: 'qwen-coder',
        provider_id: 'prv_ollama_dc',
        upstream_model: 'qwen2.5-coder:14b',
        capability: 'chat',
        context_window: 32_768,
        enabled: true,
        platform: false,
        created: at(60 * 24 * 9),
        updated: at(60 * 24 * 9),
      },
    ],
    keys: [
      {
        id: MOCK_KEY_ID,
        project_id: MOCK_PROJECT_ID,
        name: 'job-resume-incidents',
        prefix: 'gk1.energie-demo.key_conso',
        last_four: '7Q2x',
        created_by: CURRENT_USER.id ?? 'usr_camille',
        created: at(60 * 24 * 12),
        expires: new Date(now + 78 * 86_400_000).toISOString(),
        revoked: null,
        last_used: at(42),
      },
      {
        id: 'key_conso_old',
        project_id: MOCK_PROJECT_ID,
        name: 'notebook-exploration',
        prefix: 'gk1.energie-demo.key_conso',
        last_four: 'mP0d',
        created_by: 'usr_yanis',
        created: at(60 * 24 * 40),
        expires: null,
        revoked: at(60 * 24 * 3),
        last_used: at(60 * 24 * 4),
      },
    ],
    budgets: [
      {
        project_id: MOCK_PROJECT_ID,
        period: 'month',
        token_limit: 2_000_000,
        pii_masking: true,
        updated: at(60 * 24 * 6),
      },
      {
        project_id: 'prj_reseau',
        period: 'day',
        token_limit: 50_000,
        pii_masking: true,
        updated: at(60 * 24 * 2),
      },
    ],
    usages: [
      usage(1, 4, { pii_masked: 2 }),
      usage(2, 18, {
        model: 'bge-m3',
        operation: 'embeddings',
        prompt_tokens: 3_120,
        completion_tokens: 0,
        total_tokens: 3_120,
        latency_ms: 210,
      }),
      usage(3, 42, {
        key_id: MOCK_KEY_ID,
        principal_type: 'client',
        principal_id: 'job-resume-incidents',
        pii_masked: 5,
      }),
      usage(4, 65, {
        model: 'qwen-coder',
        operation: 'assist.code',
        total_tokens: 1_480,
        prompt_tokens: 1_100,
        completion_tokens: 380,
        latency_ms: 2_900,
      }),
      usage(5, 130, {
        status: 429,
        error_code: 'llm_quota_exceeded',
        total_tokens: 0,
        prompt_tokens: 0,
        completion_tokens: 0,
        latency_ms: 3,
      }),
      usage(6, 60 * 5, {
        operation: 'rag.chat',
        total_tokens: 2_300,
        prompt_tokens: 1_950,
        completion_tokens: 350,
      }),
      usage(7, 60 * 26, { project_id: 'prj_meteo', principal_id: 'usr_yanis' }),
      usage(8, 60 * 50, { operation: 'assist.describe', total_tokens: 1_910 }),
      usage(9, 60 * 24 * 4, {
        project_id: 'prj_reseau',
        model: 'qwen-coder',
        status: 502,
        error_code: 'llm_upstream_error',
        total_tokens: 0,
      }),
    ],
    indexes: [
      {
        id: MOCK_INDEX_ID,
        project_id: MOCK_PROJECT_ID,
        name: 'doc-exploitation',
        description: 'Operating procedures, data guides and AI charter.',
        embedding_model: 'bge-m3',
        dimension: 1024,
        chunk_size: 1200,
        chunk_overlap: 150,
        backend: 'pgvector',
        document_count: documents.length,
        chunk_count: chunks.length,
        created: at(60 * 24 * 6),
        updated: at(60 * 24 * 1),
      },
      {
        id: 'rag_contracts',
        project_id: MOCK_PROJECT_ID,
        name: 'supplier-contracts',
        description: 'Contracts and amendments (to be completed).',
        embedding_model: 'bge-m3',
        dimension: null,
        chunk_size: 1200,
        chunk_overlap: 150,
        backend: 'pgvector',
        document_count: 0,
        chunk_count: 0,
        created: at(60 * 24),
        updated: at(60 * 24),
      },
    ],
    documents,
    chunks,
    policies: [policy, revoked],
    approvals: [
      {
        id: MOCK_APPROVAL_ID,
        principal_id: 'agent-mcp',
        policy_id: MOCK_POLICY_ID,
        operation_id: 'deleteJobById',
        method: 'DELETE',
        path: '/api/v1/jobs/job_meteo_backfill',
        query: null,
        project_id: MOCK_PROJECT_ID,
        status: 'pending',
        summary: 'Delete job "meteo-backfill" (not run for 40 days).',
        requested: at(12),
        expires: new Date(now + 48 * 60 * 60_000).toISOString(),
        decided_by: null,
        decided_at: null,
        comment: null,
        consumed_at: null,
        outcome_status: null,
        content_type: null,
        body: null,
      },
      {
        id: MOCK_APPROVAL_CREATE_ID,
        principal_id: 'agent-mcp',
        policy_id: MOCK_POLICY_ID,
        operation_id: 'createJob',
        method: 'POST',
        path: `/api/v1/projects/${MOCK_PROJECT_ID}/jobs`,
        query: null,
        project_id: MOCK_PROJECT_ID,
        status: 'pending',
        summary: 'Create job "conso-anomalies" (Python, 2 vCPU).',
        requested: at(3),
        expires: new Date(now + 48 * 60 * 60_000).toISOString(),
        decided_by: null,
        decided_at: null,
        comment: null,
        consumed_at: null,
        outcome_status: null,
        content_type: 'application/vnd.graal.systems.v1.job+json',
        body: JSON.stringify({
          name: 'conso-anomalies',
          options: { type: 'python', module: 'anomalies.main', instance_type: 'cpu-2' },
          labels: { source: 'agent-mcp' },
        }),
      },
      {
        id: MOCK_DECIDED_APPROVAL_ID,
        principal_id: 'agent-mcp',
        policy_id: MOCK_POLICY_ID,
        operation_id: 'deleteWorkflowById',
        method: 'DELETE',
        path: '/api/v1/workflows/wf_trial',
        query: null,
        project_id: MOCK_PROJECT_ID,
        status: 'consumed',
        summary: 'Delete the test workflow "wf_trial".',
        requested: at(60 * 26),
        expires: at(60 * 2),
        decided_by: 'usr_yanis',
        decided_at: at(60 * 25),
        comment: 'Test finished.',
        consumed_at: at(60 * 25 - 1),
        outcome_status: 204,
        content_type: null,
        body: null,
      },
    ],
    events: [
      event(1, 2, {
        operation_id: 'createJob',
        method: 'POST',
        outcome: 'approval_required',
        status: 202,
        approval_id: MOCK_APPROVAL_CREATE_ID,
        reason: 'createJob is waiting for approval',
      }),
      event(2, 6, {}),
      event(3, 9, { operation_id: 'getJobById', path: '/api/v1/jobs/job_8f2c' }),
      event(4, 12, {
        operation_id: 'deleteJobById',
        method: 'DELETE',
        path: '/api/v1/jobs/job_meteo_backfill',
        outcome: 'approval_required',
        status: 202,
        approval_id: MOCK_APPROVAL_ID,
        reason: 'deleteJobById is waiting for approval',
      }),
      event(5, 14, {
        operation_id: 'createRunForJob',
        method: 'POST',
        path: '/api/v1/jobs/job_8f2c/runs',
        status: 201,
      }),
      event(6, 31, {
        operation_id: 'deleteBucketById',
        method: 'DELETE',
        path: '/api/v1/buckets/bkt_energie_demo',
        outcome: 'denied',
        status: 403,
        reason: 'deleteBucketById outside the allowed operations',
      }),
      event(7, 60 * 3, {
        principal_id: 'ci-deploy-bot',
        policy_id: 'pol_ci_bot',
        operation_id: 'createRunForJob',
        method: 'POST',
        path: '/api/v1/jobs/job_8f2c/runs',
        outcome: 'denied',
        status: 403,
        reason: 'AGENT_REVOKED',
      }),
      event(8, 60 * 25 - 1, {
        operation_id: 'deleteWorkflowById',
        method: 'DELETE',
        path: '/api/v1/workflows/wf_trial',
        outcome: 'approved_replay',
        status: 204,
        approval_id: MOCK_DECIDED_APPROVAL_ID,
      }),
    ],
  };
}

let state = seed(Date.now());

export function resetAiDb(now = Date.now()): void {
  state = seed(now);
}

const nextId = (prefix: string) => `${prefix}_${(state.sequence++).toString(36)}`;
const iso = () => new Date().toISOString();
const words = (text: string) =>
  text
    .toLocaleLowerCase('fr')
    .normalize('NFD')
    .replace(/[̀-ͯ]/gu, '')
    .split(/[^a-z0-9]+/u)
    .filter((word) => word.length > 2);

export const aiDb = {
  // --- gateway -----------------------------------------------------------------------------
  providers: () => state.providers,
  provider: (id: string) => state.providers.find((provider) => provider.id === id),
  createProvider: (input: Record<string, unknown>): LlmProvider => {
    const provider: LlmProvider = {
      id: nextId('prv'),
      name: String(input['name'] ?? ''),
      kind: (input['kind'] as LlmProvider['kind']) ?? 'openai',
      base_url: String(input['base_url'] ?? ''),
      has_api_key: typeof input['api_key'] === 'string' && input['api_key'] !== '',
      enabled: input['enabled'] !== false,
      description: typeof input['description'] === 'string' ? input['description'] : '',
      platform: false,
      created: iso(),
      updated: iso(),
    };
    state.providers.push(provider);
    return provider;
  },
  updateProvider: (provider: LlmProvider, input: Record<string, unknown>) => {
    for (const key of ['name', 'kind', 'base_url', 'enabled', 'description'] as const)
      if (key in input) (provider as Record<string, unknown>)[key] = input[key];
    if ('api_key' in input)
      provider.has_api_key = typeof input['api_key'] === 'string' && input['api_key'] !== '';
    provider.updated = iso();
    return provider;
  },
  deleteProvider: (id: string) => {
    state.providers = state.providers.filter((provider) => provider.id !== id);
    state.models = state.models.filter((model) => model.provider_id !== id);
  },
  models: () => state.models,
  model: (id: string) => state.models.find((model) => model.id === id),
  createModel: (input: Record<string, unknown>): LlmModel => {
    const model: LlmModel = {
      id: nextId('mdl'),
      name: String(input['name'] ?? ''),
      provider_id: String(input['provider_id'] ?? ''),
      upstream_model: String(input['upstream_model'] ?? ''),
      capability: (input['capability'] as LlmModel['capability']) ?? 'chat',
      context_window: typeof input['context_window'] === 'number' ? input['context_window'] : null,
      enabled: input['enabled'] !== false,
      platform: false,
      created: iso(),
      updated: iso(),
    };
    state.models.push(model);
    return model;
  },
  updateModel: (model: LlmModel, input: Record<string, unknown>) => {
    for (const key of [
      'name',
      'provider_id',
      'upstream_model',
      'capability',
      'context_window',
      'enabled',
    ] as const)
      if (key in input) (model as Record<string, unknown>)[key] = input[key];
    model.updated = iso();
    return model;
  },
  deleteModel: (id: string) => {
    state.models = state.models.filter((model) => model.id !== id);
  },
  keys: (projectId: string | null) => state.keys.filter((key) => !projectId || key.project_id === projectId),
  createKey: (input: { project_id: string; name?: string; expires_in_days?: number }) => {
    const id = nextId('key');
    const secret = `S${Math.random().toString(36).slice(2, 14)}${Math.random().toString(36).slice(2, 14)}`;
    const key: LlmKey = {
      id,
      project_id: input.project_id,
      name: input.name ?? id,
      prefix: `gk1.energie-demo.${id}`,
      last_four: secret.slice(-4),
      created_by: CURRENT_USER.id ?? 'usr_camille',
      created: iso(),
      expires: input.expires_in_days
        ? new Date(Date.now() + input.expires_in_days * 86_400_000).toISOString()
        : null,
      revoked: null,
      last_used: null,
    };
    state.keys.push(key);
    return { ...key, key: `gk1.energie-demo.${id}.${secret}` };
  },
  revokeKey: (id: string) => {
    const key = state.keys.find((item) => item.id === id);
    if (key) key.revoked = iso();
    return key;
  },
  budgets: () => state.budgets,
  budgetView: (projectId: string) => {
    const written = state.budgets.find((budget) => budget.project_id === projectId);
    const budget = written ?? { project_id: projectId, ...PLATFORM_DEFAULT_BUDGET, updated: null };
    const now = new Date();
    const start =
      budget.period === 'month'
        ? new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), 1))
        : new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth(), now.getUTCDate()));
    const end =
      budget.period === 'month'
        ? new Date(Date.UTC(now.getUTCFullYear(), now.getUTCMonth() + 1, 1))
        : new Date(start.getTime() + 86_400_000);
    const used = projectId === MOCK_PROJECT_ID ? 1_412_380 : projectId === 'prj_reseau' ? 46_200 : 8_400;
    const reserved = projectId === MOCK_PROJECT_ID ? 3_200 : 0;
    return {
      ...budget,
      platform_default: !written,
      consumption: {
        window_start: start.toISOString(),
        window_end: end.toISOString(),
        used,
        reserved,
        remaining: Math.max(0, budget.token_limit - used - reserved),
      },
    };
  },
  saveBudget: (
    projectId: string,
    input: { period?: LlmBudget['period']; token_limit: number; pii_masking?: boolean },
  ) => {
    const budget: LlmBudget = {
      project_id: projectId,
      period: input.period ?? 'month',
      token_limit: input.token_limit,
      pii_masking: input.pii_masking !== false,
      updated: iso(),
    };
    state.budgets = [...state.budgets.filter((item) => item.project_id !== projectId), budget];
    return budget;
  },
  deleteBudget: (projectId: string) => {
    const before = state.budgets.length;
    state.budgets = state.budgets.filter((budget) => budget.project_id !== projectId);
    return state.budgets.length < before;
  },
  usages: (projectId: string | null, since: string | null, limit: number) =>
    state.usages
      .filter((usage) => !projectId || usage.project_id === projectId)
      .filter((usage) => !since || (usage.created ?? '') >= since)
      .slice(0, limit),

  // --- RAG ------------------------------------------------------------------------------------
  indexes: (projectId: string | null) =>
    state.indexes.filter((index) => !projectId || index.project_id === projectId),
  index: (id: string) => state.indexes.find((index) => index.id === id),
  createIndex: (input: Record<string, unknown>): RagIndex => {
    const index: RagIndex = {
      id: nextId('rag'),
      project_id: String(input['project_id']),
      name: String(input['name']),
      description: typeof input['description'] === 'string' ? input['description'] : '',
      embedding_model: typeof input['embedding_model'] === 'string' ? input['embedding_model'] : 'bge-m3',
      dimension: null,
      chunk_size: typeof input['chunk_size'] === 'number' ? input['chunk_size'] : 1200,
      chunk_overlap: typeof input['chunk_overlap'] === 'number' ? input['chunk_overlap'] : 150,
      backend: 'pgvector',
      document_count: 0,
      chunk_count: 0,
      created: iso(),
      updated: iso(),
    };
    state.indexes.push(index);
    return index;
  },
  deleteIndex: (id: string) => {
    state.indexes = state.indexes.filter((index) => index.id !== id);
    const gone = new Set(state.documents.filter((doc) => doc.index_id === id).map((doc) => doc.id));
    state.documents = state.documents.filter((doc) => doc.index_id !== id);
    state.chunks = state.chunks.filter((chunk) => !gone.has(chunk.document_id));
  },
  documents: (indexId: string) => state.documents.filter((doc) => doc.index_id === indexId),
  addDocument: (
    index: RagIndex,
    input: { title: string; content: string; source?: string; mime?: string; size?: number },
  ) => {
    const id = nextId('doc');
    const size = Math.max(200, index.chunk_size ?? 1200);
    const parts = input.content.match(new RegExp(`[\\s\\S]{1,${size}}`, 'gu')) ?? [input.content];
    const document: RagDocument = {
      id,
      index_id: index.id,
      title: input.title,
      ...(input.source ? { source: input.source } : {}),
      mime_type: input.mime ?? 'text/plain',
      size_bytes: input.size ?? input.content.length,
      chunk_count: parts.length,
      metadata: {},
      created: iso(),
    };
    state.documents.push(document);
    parts.forEach((content, ordinal) =>
      state.chunks.push({ id: `${id}_c${ordinal}`, document_id: id, ordinal, content }),
    );
    index.document_count = (index.document_count ?? 0) + 1;
    index.chunk_count = (index.chunk_count ?? 0) + parts.length;
    index.dimension ??= 1024;
    index.updated = iso();
    return document;
  },
  deleteDocument: (index: RagIndex, documentId: string) => {
    const document = state.documents.find((doc) => doc.id === documentId && doc.index_id === index.id);
    if (!document) return false;
    state.documents = state.documents.filter((doc) => doc.id !== documentId);
    state.chunks = state.chunks.filter((chunk) => chunk.document_id !== documentId);
    index.document_count = Math.max(0, (index.document_count ?? 1) - 1);
    index.chunk_count = Math.max(0, (index.chunk_count ?? 0) - (document.chunk_count ?? 0));
    return true;
  },
  /** Demonstration "cosine" similarity: word overlap, deterministic. */
  search: (indexId: string, query: string, topK: number): RagHit[] => {
    const wanted = new Set(words(query));
    const docs = new Map(
      state.documents.filter((doc) => doc.index_id === indexId).map((doc) => [doc.id, doc]),
    );
    return state.chunks
      .filter((chunk) => docs.has(chunk.document_id))
      .map((chunk) => {
        const have = words(chunk.content);
        const common = have.filter((word) => wanted.has(word)).length;
        const score =
          common === 0 ? 0.1 : Math.min(0.97, 0.35 + common / Math.max(4, have.length) + common * 0.05);
        const doc = docs.get(chunk.document_id);
        return {
          chunk_id: chunk.id,
          document_id: chunk.document_id,
          title: doc?.title ?? '',
          ...(doc?.source ? { source: doc.source } : {}),
          ordinal: chunk.ordinal,
          content: chunk.content,
          score: Math.round(score * 1000) / 1000,
        };
      })
      .sort((a, b) => b.score - a.score)
      .slice(0, topK);
  },

  // --- agents ---------------------------------------------------------------------------------
  policies: () => state.policies,
  policy: (id: string) => state.policies.find((policy) => policy.id === id),
  createPolicy: (input: Record<string, unknown>): AgentPolicy => {
    const policy: AgentPolicy = {
      id: nextId('pol'),
      principal_id: String(input['principal_id']),
      name:
        typeof input['name'] === 'string' && input['name'] ? input['name'] : String(input['principal_id']),
      description: typeof input['description'] === 'string' ? input['description'] : null,
      allowed_operations: (input['allowed_operations'] as string[] | null) ?? null,
      allowed_projects: (input['allowed_projects'] as string[] | null) ?? null,
      max_requests_per_hour: (input['max_requests_per_hour'] as number | null) ?? null,
      active_hours: (input['active_hours'] as AgentPolicy['active_hours']) ?? null,
      approval_operations: (input['approval_operations'] as string[] | null) ?? null,
      compute_limits: (input['compute_limits'] as AgentPolicy['compute_limits']) ?? null,
      revoked: null,
      revoked_by: null,
      revoked_reason: null,
      created_by: CURRENT_USER.id ?? 'usr_camille',
      created: iso(),
      updated: iso(),
    };
    state.policies.push(policy);
    return policy;
  },
  updatePolicy: (policy: AgentPolicy, input: Record<string, unknown>) => {
    for (const key of [
      'name',
      'description',
      'allowed_operations',
      'allowed_projects',
      'max_requests_per_hour',
      'active_hours',
      'approval_operations',
      'compute_limits',
    ] as const)
      if (key in input) (policy as Record<string, unknown>)[key] = input[key] ?? null;
    policy.updated = iso();
    return policy;
  },
  deletePolicy: (id: string) => {
    const before = state.policies.length;
    state.policies = state.policies.filter((policy) => policy.id !== id);
    return state.policies.length < before;
  },
  revoke: (policy: AgentPolicy, reason: string) => {
    policy.revoked = iso();
    policy.revoked_by = CURRENT_USER.id ?? 'usr_camille';
    policy.revoked_reason = reason;
    policy.updated = iso();
    return policy;
  },
  restore: (policy: AgentPolicy) => {
    policy.revoked = null;
    policy.revoked_by = null;
    policy.revoked_reason = null;
    policy.updated = iso();
    return policy;
  },
  agents: (): AgentSummary[] => {
    const hourAgo = new Date(Date.now() - 3_600_000).toISOString();
    const principals = new Set([
      ...state.policies.map((policy) => policy.principal_id),
      ...state.events.map((event) => event.principal_id ?? ''),
      'notebook-sync',
    ]);
    return [...principals].filter(Boolean).map((principal) => {
      const policy = state.policies.find((item) => item.principal_id === principal) ?? null;
      const events = state.events.filter((event) => event.principal_id === principal);
      const recent = events.filter((event) => (event.created ?? '') >= hourAgo);
      return {
        principal_id: principal,
        name: policy?.name ?? principal,
        governed: policy !== null,
        revoked: Boolean(policy?.revoked),
        policy,
        last_seen:
          events
            .map((event) => event.created ?? '')
            .sort()
            .at(-1) ??
          (principal === 'notebook-sync' ? new Date(state.now - 5 * 3_600_000).toISOString() : null),
        calls_last_hour: recent.length,
        denied_last_hour: recent.filter((event) => event.outcome === 'denied').length,
        pending_approvals: state.approvals.filter(
          (approval) => approval.principal_id === principal && approval.status === 'pending',
        ).length,
      };
    });
  },
  approvals: (status: string | null, projectId: string | null) =>
    state.approvals
      .filter((approval) => !status || approval.status === status)
      .filter((approval) => !projectId || approval.project_id === projectId)
      .map(({ body: _body, content_type: _type, ...rest }) => rest),
  approval: (id: string) => state.approvals.find((approval) => approval.id === id),
  decide: (approval: AgentApproval, decision: 'approved' | 'rejected', comment: string | undefined) => {
    approval.status = decision;
    approval.decided_by = CURRENT_USER.id ?? 'usr_camille';
    approval.decided_at = iso();
    approval.comment = comment ?? null;
    return approval;
  },
  events: (principalId: string | null, projectId: string | null, since: string | null, limit: number) =>
    state.events
      .filter((event) => !principalId || event.principal_id === principalId)
      .filter((event) => !projectId || event.project_id === projectId)
      .filter((event) => !since || (event.created ?? '') >= since)
      .sort((a, b) => (b.created ?? '').localeCompare(a.created ?? ''))
      .slice(0, limit),
  /** A "live" call of the demo agent, added to the log (the SSE stream pushes it). */
  liveEvent: (projectId: string | null, n: number): AgentEvent => {
    const calls: Partial<AgentEvent>[] = [
      { operation_id: 'getJobById', method: 'GET', path: '/api/v1/jobs/job_8f2c' },
      { operation_id: 'findRunsByJobId', method: 'GET', path: '/api/v1/jobs/job_8f2c/runs' },
      { operation_id: 'createRunForJob', method: 'POST', path: '/api/v1/jobs/job_8f2c/runs', status: 201 },
      {
        operation_id: 'deleteSecretById',
        method: 'DELETE',
        path: '/api/v1/secrets/sec_s3',
        outcome: 'denied',
        status: 403,
        reason: 'deleteSecretById outside the allowed operations',
      },
    ];
    const event: AgentEvent = {
      id: nextId('evt'),
      principal_id: 'agent-mcp',
      policy_id: MOCK_POLICY_ID,
      operation_id: 'findJobsByProjectId',
      method: 'GET',
      path: `/api/v1/projects/${MOCK_PROJECT_ID}/jobs`,
      project_id: projectId ?? MOCK_PROJECT_ID,
      outcome: 'allowed',
      status: 200,
      reason: null,
      approval_id: null,
      created: iso(),
      ...calls[n % calls.length],
    };
    state.events.push(event);
    return event;
  },
};
