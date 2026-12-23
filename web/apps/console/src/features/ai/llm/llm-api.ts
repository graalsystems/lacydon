// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * LLM gateway (ADR 0080 §2) — tag `llm` of `merged.yaml`. Local typed calls on the contract,
 * like the rest of the console: the orval client (`packages/api/src/generated/llm`) is gitignored and
 * is not exported by `@graal/api` (same decision as `src/api/contract.ts`).
 *
 * The backend's `ai` context returns everything as `application/json`, with no `Accept` or
 * `Content-Type` predicate (`AiRestApiConfiguration`): the mutator's default `Accept` is fine, and
 * bodies are sent as `application/json` (no `resource`).
 *
 * Permissions (contract descriptions): `/llm/admin` on the tenant for providers,
 * models, written budgets and the complete log; `/llm/admin` on the PROJECT for its keys;
 * `/llm/read` on the project for its budget and log.
 *
 * Writes: the contract only has `PUT`s where "the fields present are replaced". The console
 * therefore sends ONLY the modified fields (`partialFromPatch`, `ai-forms.ts`) — never the whole object.
 */
export const LLM_PROVIDER_KINDS = ['openai', 'ollama', 'vllm', 'llamacpp', 'tgi'] as const;
export type LlmProviderKind = (typeof LLM_PROVIDER_KINDS)[number];
export const LLM_CAPABILITIES = ['chat', 'embedding'] as const;
export type LlmCapability = (typeof LLM_CAPABILITIES)[number];
export const BUDGET_PERIODS = ['day', 'month'] as const;
export type BudgetPeriod = (typeof BUDGET_PERIODS)[number];

/** `LlmProvider` schema: the API key is NEVER returned, only `has_api_key`. */
export type LlmProvider = {
  id: string;
  name: string;
  kind: LlmProviderKind;
  base_url: string;
  has_api_key?: boolean;
  enabled?: boolean;
  description?: string;
  platform?: boolean;
  created?: string;
  updated?: string;
};
/** `LlmProviderInput` schema (`api_key: null` removes the key). */
export type LlmProviderInput = {
  name?: string;
  kind?: LlmProviderKind;
  base_url?: string;
  api_key?: string | null;
  enabled?: boolean;
  description?: string;
};
export type LlmProviderCheck = { reachable?: boolean; models?: string[]; error?: string };

export type LlmModel = {
  id: string;
  name: string;
  provider_id: string;
  upstream_model: string;
  capability: LlmCapability;
  context_window?: number | null;
  enabled?: boolean;
  platform?: boolean;
  created?: string;
  updated?: string;
};
export type LlmModelInput = {
  name?: string;
  provider_id?: string;
  upstream_model?: string;
  capability?: LlmCapability;
  context_window?: number;
  enabled?: boolean;
};

/** `LlmKey` schema: `prefix` and `last_four`, never the key. */
export type LlmKey = {
  id: string;
  project_id: string;
  name?: string;
  prefix?: string;
  last_four?: string;
  created_by?: string;
  created?: string;
  expires?: string | null;
  revoked?: string | null;
  last_used?: string | null;
};
/** `LlmKeyCreated` schema: the key, returned ONCE, in `key`. */
export type LlmKeyCreated = LlmKey & { key?: string };
export type LlmKeyInput = { project_id: string; name?: string; expires_in_days?: number };

export type LlmBudget = {
  project_id: string;
  period: BudgetPeriod;
  token_limit: number;
  pii_masking?: boolean;
  updated?: string | null;
};
export type LlmBudgetConsumption = {
  window_start?: string;
  window_end?: string;
  used?: number;
  reserved?: number;
  remaining?: number;
};
/** `LlmBudgetView` schema: the budget (or the platform default) and its current window. */
export type LlmBudgetView = LlmBudget & { platform_default?: boolean; consumption?: LlmBudgetConsumption };
export type LlmBudgetInput = { period?: BudgetPeriod; token_limit: number; pii_masking?: boolean };

