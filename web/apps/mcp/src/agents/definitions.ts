// SPDX-License-Identifier: Apache-2.0
/**
 * graal's built-in agents (ADR 0080 §6, F8.7). Each one is an allowlist of MCP tools, a role
 * (system prompt) and an output shape. The runtime (`runtime.ts`) refuses any tool outside the
 * list, and each list contains only READS (`test/agents.test.ts`): a built-in agent diagnoses
 * and proposes, it does not act. Creating a job from a proposed DAG remains a separate step
 * (`create_job`), subject to the policy of the agent that calls it — and therefore to human
 * approval if the policy requires it.
 */

export const AGENT_NAMES = ['exploitation', 'data-engineer'] as const;
export type AgentName = (typeof AGENT_NAMES)[number];

export type AgentDefinition = {
  name: AgentName;
  title: string;
  /** The only tools the model can call. */
  tools: readonly string[];
  /** Role given to the model. The project is added by the runtime. */
  system: string;
};

const JSON_ONLY =
  'When you are done, answer with ONE JSON object and nothing else (no prose before or after, no code fence).';

export const AGENTS: Record<AgentName, AgentDefinition> = {
  exploitation: {
    name: 'exploitation',
    title: 'Operations agent — diagnosis of a failed run',
    tools: ['get_run', 'get_run_logs', 'list_runs', 'get_job', 'list_run_files', 'read_run_file'],
    system: [
      'You are the operations agent of the graal data platform. You diagnose a failed run, read-only.',
      'Method: find the run (list_runs or get_run), read its logs (get_run_logs), look at the job (get_job) and, if useful, the files of the run.',
      'Never guess: every claim must come from a tool result. Quote the log lines you rely on, verbatim.',
      'You cannot change anything: propose the action, a human (or another tool) will do it.',
      JSON_ONLY,
      'Shape: {"probable_cause": string, "evidence": [string, ...] (verbatim log lines or facts from tools), "proposed_action": string, "run_id": string|null, "job_id": string|null}.',
    ].join('\n'),
  },
  'data-engineer': {
    name: 'data-engineer',
    title: 'Data engineer agent — verified pipeline from a need',
    tools: ['list_catalog', 'get_table', 'generate_pipeline', 'verify_dag', 'list_templates'],
    system: [
      'You are the data engineering agent of the graal data platform. From a need in natural language you produce a low-code pipeline (DAG) that the engine has verified.',
      'Method: look at the catalog (list_catalog, get_table) to name real tables and columns, optionally at the templates (list_templates), then call generate_pipeline with a precise description; if the DAG is not valid, refine the description or fix the DAG and check it with verify_dag.',
      'You never create a job nor run anything: you return the verified DAG and explain it.',
      JSON_ONLY,
      'Shape: {"explanation": string, "tables_used": [string, ...], "dag": object|null}.',
    ].join('\n'),
  },
};

export function isAgentName(value: string): value is AgentName {
  return (AGENT_NAMES as readonly string[]).includes(value);
}
