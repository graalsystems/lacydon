// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import type { LlmTokenUsage } from '../llm/llm-api';

/**
 * Assistants on the gateway (ADR 0080 §5) — tag `assistant` of `merged.yaml`. Each call is
 * charged to the budget of the named project (`project_id`) and requires `/llm/use` on it; a 429
 * `llm_quota_exceeded` (with `Retry-After`) says that the window is exhausted.
 */
export const CODE_MODES = ['explain', 'generate', 'complete'] as const;
export type CodeMode = (typeof CODE_MODES)[number];

/** Languages offered to the code assistant (free text in the contract). */
export const CODE_LANGUAGES = ['python', 'sql', 'bash', 'scala', 'r', 'java', 'yaml'] as const;

export type CodeAssistInput = {
  project_id: string;
  mode: CodeMode;
  language?: string;
  code?: string;
  cursor?: number;
  instruction?: string;
  model?: string;
};
export type CodeAssistResult = {
  mode?: string;
  language?: string;
  text?: string;
  model?: string;
  usage?: LlmTokenUsage;
};

/** Targets offered for a pipeline described in natural language (`pandas` by default in the backend). */
export const PIPELINE_LANGUAGES = ['pandas', 'pyspark'] as const;

export type GenerateGraphInput = {
  project_id: string;
  description: string;
  language?: string;
  model?: string;
};
/**
 * `valid`: the low-code engine checked the DAG; `invalid`: it rejected it (after a repair
 * round); `unverified`: the engine did not answer, only the structure is checked.
 */
export const GRAPH_STATUSES = ['valid', 'invalid', 'unverified'] as const;
export type GeneratedGraphStatus = (typeof GRAPH_STATUSES)[number];
export type GeneratedGraph = {
  status?: GeneratedGraphStatus;
  dag?: Record<string, unknown>;
  report?: Record<string, unknown> | null;
  error?: string | null;
  model?: string;
  attempts?: number;
  history?: string[];
};

export type DescribeTableInput = {
  project_id: string;
  layer_id: string;
  database_id: string;
  table: string;
  datawarehouse_id?: string;
  sample_rows?: number;
  apply?: boolean;
  model?: string;
};
export type TableDescriptionResult = {
  table_id?: string;
  table?: string;
  description?: string;
  status?: 'generated' | 'applied';
  profile?: Record<string, unknown>[];
  sample_rows?: number;
  sample_error?: string | null;
  model?: string;
};

/** Metadata set on the table by `apply: true`: `generated` as long as a human has not approved it. */
export const AI_DESCRIPTION_FLAG = 'graal.ai.description';

export const assistCode = (input: CodeAssistInput) =>
  apiFetch<CodeAssistResult>({ url: '/assist/code', method: 'POST', data: input });

export const generateGraph = (input: GenerateGraphInput) =>
  apiFetch<GeneratedGraph>({ url: '/graphs/generate', method: 'POST', data: input });

export const describeTable = (input: DescribeTableInput) =>
  apiFetch<TableDescriptionResult>({ url: '/assist/tables/describe', method: 'POST', data: input });

/** Does a table's description come from the assistant, without human approval since? */
export const isGeneratedDescription = (metadata: Record<string, unknown> | undefined): boolean =>
  metadata?.[AI_DESCRIPTION_FLAG] === 'generated';