/** `LlmUsage` schema: the METADATA of a call — never its content. */
export type LlmUsage = {
  id: string;
  project_id: string;
  key_id?: string | null;
  principal_type?: string;
  principal_id?: string;
  model: string;
  operation: string;
  prompt_tokens?: number;
  completion_tokens?: number;
  total_tokens?: number;
  latency_ms?: number;
  status: number;
  error_code?: string | null;
  pii_masked?: number;
  created?: string;
};
export type LlmUsageFilter = { projectId?: string | undefined; since?: string | undefined; limit?: number };

/** Token usage (`LlmTokenUsage`), common to the assistants' responses. */
export type LlmTokenUsage = { prompt_tokens?: number; completion_tokens?: number; total_tokens?: number };

const enc = encodeURIComponent;

// --- suppliers -----------------------------------------------------------------------------
export const listLlmProviders = (signal?: AbortSignal) =>
  apiFetch<LlmProvider[]>({ url: '/llm/providers', method: 'GET', signal });
export const getLlmProvider = (id: string, signal?: AbortSignal) =>
  apiFetch<LlmProvider>({ url: `/llm/providers/${enc(id)}`, method: 'GET', signal });
export const createLlmProvider = (input: LlmProviderInput) =>
  apiFetch<LlmProvider>({ url: '/llm/providers', method: 'POST', data: input });
export const updateLlmProvider = (id: string, input: LlmProviderInput) =>
  apiFetch<LlmProvider>({ url: `/llm/providers/${enc(id)}`, method: 'PUT', data: input });
export const deleteLlmProvider = (id: string) =>
  apiFetch<void>({ url: `/llm/providers/${enc(id)}`, method: 'DELETE' });
/** `POST /llm/providers/{id}/check`: the server calls the provider's `GET /models`. */
export const checkLlmProvider = (id: string) =>
  apiFetch<LlmProviderCheck>({ url: `/llm/providers/${enc(id)}/check`, method: 'POST' });

// --- models -----------------------------------------------------------------------------------
export const listLlmModels = (signal?: AbortSignal) =>
  apiFetch<LlmModel[]>({ url: '/llm/models', method: 'GET', signal });
export const getLlmModel = (id: string, signal?: AbortSignal) =>
  apiFetch<LlmModel>({ url: `/llm/models/${enc(id)}`, method: 'GET', signal });
export const createLlmModel = (input: LlmModelInput) =>
  apiFetch<LlmModel>({ url: '/llm/models', method: 'POST', data: input });
export const updateLlmModel = (id: string, input: LlmModelInput) =>
  apiFetch<LlmModel>({ url: `/llm/models/${enc(id)}`, method: 'PUT', data: input });
export const deleteLlmModel = (id: string) =>
  apiFetch<void>({ url: `/llm/models/${enc(id)}`, method: 'DELETE' });

/**
 * `GET /llm/v1/models` (`listLlmModels` in the contract): the models callable through the gateway, by the name to
 * put in `model`. Unlike `GET /llm/models`, it does not require `/llm/admin`: it is what
 * feeds the model choice of a workflow step (ADR 0102).
 */
export type GatewayModel = { id?: string; object?: string; owned_by?: string; capability?: LlmCapability };
export const listGatewayModels = (signal?: AbortSignal) =>
  apiFetch<{ object?: string; data?: GatewayModel[] }>({
    url: '/llm/v1/models',
    method: 'GET',
    headers: { Accept: 'application/json' },
    signal,
  }).then((list) => list.data ?? []);

// --- project keys -----------------------------------------------------------------------------
export const listLlmKeys = (projectId: string, signal?: AbortSignal) =>
  apiFetch<LlmKey[]>({ url: '/llm/keys', method: 'GET', params: { project_id: projectId }, signal });
/** The response carries the key IN CLEAR TEXT: it must not enter any cache (see `key-reveal.tsx`). */
export const createLlmKey = (input: LlmKeyInput) =>
  apiFetch<LlmKeyCreated>({ url: '/llm/keys', method: 'POST', data: input });
export const revokeLlmKey = (id: string) => apiFetch<void>({ url: `/llm/keys/${enc(id)}`, method: 'DELETE' });

