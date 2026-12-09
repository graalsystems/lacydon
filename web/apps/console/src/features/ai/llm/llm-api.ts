// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import { queryOptions } from '@tanstack/react-query';

/**
 * Passerelle LLM (ADR 0080 §2) — tag `llm` de `merged.yaml`. Appels typés locaux sur le contrat,
 * comme le reste de la console : le client orval (`packages/api/src/generated/llm`) est gitignoré et
 * n'est pas exporté par `@graal/api` (même décision que `src/api/contract.ts`).
 *
 * Le contexte `ai` du backend rend tout en `application/json`, sans prédicat d'`Accept` ni de
 * `Content-Type` (`AiRestApiConfiguration`) : l'`Accept` par défaut du mutator convient, et les
 * corps partent en `application/json` (aucune `resource`).
 *
 * Droits (descriptions du contrat) : `/llm/admin` sur le locataire pour les fournisseurs, les
 * modèles, les budgets écrits et le journal complet ; `/llm/admin` sur le PROJET pour ses clés ;
 * `/llm/read` sur le projet pour son budget et son journal.
 *
 * Écritures : le contrat n'a que des `PUT` où « les champs présents sont remplacés ». La console
 * n'envoie donc QUE les champs modifiés (`partialFromPatch`, `ai-forms.ts`) — jamais l'objet entier.
 */
export const LLM_PROVIDER_KINDS = ['openai', 'ollama', 'vllm', 'llamacpp', 'tgi'] as const;
export type LlmProviderKind = (typeof LLM_PROVIDER_KINDS)[number];
export const LLM_CAPABILITIES = ['chat', 'embedding'] as const;
export type LlmCapability = (typeof LLM_CAPABILITIES)[number];
export const BUDGET_PERIODS = ['day', 'month'] as const;
export type BudgetPeriod = (typeof BUDGET_PERIODS)[number];

/** Schéma `LlmProvider` : la clé d'API n'est JAMAIS rendue, seulement `has_api_key`. */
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
/** Schéma `LlmProviderInput` (`api_key: null` retire la clé). */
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

/** Schéma `LlmKey` : `prefix` et `last_four`, jamais la clé. */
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
/** Schéma `LlmKeyCreated` : la clé, rendue UNE fois, dans `key`. */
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
/** Schéma `LlmBudgetView` : le budget (ou le défaut de la plateforme) et sa fenêtre courante. */
export type LlmBudgetView = LlmBudget & { platform_default?: boolean; consumption?: LlmBudgetConsumption };
export type LlmBudgetInput = { period?: BudgetPeriod; token_limit: number; pii_masking?: boolean };

/** Schéma `LlmUsage` : les MÉTADONNÉES d'un appel — jamais son contenu. */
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

/** Usage du jeton (`LlmTokenUsage`), commun aux réponses des assistants. */
export type LlmTokenUsage = { prompt_tokens?: number; completion_tokens?: number; total_tokens?: number };

const enc = encodeURIComponent;

// --- fournisseurs -----------------------------------------------------------------------------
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
/** `POST /llm/providers/{id}/check` : le serveur appelle `GET /models` du fournisseur. */
export const checkLlmProvider = (id: string) =>
  apiFetch<LlmProviderCheck>({ url: `/llm/providers/${enc(id)}/check`, method: 'POST' });

// --- modèles ----------------------------------------------------------------------------------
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
 * `GET /llm/v1/models` (`listLlmModels` au contrat) : les modèles appelables par la passerelle, par le nom à
 * mettre dans `model`. Contrairement à `GET /llm/models`, elle n'exige pas `/llm/admin` : c'est elle qui
 * alimente le choix du modèle d'une étape de workflow (ADR 0102).
 */
export type GatewayModel = { id?: string; object?: string; owned_by?: string; capability?: LlmCapability };
export const listGatewayModels = (signal?: AbortSignal) =>
  apiFetch<{ object?: string; data?: GatewayModel[] }>({
    url: '/llm/v1/models',
    method: 'GET',
    headers: { Accept: 'application/json' },
    signal,
  }).then((list) => list.data ?? []);

// --- clés d'un projet -------------------------------------------------------------------------
export const listLlmKeys = (projectId: string, signal?: AbortSignal) =>
  apiFetch<LlmKey[]>({ url: '/llm/keys', method: 'GET', params: { project_id: projectId }, signal });
/** La réponse porte la clé EN CLAIR : elle ne doit entrer dans aucun cache (voir `key-reveal.tsx`). */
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
/** Retirer le budget écrit : le projet repasse au plafond par défaut de la plateforme. */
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
