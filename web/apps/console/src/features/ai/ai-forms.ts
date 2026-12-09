// SPDX-License-Identifier: Apache-2.0
import type { JsonPatchOperation } from '@graal/api';
import type { TFunction } from 'i18next';
import { z } from 'zod';
import type { FieldOption, FieldSpec, FormValues } from '@/components/patterns';
import { optionalText, requiredText, text } from '@/features/admin/shared/form-helpers';
import type { AgentPolicy, AgentPolicyInput } from './agents/agents-api';
import { CODE_LANGUAGES, CODE_MODES, PIPELINE_LANGUAGES, type CodeAssistInput } from './assist/assist-api';
import {
  BUDGET_PERIODS,
  LLM_CAPABILITIES,
  LLM_PROVIDER_KINDS,
  type LlmBudgetInput,
  type LlmBudgetView,
  type LlmModel,
  type LlmModelInput,
  type LlmProvider,
  type LlmProviderInput,
} from './llm/llm-api';
import type { RagIndexInput, RagTableInput, RagTextInput } from './rag/rag-api';

/**
 * Formulaires de l'aire IA (lot L08). Purs : schémas zod, `FieldSpec` et codage vers le contrat,
 * testés par `ai-forms.test.ts`. Les messages génériques sont des clés de `patterns.form.errors`
 * (`required`, `invalid`, `tooLong`).
 *
 * Édition : le contrat n'a que des `PUT` partiels (« fields present are replaced »). Le formulaire
 * produit l'objet complet, `ResourceForm` en tire un JSON Patch (`toJsonPatch`), et
 * `partialFromPatch` le ramène aux SEULES clés de premier niveau touchées — c'est ce qui part.
 */

// --- outils -----------------------------------------------------------------------------------

/**
 * JSON Patch → corps d'un `PUT` partiel : chaque clé de premier niveau touchée par une opération
 * part avec sa NOUVELLE valeur entière (`next[clé]`), une clé retirée part à `null`.
 */
export function partialFromPatch(
  operations: readonly JsonPatchOperation[],
  next: Record<string, unknown>,
): Record<string, unknown> {
  const out: Record<string, unknown> = {};
  for (const operation of operations) {
    const key = operation.path.split('/')[1]?.replace(/~1/gu, '/').replace(/~0/gu, '~');
    if (!key) continue;
    out[key] = key in next && next[key] !== undefined ? next[key] : null;
  }
  return out;
}

/** Une liste saisie (`list`) sans ses lignes vides ni ses espaces. */
export const cleanList = (value: unknown): string[] =>
  Array.isArray(value) ? value.map((item) => text(item)).filter((item) => item !== '') : [];

const integer = (min: number, max: number, required = false) =>
  z
    .unknown()
    .refine((value) => !required || (value !== undefined && value !== null && value !== ''), 'required')
    .refine(
      (value) =>
        value === undefined ||
        value === null ||
        value === '' ||
        (typeof value === 'number' && Number.isInteger(value) && value >= min && value <= max),
      'invalid',
    );
const asNumber = (value: unknown): number | undefined =>
  typeof value === 'number' && Number.isFinite(value) ? value : undefined;
const choice = (choices: readonly string[]) =>
  z.custom<string>((value) => typeof value === 'string' && choices.includes(value), 'required');
const options = <V extends string>(values: readonly V[], label: (value: V) => string): FieldOption[] =>
  values.map((value) => ({ value, label: label(value) }));

// --- fournisseur ------------------------------------------------------------------------------

export const providerSchema = (t: TFunction) =>
  z.object({
    name: requiredText(),
    kind: choice(LLM_PROVIDER_KINDS),
    baseUrl: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => /^https?:\/\/\S+$/u.test(text(value)), t('ai.llm.providers.errors.baseUrl')),
    apiKey: z.unknown().optional(),
    removeApiKey: z.unknown().optional(),
    enabled: z.unknown().optional(),
    description: optionalText(),
  });

