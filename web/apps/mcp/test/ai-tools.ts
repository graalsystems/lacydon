// SPDX-License-Identifier: Apache-2.0
/**
 * The tools of ADR 0080 §7 (LLM gateway, RAG, assistants, drift, agent governance,
 * built-in agents). They are exercised by `tools-ai.test.ts` and `agents.test.ts` against the fake
 * (`src/testing/fake-ai.ts`), and by `live-ai.test.ts` against the real graal-api (`GRAAL_MCP_LIVE=1`).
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
