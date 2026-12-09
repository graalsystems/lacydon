// SPDX-License-Identifier: Apache-2.0
/**
 * Les agents intégrés de graal (ADR 0080 §6, F8.7). Chacun est une liste blanche d'outils MCP, un
 * rôle (prompt système) et une forme de sortie. Le runtime (`runtime.ts`) refuse tout outil hors de
 * la liste, et chaque liste ne contient que des LECTURES (`test/agents.test.ts`) : un agent intégré
 * diagnostique et propose, il n'agit pas. Créer un job à partir d'un DAG proposé reste un geste
 * séparé (`create_job`), soumis à la politique de l'agent qui l'appelle — et donc à validation
 * humaine si elle l'exige.
 */

export const AGENT_NAMES = ['exploitation', 'data-engineer'] as const;
export type AgentName = (typeof AGENT_NAMES)[number];

export type AgentDefinition = {
  name: AgentName;
  title: string;
  /** Les seuls outils que le modèle peut appeler. */
  tools: readonly string[];
  /** Rôle donné au modèle. Le projet est ajouté par le runtime. */
  system: string;
};

const JSON_ONLY =
  'When you are done, answer with ONE JSON object and nothing else (no prose before or after, no code fence).';

export const AGENTS: Record<AgentName, AgentDefinition> = {
  exploitation: {
    name: 'exploitation',
    title: 'Agent d’exploitation — diagnostic d’un run en échec',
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
    title: 'Agent data engineer — pipeline vérifié à partir d’un besoin',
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