export function providerFields(t: TFunction, mode: 'create' | 'edit', hasKey = false): FieldSpec[] {
  return [
    { name: 'name', kind: 'text', label: t('ai.llm.providers.fields.name'), required: true },
    {
      name: 'kind',
      kind: 'select',
      label: t('ai.llm.providers.fields.kind'),
      required: true,
      options: options(LLM_PROVIDER_KINDS, (kind) => t(`ai.llm.providers.kinds.${kind}`)),
    },
    {
      name: 'baseUrl',
      kind: 'text',
      label: t('ai.llm.providers.fields.baseUrl'),
      description: t('ai.llm.providers.fields.baseUrlHelp'),
      placeholder: 'http://vllm.interne:8000/v1',
      required: true,
      wide: true,
    },
    {
      name: 'apiKey',
      kind: 'secret',
      label: t('ai.llm.providers.fields.apiKey'),
      description:
        mode === 'edit' && hasKey
          ? t('ai.llm.providers.fields.apiKeyKeep')
          : t('ai.llm.providers.fields.apiKeyHelp'),
      wide: true,
      visibleWhen: (values) => values['removeApiKey'] !== true,
    },
    ...(mode === 'edit' && hasKey
      ? [
          {
            name: 'removeApiKey',
            kind: 'switch',
            label: t('ai.llm.providers.fields.removeApiKey'),
          } as FieldSpec,
        ]
      : []),
    { name: 'enabled', kind: 'switch', label: t('ai.llm.providers.fields.enabled') },
    {
      name: 'description',
      kind: 'textarea',
      label: t('ai.llm.providers.fields.description'),
      rows: 2,
      wide: true,
    },
  ];
}

export const providerDefaults = (): FormValues => ({
  name: '',
  kind: 'vllm',
  baseUrl: '',
  apiKey: '',
  removeApiKey: false,
  enabled: true,
  description: '',
});

export const providerValuesOf = (provider: LlmProvider): FormValues => ({
  name: provider.name,
  kind: provider.kind,
  baseUrl: provider.base_url,
  apiKey: '',
  removeApiKey: false,
  enabled: provider.enabled !== false,
  description: provider.description ?? '',
});

/** Création : la clé n'est envoyée que si elle est saisie — et n'est JAMAIS rognée. */
export function toProviderPayload(values: FormValues): LlmProviderInput {
  const apiKey = typeof values['apiKey'] === 'string' ? values['apiKey'] : '';
  const description = text(values['description']);
  return {
    name: text(values['name']),
    kind: values['kind'] as LlmProviderInput['kind'],
    base_url: text(values['baseUrl']),
    enabled: values['enabled'] !== false,
    ...(apiKey ? { api_key: apiKey } : {}),
    ...(description ? { description } : {}),
  };
}

/**
 * Édition : l'objet complet comparé au fournisseur lu. `api_key` n'y figure que pour un geste
 * explicite (nouvelle clé saisie, ou « retirer la clé » → `null`) : sinon la clé scellée reste.
 */
export function toProviderEdit(provider: LlmProvider, values: FormValues): Record<string, unknown> {
  const apiKey = typeof values['apiKey'] === 'string' ? values['apiKey'] : '';
  return {
    ...provider,
    name: text(values['name']),
    kind: values['kind'],
    base_url: text(values['baseUrl']),
    enabled: values['enabled'] !== false,
    description: text(values['description']),
    ...(values['removeApiKey'] === true ? { api_key: null } : apiKey ? { api_key: apiKey } : {}),
  };
}

// --- modèle -----------------------------------------------------------------------------------

export const modelSchema = () =>
  z.object({
    name: requiredText(),
    providerId: z.custom<string>((value) => text(value) !== '', 'required'),
    upstreamModel: requiredText(255),
    capability: choice(LLM_CAPABILITIES),
    contextWindow: integer(1, 10_000_000),
    enabled: z.unknown().optional(),
  });

export function modelFields(t: TFunction, providers: readonly LlmProvider[]): FieldSpec[] {
  return [
    {
      name: 'name',
      kind: 'text',
      label: t('ai.llm.models.fields.name'),
      description: t('ai.llm.models.fields.nameHelp'),
      required: true,
    },
    {
      name: 'capability',
      kind: 'select',
      label: t('ai.llm.models.fields.capability'),
      required: true,
      options: options(LLM_CAPABILITIES, (value) => t(`ai.llm.models.capabilities.${value}`)),
    },
    {
      name: 'providerId',
      kind: 'select',
      label: t('ai.llm.models.fields.provider'),
      required: true,
      options: providers.map((provider) => ({ value: provider.id, label: provider.name })),
    },
    {
      name: 'upstreamModel',
      kind: 'text',
      label: t('ai.llm.models.fields.upstreamModel'),
      description: t('ai.llm.models.fields.upstreamModelHelp'),
      placeholder: 'mistralai/Mistral-Small-3.2-24B-Instruct-2506',
      required: true,
      wide: true,
    },
    { name: 'contextWindow', kind: 'number', label: t('ai.llm.models.fields.contextWindow'), min: 1 },
    { name: 'enabled', kind: 'switch', label: t('ai.llm.models.fields.enabled') },
  ];
}