// --- budgets ----------------------------------------------------------------------------------
export const listLlmBudgets = (signal?: AbortSignal) =>
  apiFetch<LlmBudget[]>({ url: '/llm/budgets', method: 'GET', signal });
export const getLlmBudget = (projectId: string, signal?: AbortSignal) =>
  apiFetch<LlmBudgetView>({ url: `/llm/budgets/${enc(projectId)}`, method: 'GET', signal });
export const saveLlmBudget = (projectId: string, input: LlmBudgetInput) =>
  apiFetch<LlmBudgetView>({ url: `/llm/budgets/${enc(projectId)}`, method: 'PUT', data: input });
/** Remove the written budget: the project goes back to the platform's default cap. */
export const deleteLlmBudget = (projectId: string) =>
  apiFetch<void>({ url: `/llm/budgets/${enc(projectId)}`, method: 'DELETE' });

// --- journal ----------------------------------------------------------------------------------
export const listLlmUsages = (filter: LlmUsageFilter, signal?: AbortSignal) =>
  apiFetch<LlmUsage[]>({
    url: '/llm/usages',
    method: 'GET',
    params: { project_id: filter.projectId, since: filter.since, limit: filter.limit ?? 200 },
    signal,
  });

// --- cache ------------------------------------------------------------------------------------
export const llmKeys = {
  all: (tenant: string) => [tenant, 'llm'] as const,
  providers: (tenant: string) => [tenant, 'llm', 'providers'] as const,
  provider: (tenant: string, id: string) => [tenant, 'llm', 'providers', id] as const,
  models: (tenant: string) => [tenant, 'llm', 'models'] as const,
  model: (tenant: string, id: string) => [tenant, 'llm', 'models', id] as const,
  gatewayModels: (tenant: string) => [tenant, 'llm', 'gateway-models'] as const,
  keys: (tenant: string, projectId: string) => [tenant, 'llm', 'keys', projectId] as const,
  budgets: (tenant: string) => [tenant, 'llm', 'budgets'] as const,
  budget: (tenant: string, projectId: string) => [tenant, 'llm', 'budgets', projectId] as const,
  usages: (tenant: string, filter: LlmUsageFilter) =>
    [tenant, 'llm', 'usages', filter.projectId ?? '', filter.since ?? '', filter.limit ?? 200] as const,
};

export const llmProvidersQuery = (tenant: string) =>
  queryOptions({ queryKey: llmKeys.providers(tenant), queryFn: ({ signal }) => listLlmProviders(signal) });
export const llmProviderQuery = (tenant: string, id: string) =>
  queryOptions({
    queryKey: llmKeys.provider(tenant, id),
    queryFn: ({ signal }) => getLlmProvider(id, signal),
  });
export const llmModelsQuery = (tenant: string) =>
  queryOptions({ queryKey: llmKeys.models(tenant), queryFn: ({ signal }) => listLlmModels(signal) });
export const gatewayModelsQuery = (tenant: string) =>
  queryOptions({
    queryKey: llmKeys.gatewayModels(tenant),
    queryFn: ({ signal }) => listGatewayModels(signal),
    staleTime: 5 * 60_000,
  });
export const llmModelQuery = (tenant: string, id: string) =>
  queryOptions({ queryKey: llmKeys.model(tenant, id), queryFn: ({ signal }) => getLlmModel(id, signal) });
export const llmKeysQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: llmKeys.keys(tenant, projectId),
    queryFn: ({ signal }) => listLlmKeys(projectId, signal),
  });
export const llmBudgetsQuery = (tenant: string) =>
  queryOptions({ queryKey: llmKeys.budgets(tenant), queryFn: ({ signal }) => listLlmBudgets(signal) });
export const llmBudgetQuery = (tenant: string, projectId: string) =>
  queryOptions({
    queryKey: llmKeys.budget(tenant, projectId),
    queryFn: ({ signal }) => getLlmBudget(projectId, signal),
  });
export const llmUsagesQuery = (tenant: string, filter: LlmUsageFilter) =>
  queryOptions({
    queryKey: llmKeys.usages(tenant, filter),
    queryFn: ({ signal }) => listLlmUsages(filter, signal),
  });
