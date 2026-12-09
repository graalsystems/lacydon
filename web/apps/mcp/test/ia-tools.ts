// SPDX-License-Identifier: Apache-2.0
/**
 * Les outils de l'ADR 0080 §7 (passerelle LLM, RAG, assistants, dérive, gouvernance des agents,
 * agents intégrés). Ils sont éprouvés par `tools-ia.test.ts` et `agents.test.ts` contre le faux
 * (`src/testing/fake-ai.ts`), et par `live-ia.test.ts` contre le vrai graal-api (`GRAAL_MCP_LIVE=1`).
 */
export const IA_TOOLS = [
  'llm_chat',
  'list_llm_models',
  'list_rag_indexes',
  'search_documents',
  'ask_documents',
  'generate_pipeline',
  'describe_table',
  'get_drift',
  'list_agents',
  'list_agent_activity',
  'get_approval_status',
  'run_agent',
] as const;