export const modelDefaults = (providerId = ''): FormValues => ({
  name: '',
  providerId,
  upstreamModel: '',
  capability: 'chat',
  contextWindow: undefined,
  enabled: true,
});

export const modelValuesOf = (model: LlmModel): FormValues => ({
  name: model.name,
  providerId: model.provider_id,
  upstreamModel: model.upstream_model,
  capability: model.capability,
  contextWindow: model.context_window ?? undefined,
  enabled: model.enabled !== false,
});

export function toModelPayload(values: FormValues): LlmModelInput {
  const contextWindow = asNumber(values['contextWindow']);
  return {
    name: text(values['name']),
    provider_id: text(values['providerId']),
    upstream_model: text(values['upstreamModel']),
    capability: values['capability'] as LlmModelInput['capability'],
    enabled: values['enabled'] !== false,
    ...(contextWindow === undefined ? {} : { context_window: contextWindow }),
  };
}

export const toModelEdit = (model: LlmModel, values: FormValues): Record<string, unknown> => {
  const payload = toModelPayload(values);
  const next: Record<string, unknown> = { ...model, ...payload };
  if (payload.context_window === undefined) delete next['context_window'];
  return next;
};

// --- budget -----------------------------------------------------------------------------------

export const budgetSchema = () =>
  z.object({
    period: choice(BUDGET_PERIODS),
    tokenLimit: integer(0, 1_000_000_000_000, true),
    piiMasking: z.unknown().optional(),
  });

export const budgetFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'period',
    kind: 'select',
    label: t('ai.llm.budgets.fields.period'),
    required: true,
    options: options(BUDGET_PERIODS, (value) => t(`ai.llm.budgets.periods.${value}`)),
  },
  {
    name: 'tokenLimit',
    kind: 'number',
    label: t('ai.llm.budgets.fields.tokenLimit'),
    description: t('ai.llm.budgets.fields.tokenLimitHelp'),
    required: true,
    min: 0,
  },
  {
    name: 'piiMasking',
    kind: 'switch',
    label: t('ai.llm.budgets.fields.piiMasking'),
    description: t('ai.llm.budgets.fields.piiMaskingHelp'),
    wide: true,
  },
];

export const budgetValuesOf = (budget: LlmBudgetView | undefined): FormValues => ({
  period: budget?.period ?? 'month',
  tokenLimit: budget?.token_limit ?? undefined,
  piiMasking: budget?.pii_masking !== false,
});

export const toBudgetPayload = (values: FormValues): LlmBudgetInput => ({
  period: values['period'] as LlmBudgetInput['period'],
  token_limit: asNumber(values['tokenLimit']) ?? 0,
  pii_masking: values['piiMasking'] === true,
});

// --- clé d'un projet --------------------------------------------------------------------------

export const keySchema = () => z.object({ name: requiredText(), expiresInDays: integer(1, 3650) });

export const keyFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'name',
    kind: 'text',
    label: t('ai.keys.fields.name'),
    description: t('ai.keys.fields.nameHelp'),
    required: true,
  },
  {
    name: 'expiresInDays',
    kind: 'number',
    label: t('ai.keys.fields.expiresInDays'),
    description: t('ai.keys.fields.expiresInDaysHelp'),
    min: 1,
    max: 3650,
  },
];

export const keyDefaults = (): FormValues => ({ name: '', expiresInDays: 90 });

export function toKeyPayload(projectId: string, values: FormValues) {
  const days = asNumber(values['expiresInDays']);
  return {
    project_id: projectId,
    name: text(values['name']),
    ...(days === undefined ? {} : { expires_in_days: days }),
  };
}

// --- index documentaire -----------------------------------------------------------------------

