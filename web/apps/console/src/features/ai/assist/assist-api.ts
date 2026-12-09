// SPDX-License-Identifier: Apache-2.0
import { apiFetch } from '@graal/api';
import type { LlmTokenUsage } from '../llm/llm-api';

/**
 * Assistants sur la passerelle (ADR 0080 §5) — tag `assistant` de `merged.yaml`. Chaque appel est
 * imputé au budget du projet nommé (`project_id`) et exige `/llm/use` sur lui ; un 429
 * `llm_quota_exceeded` (avec `Retry-After`) dit que la fenêtre est épuisée.
 */
export const CODE_MODES = ['explain', 'generate', 'complete'] as const;
export type CodeMode = (typeof CODE_MODES)[number];

/** Langages proposés à l'assistant de code (texte libre au contrat). */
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

/** Cibles proposées pour un pipeline décrit en langage naturel (`pandas` par défaut au backend). */
export const PIPELINE_LANGUAGES = ['pandas', 'pyspark'] as const;

export type GenerateGraphInput = {
  project_id: string;
  description: string;
  language?: string;
  model?: string;
};
/**
 * `valid` : le moteur low-code a vérifié le DAG ; `invalid` : il l'a refusé (après un tour de
 * réparation) ; `unverified` : le moteur n'a pas répondu, la structure seule est contrôlée.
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

/** Métadonnée posée sur la table par `apply: true` : `generated` tant qu'un humain ne l'a pas validée. */
export const AI_DESCRIPTION_FLAG = 'graal.ai.description';

export const assistCode = (input: CodeAssistInput) =>
  apiFetch<CodeAssistResult>({ url: '/assist/code', method: 'POST', data: input });

export const generateGraph = (input: GenerateGraphInput) =>
  apiFetch<GeneratedGraph>({ url: '/graphs/generate', method: 'POST', data: input });

export const describeTable = (input: DescribeTableInput) =>
  apiFetch<TableDescriptionResult>({ url: '/assist/tables/describe', method: 'POST', data: input });

/** La description d'une table vient-elle de l'assistant, sans validation humaine depuis ? */
export const isGeneratedDescription = (metadata: Record<string, unknown> | undefined): boolean =>
  metadata?.[AI_DESCRIPTION_FLAG] === 'generated';