export const indexSchema = () =>
  z.object({
    name: requiredText(),
    description: optionalText(),
    embeddingModel: optionalText(128),
    chunkSize: integer(200, 8000),
    chunkOverlap: integer(0, 2000),
  });

export const indexFields = (t: TFunction): FieldSpec[] => [
  { name: 'name', kind: 'text', label: t('ai.rag.fields.name'), required: true },
  {
    name: 'embeddingModel',
    kind: 'text',
    label: t('ai.rag.fields.embeddingModel'),
    description: t('ai.rag.fields.embeddingModelHelp'),
    placeholder: 'bge-m3',
  },
  { name: 'description', kind: 'textarea', label: t('ai.rag.fields.description'), rows: 2, wide: true },
  {
    name: 'chunkSize',
    kind: 'number',
    label: t('ai.rag.fields.chunkSize'),
    description: t('ai.rag.fields.chunkSizeHelp'),
    min: 200,
    max: 8000,
  },
  {
    name: 'chunkOverlap',
    kind: 'number',
    label: t('ai.rag.fields.chunkOverlap'),
    min: 0,
    max: 2000,
  },
];

export const indexDefaults = (): FormValues => ({
  name: '',
  description: '',
  embeddingModel: '',
  chunkSize: 1200,
  chunkOverlap: 150,
});

export function toIndexPayload(projectId: string, values: FormValues): RagIndexInput {
  const description = text(values['description']);
  const model = text(values['embeddingModel']);
  const size = asNumber(values['chunkSize']);
  const overlap = asNumber(values['chunkOverlap']);
  return {
    project_id: projectId,
    name: text(values['name']),
    ...(description ? { description } : {}),
    ...(model ? { embedding_model: model } : {}),
    ...(size === undefined ? {} : { chunk_size: size }),
    ...(overlap === undefined ? {} : { chunk_overlap: overlap }),
  };
}

export const textDocumentSchema = () =>
  z.object({
    title: requiredText(255),
    content: z.custom<string>((value) => text(value) !== '', 'required'),
    source: optionalText(1024),
  });

export const textDocumentFields = (t: TFunction): FieldSpec[] => [
  { name: 'title', kind: 'text', label: t('ai.rag.documents.fields.title'), required: true },
  {
    name: 'source',
    kind: 'text',
    label: t('ai.rag.documents.fields.source'),
    description: t('ai.rag.documents.fields.sourceHelp'),
  },
  {
    name: 'content',
    kind: 'textarea',
    label: t('ai.rag.documents.fields.content'),
    rows: 8,
    required: true,
    wide: true,
  },
];

export const toTextDocumentPayload = (values: FormValues): RagTextInput => {
  const source = text(values['source']);
  return {
    title: text(values['title']),
    content: String(values['content'] ?? ''),
    ...(source ? { source } : {}),
  };
};

export const tableDocumentSchema = () =>
  z.object({
    query: z.custom<string>((value) => text(value) !== '', 'required'),
    title: optionalText(255),
    datawarehouseId: optionalText(255),
    maxRows: integer(1, 5000),
  });

export const tableDocumentFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'query',
    kind: 'textarea',
    label: t('ai.rag.documents.fields.query'),
    description: t('ai.rag.documents.fields.queryHelp'),
    placeholder: 'SELECT region, date, consommation FROM energie_demo.eco2mix',
    rows: 4,
    required: true,
    wide: true,
  },
  { name: 'title', kind: 'text', label: t('ai.rag.documents.fields.title') },
  {
    name: 'datawarehouseId',
    kind: 'text',
    label: t('ai.rag.documents.fields.datawarehouse'),
    description: t('ai.rag.documents.fields.datawarehouseHelp'),
  },
  { name: 'maxRows', kind: 'number', label: t('ai.rag.documents.fields.maxRows'), min: 1, max: 5000 },
];

export function toTableDocumentPayload(values: FormValues): RagTableInput {
  const title = text(values['title']);
  const warehouse = text(values['datawarehouseId']);
  const maxRows = asNumber(values['maxRows']);
  return {
    query: text(values['query']),
    ...(title ? { title } : {}),
    ...(warehouse ? { datawarehouse_id: warehouse } : {}),
    ...(maxRows === undefined ? {} : { max_rows: maxRows }),
  };
}

/** Question (conversation) ou requête (recherche), et le nombre d'extraits voulus. */
export const askSchema = () =>
  z.object({
    question: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => text(value).length <= 4000, 'tooLong'),
    topK: integer(1, 20),
  });

export const askFields = (t: TFunction, mode: 'chat' | 'search'): FieldSpec[] => [
  {
    name: 'question',
    kind: 'textarea',
    label: mode === 'chat' ? t('ai.rag.chat.question') : t('ai.rag.search.query'),
    placeholder: mode === 'chat' ? t('ai.rag.chat.placeholder') : t('ai.rag.search.placeholder'),
    rows: mode === 'chat' ? 3 : 2,
    required: true,
    wide: true,
  },
  { name: 'topK', kind: 'number', label: t('ai.rag.fields.topK'), min: 1, max: 20 },
];

export const askDefaults = (): FormValues => ({ question: '', topK: 5 });

// --- assistants -------------------------------------------------------------------------------

export const codeAssistSchema = () =>
  z
    .object({
      mode: choice(CODE_MODES),
      language: z.custom<string>((value) => text(value) !== '', 'required'),
      code: z.unknown().optional(),
      instruction: z.unknown().optional(),
      cursor: integer(0, 10_000_000),
    })
    .superRefine((values, context) => {
      if (values.mode !== 'generate' && text(values.code) === '')
        context.addIssue({ code: 'custom', path: ['code'], message: 'required' });
      if (values.mode === 'generate' && text(values.instruction) === '')
        context.addIssue({ code: 'custom', path: ['instruction'], message: 'required' });
    });

export const codeAssistFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'mode',
    kind: 'select',
    label: t('ai.assist.code.fields.mode'),
    required: true,
    options: options(CODE_MODES, (mode) => t(`ai.assist.code.modes.${mode}`)),
  },
  {
    name: 'language',
    kind: 'select',
    label: t('ai.assist.code.fields.language'),
    required: true,
    options: options(CODE_LANGUAGES, (language) => t(`ai.assist.code.languages.${language}`)),
  },
  {
    name: 'instruction',
    kind: 'textarea',
    label: t('ai.assist.code.fields.instruction'),
    placeholder: t('ai.assist.code.fields.instructionPlaceholder'),
    rows: 3,
    wide: true,
    required: false,
  },
  {
    name: 'code',
    kind: 'textarea',
    label: t('ai.assist.code.fields.code'),
    rows: 10,
    wide: true,
    visibleWhen: (values) => values['mode'] !== 'generate',
  },
  {
    name: 'cursor',
    kind: 'number',
    label: t('ai.assist.code.fields.cursor'),
    description: t('ai.assist.code.fields.cursorHelp'),
    min: 0,
    visibleWhen: (values) => values['mode'] === 'complete',
  },
];

export const codeAssistDefaults = (code = '', language = 'python'): FormValues => ({
  mode: code ? 'explain' : 'generate',
  language: (CODE_LANGUAGES as readonly string[]).includes(language) ? language : 'python',
  code,
  instruction: '',
  cursor: undefined,
});

export function toCodeAssistPayload(projectId: string, values: FormValues): CodeAssistInput {
  const mode = values['mode'] as CodeAssistInput['mode'];
  const code = typeof values['code'] === 'string' ? values['code'] : '';
  const instruction = text(values['instruction']);
  const cursor = asNumber(values['cursor']);
  return {
    project_id: projectId,
    mode,
    language: text(values['language']),
    ...(mode !== 'generate' && code ? { code } : {}),
    ...(instruction ? { instruction } : {}),
    // Sans curseur, la complétion part de la fin du code.
    ...(mode === 'complete' ? { cursor: cursor ?? code.length } : {}),
  };
}

export const pipelineSchema = () =>
  z.object({
    description: z
      .custom<string>((value) => text(value) !== '', 'required')
      .refine((value) => text(value).length <= 4000, 'tooLong'),
    language: choice(PIPELINE_LANGUAGES),
  });

export const pipelineFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'description',
    kind: 'textarea',
    label: t('ai.assist.pipeline.fields.description'),
    placeholder: t('ai.assist.pipeline.fields.descriptionPlaceholder'),
    rows: 5,
    required: true,
    wide: true,
  },
  {
    name: 'language',
    kind: 'select',
    label: t('ai.assist.pipeline.fields.language'),
    required: true,
    options: options(PIPELINE_LANGUAGES, (language) => t(`ai.assist.pipeline.languages.${language}`)),
  },
];

export const describeSchema = () =>
  z.object({
    projectId: z.custom<string>((value) => text(value) !== '', 'required'),
    sampleRows: integer(1, 200),
  });

export const describeFields = (t: TFunction, projects: FieldOption[]): FieldSpec[] => [
  {
    name: 'projectId',
    kind: 'select',
    label: t('ai.assist.describe.fields.project'),
    description: t('ai.assist.describe.fields.projectHelp'),
    required: true,
    options: projects,
  },
  {
    name: 'sampleRows',
    kind: 'number',
    label: t('ai.assist.describe.fields.sampleRows'),
    description: t('ai.assist.describe.fields.sampleRowsHelp'),
    min: 1,
    max: 200,
  },
];

// --- politiques d'agents ----------------------------------------------------------------------

export const ISO_DAYS = [1, 2, 3, 4, 5, 6, 7] as const;
export const ISO_DAY_KEYS = ['1', '2', '3', '4', '5', '6', '7'] as const;
export type IsoDayKey = (typeof ISO_DAY_KEYS)[number];
export const isoDayKey = (day: number): IsoDayKey => ISO_DAY_KEYS[Math.min(6, Math.max(0, day - 1))] ?? '1';

const hour = (min: number, max: number) => integer(min, max);

export const policySchema = (t: TFunction, mode: 'create' | 'edit') =>
  z
    .object({
      principalId: mode === 'create' ? requiredText(255) : z.unknown().optional(),
      name: mode === 'create' ? optionalText(128) : requiredText(),
      description: optionalText(),
      allowedOperations: z.unknown().optional(),
      allowedProjects: z.unknown().optional(),
      approvalOperations: z.unknown().optional(),
      maxRequestsPerHour: integer(1, 1_000_000),
      hoursFrom: hour(0, 23),
      hoursTo: hour(0, 24),
      days: z.unknown().optional(),
      allowedInstanceTypes: z.unknown().optional(),
      allowedJobTypes: z.unknown().optional(),
      maxRunDurationSeconds: integer(60, 604_800),
      maxConcurrentRuns: integer(1, 10_000),
      maxRunCost: z.unknown().optional(),
      maxDailyCost: z.unknown().optional(),
    })
    .superRefine((values, context) => {
      for (const name of ['maxRunCost', 'maxDailyCost'] as const)
        if (cost(values[name]) === null)
          context.addIssue({ code: 'custom', path: [name], message: t('ai.policies.errors.cost') });
      const from = asNumber(values.hoursFrom);
      const to = asNumber(values.hoursTo);
      if ((from === undefined) !== (to === undefined))
        context.addIssue({
          code: 'custom',
          path: [from === undefined ? 'hoursFrom' : 'hoursTo'],
          message: 'required',
        });
      const days = cleanList(values.days);
      if (days.some((day) => !/^[1-7]$/u.test(day)))
        context.addIssue({ code: 'custom', path: ['days'], message: t('ai.policies.errors.days') });
    });

export function policyFields(t: TFunction, mode: 'create' | 'edit'): FieldSpec[] {
  return [
    ...(mode === 'create'
      ? [
          {
            name: 'principalId',
            kind: 'text',
            label: t('ai.policies.fields.principalId'),
            description: t('ai.policies.fields.principalIdHelp'),
            placeholder: 'agent-mcp',
            required: true,
          } as FieldSpec,
        ]
      : []),
    {
      name: 'name',
      kind: 'text',
      label: t('ai.policies.fields.name'),
      ...(mode === 'create' ? { description: t('ai.policies.fields.nameHelp') } : {}),
      required: mode === 'edit',
    },
    {
      name: 'description',
      kind: 'textarea',
      label: t('ai.policies.fields.description'),
      rows: 2,
      wide: true,
    },
    {
      name: 'allowedOperations',
      kind: 'list',
      label: t('ai.policies.fields.allowedOperations'),
      description: t('ai.policies.fields.allowedOperationsHelp'),
      wide: true,
    },
    {
      name: 'allowedProjects',
      kind: 'list',
      label: t('ai.policies.fields.allowedProjects'),
      description: t('ai.policies.fields.allowedProjectsHelp'),
      wide: true,
    },
    {
      name: 'approvalOperations',
      kind: 'list',
      label: t('ai.policies.fields.approvalOperations'),
      description: t('ai.policies.fields.approvalOperationsHelp'),
      wide: true,
    },
    {
      name: 'maxRequestsPerHour',
      kind: 'number',
      label: t('ai.policies.fields.maxRequestsPerHour'),
      description: t('ai.policies.fields.maxRequestsPerHourHelp'),
      min: 1,
    },
    {
      name: 'hoursFrom',
      kind: 'number',
      label: t('ai.policies.fields.hoursFrom'),
      description: t('ai.policies.fields.hoursHelp'),
      min: 0,
      max: 23,
    },
    { name: 'hoursTo', kind: 'number', label: t('ai.policies.fields.hoursTo'), min: 0, max: 24 },
    {
      name: 'days',
      kind: 'list',
      label: t('ai.policies.fields.days'),
      description: t('ai.policies.fields.daysHelp'),
    },
    {
      name: 'allowedInstanceTypes',
      kind: 'list',
      label: t('ai.policies.fields.allowedInstanceTypes'),
      description: t('ai.policies.fields.allowedInstanceTypesHelp'),
      wide: true,
    },
    {
      name: 'allowedJobTypes',
      kind: 'list',
      label: t('ai.policies.fields.allowedJobTypes'),
      description: t('ai.policies.fields.allowedJobTypesHelp'),
      wide: true,
    },
    {
      name: 'maxRunDurationSeconds',
      kind: 'number',
      label: t('ai.policies.fields.maxRunDurationSeconds'),
      description: t('ai.policies.fields.maxRunDurationSecondsHelp'),
      min: 60,
      max: 604_800,
    },
    {
      name: 'maxConcurrentRuns',
      kind: 'number',
      label: t('ai.policies.fields.maxConcurrentRuns'),
      description: t('ai.policies.fields.maxConcurrentRunsHelp'),
      min: 1,
      max: 10_000,
    },
    {
      name: 'maxRunCost',
      kind: 'text',
      label: t('ai.policies.fields.maxRunCost'),
      description: t('ai.policies.fields.maxRunCostHelp'),
      placeholder: '5.00',
    },
    {
      name: 'maxDailyCost',
      kind: 'text',
      label: t('ai.policies.fields.maxDailyCost'),
      description: t('ai.policies.fields.maxDailyCostHelp'),
      placeholder: '50.00',
    },
  ];
}

export const policyDefaults = (): FormValues => ({
  principalId: '',
  name: '',
  description: '',
  allowedOperations: ['find*', 'get*'],
  allowedProjects: [],
  approvalOperations: ['delete*'],
  maxRequestsPerHour: 120,
  hoursFrom: undefined,
  hoursTo: undefined,
  days: [],
  allowedInstanceTypes: [],
  allowedJobTypes: [],
  maxRunDurationSeconds: undefined,
  maxConcurrentRuns: undefined,
  maxRunCost: '',
  maxDailyCost: '',
});

export const policyValuesOf = (policy: AgentPolicy): FormValues => ({
  principalId: policy.principal_id,
  name: policy.name,
  description: policy.description ?? '',
  allowedOperations: policy.allowed_operations ?? [],
  allowedProjects: policy.allowed_projects ?? [],
  approvalOperations: policy.approval_operations ?? [],
  maxRequestsPerHour: policy.max_requests_per_hour ?? undefined,
  hoursFrom: policy.active_hours?.from ?? undefined,
  hoursTo: policy.active_hours?.to ?? undefined,
  days: (policy.active_hours?.days ?? []).map(String),
  allowedInstanceTypes: policy.compute_limits?.allowed_instance_types ?? [],
  allowedJobTypes: policy.compute_limits?.allowed_job_types ?? [],
  maxRunDurationSeconds: policy.compute_limits?.max_run_duration_seconds ?? undefined,
  maxConcurrentRuns: policy.compute_limits?.max_concurrent_runs ?? undefined,
  maxRunCost: policy.compute_limits?.max_run_cost == null ? '' : String(policy.compute_limits.max_run_cost),
  maxDailyCost:
    policy.compute_limits?.max_daily_cost == null ? '' : String(policy.compute_limits.max_daily_cost),
});

/** Un montant saisi : vide = `undefined` (pas de plafond), positif ou nul = le nombre, le reste = `null` (refus). */
function cost(value: unknown): number | undefined | null {
  if (value === undefined || value === null) return undefined;
  const raw = String(value).trim().replace(',', '.');
  if (raw === '') return undefined;
  return /^\d+(\.\d+)?$/u.test(raw) ? Number(raw) : null;
}

/**
 * Les garde-fous de calcul. Aucune limite saisie = `null`, qui EFFACE les limites enregistrées (le backend
 * garde celles de la politique quand le champ est absent, les efface quand il vaut `null`). Une liste vide
 * n'est pas « aucun type autorisé » ici : le formulaire dit « vide = sans restriction », comme les autres.
 */
function computeLimits(values: FormValues): AgentPolicyInput['compute_limits'] {
  const limits = {
    ...(listOrNull(values['allowedInstanceTypes'])
      ? { allowed_instance_types: listOrNull(values['allowedInstanceTypes']) }
      : {}),
    ...(listOrNull(values['allowedJobTypes'])
      ? { allowed_job_types: listOrNull(values['allowedJobTypes']) }
      : {}),
    ...(asNumber(values['maxRunDurationSeconds']) === undefined
      ? {}
      : { max_run_duration_seconds: asNumber(values['maxRunDurationSeconds']) }),
    ...(asNumber(values['maxConcurrentRuns']) === undefined
      ? {}
      : { max_concurrent_runs: asNumber(values['maxConcurrentRuns']) }),
    ...(cost(values['maxRunCost']) == null ? {} : { max_run_cost: cost(values['maxRunCost']) }),
    ...(cost(values['maxDailyCost']) == null ? {} : { max_daily_cost: cost(values['maxDailyCost']) }),
  };
  return Object.keys(limits).length > 0 ? limits : null;
}

/** Liste vide = aucune restriction (`null` au contrat) ; une restriction se lit dans la liste. */
const listOrNull = (value: unknown): string[] | null => {
  const list = cleanList(value);
  return list.length > 0 ? list : null;
};

function activeHours(values: FormValues): AgentPolicyInput['active_hours'] {
  const from = asNumber(values['hoursFrom']);
  const to = asNumber(values['hoursTo']);
  if (from === undefined || to === undefined) return null;
  const days = cleanList(values['days']).map(Number);
  return { from, to, ...(days.length > 0 ? { days } : {}) };
}

export function toPolicyPayload(values: FormValues): AgentPolicyInput {
  const name = text(values['name']);
  const description = text(values['description']);
  return {
    principal_id: text(values['principalId']),
    ...(name ? { name } : {}),
    ...(description ? { description } : {}),
    allowed_operations: listOrNull(values['allowedOperations']),
    allowed_projects: listOrNull(values['allowedProjects']),
    approval_operations: listOrNull(values['approvalOperations']),
    max_requests_per_hour: asNumber(values['maxRequestsPerHour']) ?? null,
    active_hours: activeHours(values),
    compute_limits: computeLimits(values),
  };
}

/** Édition : l'objet complet, `principal_id` inchangé (le backend ne le change jamais). */
export function toPolicyEdit(policy: AgentPolicy, values: FormValues): Record<string, unknown> {
  const payload: Record<string, unknown> = { ...toPolicyPayload(values) };
  delete payload['principal_id'];
  // Politique sans garde-fous (champ absent ou null) et formulaire sans garde-fous : rien à émettre.
  if (payload['compute_limits'] === null && policy.compute_limits == null) delete payload['compute_limits'];
  return {
    ...policy,
    ...payload,
    name: text(values['name']),
    description: text(values['description']) || null,
  };
}

export const reasonSchema = () => z.object({ reason: requiredText(2000) });

export const reasonFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'reason',
    kind: 'textarea',
    label: t('ai.policies.revoke.reason'),
    description: t('ai.policies.revoke.reasonHelp'),
    rows: 3,
    required: true,
    wide: true,
  },
];

export const commentSchema = () => z.object({ comment: optionalText() });

export const commentFields = (t: TFunction): FieldSpec[] => [
  {
    name: 'comment',
    kind: 'textarea',
    label: t('ai.approvals.decision.comment'),
    description: t('ai.approvals.decision.commentHelp'),
    rows: 3,
    wide: true,
  },
];
