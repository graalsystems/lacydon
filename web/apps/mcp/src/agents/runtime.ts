// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { toToolErrorPayload, type ToolErrorPayload } from '../api/errors.ts';
import { redactSecrets } from '../api/redact.ts';
import { invokeTool, isPendingApproval } from '../tools/governance.ts';
import { assertProjectAllowed, type ToolContext, type ToolDefinition } from '../tools/types.ts';
import { AGENTS, type AgentName } from './definitions.ts';
import {
  resolveTransport,
  type ChatMessage,
  type FunctionTool,
  type LlmTransport,
  type Usage,
} from './llm.ts';

/**
 * The runtime of the built-in agents (ADR 0080 §6, F8.7).
 *
 * A classic tool-agent loop: the model (the graal gateway, `llm.ts`) receives the role, the
 * request and the tool allowlist as OpenAI functions (derived from the tools' zod schemas);
 * when it asks for a tool, the runtime executes it **in process**, through the SAME handlers
 * as the MCP session (`invokeTool`: same explicit errors, same `redactSecrets` safety net), the
 * SAME REST client and therefore the SAME identity (the session's, or the agent token's); graal-api
 * applies that agent's policy to every call, the model's included.
 *
 * Guardrails specific to the runtime:
 * - **allowlist**: a tool outside the agent's list is not executed (`tool_not_allowed` returned
 *   to the model);
 * - **project**: `project_id` is not offered to the model; the runtime sets it, and refuses another
 *   project;
 * - **caps**: `max_steps` model calls (default 8, at most 12) and a cumulative token budget
 *   (`max_total_tokens`, default 40,000) — the gateway also has the project budget;
 * - **human approval**: a tool that returns `pending_approval` STOPS the loop; the result passes
 *   it up as is (nothing has been executed).
 */

export const DEFAULT_MAX_STEPS = 8;
export const MAX_STEPS_CEILING = 12;
export const DEFAULT_MAX_TOTAL_TOKENS = 40_000;
/** Maximum length of a tool result returned to the model (characters). */
export const MAX_TOOL_RESULT_CHARS = 12_000;
/** Cap on the model's response at each step. */
const STEP_MAX_TOKENS = 1024;

export type AgentStatus = 'completed' | 'max_steps' | 'token_limit' | 'pending_approval' | 'llm_error';

export type ToolCallTrace = {
  step: number;
  tool: string;
  arguments: unknown;
  outcome: 'ok' | 'error' | 'refused' | 'invalid_arguments' | 'pending_approval';
  kind?: string;
};

export type AgentRunResult = {
  agent: AgentName;
  project_id: string;
  status: AgentStatus;
  model: string | null;
  llm: { kind: LlmTransport['kind']; target: string };
  steps: number;
  max_steps: number;
  usage: Usage;
  /** Final text of the model (empty if it did not conclude). */
  answer: string;
  /** The agent's structured output (the model's JSON, completed by the runtime), or `null`. */
  result: Record<string, unknown> | null;
  tool_calls: ToolCallTrace[];
  refused_tools: string[];
  pending_approval?: unknown;
  error?: ToolErrorPayload;
};

export type AgentRunOptions = {
  agent: AgentName;
  projectId: string;
  input: string;
  /** The tool catalog from which to draw the allowlist (`TOOLS` of `src/tools/index.ts`). */
  tools: readonly ToolDefinition[];
  maxSteps?: number | undefined;
  maxTotalTokens?: number | undefined;
  model?: string | undefined;
  /** Default: the gateway, unless `GRAAL_AGENT_LLM_URL` (local test bench). */
  llm?: LlmTransport | undefined;
  env?: NodeJS.ProcessEnv | undefined;
};

/** A tool's input schema as an OpenAI function, `project_id` removed (the runtime sets it). */
export function functionOf(tool: ToolDefinition): FunctionTool {
  const shape = { ...tool.inputShape } as Record<string, z.ZodType>;
  delete shape['project_id'];
  // `approval_id` only concerns writes, absent from the allowlists: removed for safety.
  delete shape['approval_id'];
  const schema = z.toJSONSchema(z.object(shape), { io: 'input', unrepresentable: 'any' }) as Record<
    string,
    unknown
  >;
  delete schema['$schema'];
  return {
    type: 'function',
    function: { name: tool.name, description: tool.description, parameters: schema },
  };
}

/** The first JSON object of a text (the model sometimes surrounds it with prose or a code fence). */
export function extractJson(text: string): Record<string, unknown> | null {
  const start = text.indexOf('{');
  if (start < 0) return null;
  for (let end = text.lastIndexOf('}'); end > start; end = text.lastIndexOf('}', end - 1)) {
    try {
      const value = JSON.parse(text.slice(start, end + 1)) as unknown;
      if (value && typeof value === 'object' && !Array.isArray(value))
        return value as Record<string, unknown>;
    } catch {
      /* try a shorter ending */
    }
  }
  return null;
}

function parseArguments(
  raw: string,
): { ok: true; value: Record<string, unknown> } | { ok: false; error: string } {
  if (!raw.trim()) return { ok: true, value: {} };
  try {
    const value = JSON.parse(raw) as unknown;
    if (value && typeof value === 'object' && !Array.isArray(value)) {
      return { ok: true, value: value as Record<string, unknown> };
    }
    return { ok: false, error: 'arguments must be a JSON object' };
  } catch (error) {
    return { ok: false, error: `arguments are not valid JSON: ${(error as Error).message}` };
  }
}

function bounded(payload: unknown): string {
  const text = JSON.stringify(payload);
  return text.length > MAX_TOOL_RESULT_CHARS
    ? `${text.slice(0, MAX_TOOL_RESULT_CHARS)}… [truncated: ${text.length} characters]`
    : text;
}

/**
 * The DAG returned by the data engineer agent is the one the ENGINE saw, not the one the model
 * copies out: the last valid `generate_pipeline`, or the last DAG accepted by `verify_dag`.
 */
type Verified = { dag: unknown; status: string; source: string } | null;

function lastVerifiedDag(
  results: Array<{ tool: string; args: Record<string, unknown>; payload: unknown }>,
): Verified {
  let found: Verified = null;
  for (const { tool, args, payload } of results) {
    const data = payload as Record<string, unknown> | null;
    if (!data || typeof data !== 'object' || data['error'] === true) continue;
    if (tool === 'generate_pipeline' && data['dag']) {
      found = {
        dag: data['dag'],
        status: String(data['status'] ?? 'unverified'),
        source: 'generate_pipeline',
      };
    }
    if (tool === 'verify_dag' && data['valid'] === true) {
      found = { dag: args['dag'], status: 'valid', source: 'verify_dag' };
    }
  }
  return found;
}

function finalize(
  agent: AgentName,
  parsed: Record<string, unknown> | null,
  results: Array<{ tool: string; args: Record<string, unknown>; payload: unknown }>,
): Record<string, unknown> | null {
  if (agent === 'data-engineer') {
    const verified = lastVerifiedDag(results);
    return {
      explanation: typeof parsed?.['explanation'] === 'string' ? parsed['explanation'] : null,
      tables_used: Array.isArray(parsed?.['tables_used']) ? parsed['tables_used'] : [],
      dag: verified?.dag ?? null,
      dag_status: verified?.status ?? 'none',
      dag_source: verified?.source ?? null,
      model_dag_differs:
        verified !== null && parsed?.['dag'] !== undefined && parsed['dag'] !== null
          ? JSON.stringify(parsed['dag']) !== JSON.stringify(verified.dag)
          : false,
      next_step:
        verified?.status === 'valid'
          ? 'Not saved. To run it: create_job with type lowcode and this DAG as definition — a separate write, subject to the agent policy (and to human approval if the policy requires it).'
          : 'No verified DAG: refine the need and run the agent again.',
    };
  }
  if (!parsed) return null;
  return {
    probable_cause: typeof parsed['probable_cause'] === 'string' ? parsed['probable_cause'] : null,
    evidence: Array.isArray(parsed['evidence']) ? parsed['evidence'].map(String) : [],
    proposed_action: typeof parsed['proposed_action'] === 'string' ? parsed['proposed_action'] : null,
    run_id: typeof parsed['run_id'] === 'string' ? parsed['run_id'] : null,
    job_id: typeof parsed['job_id'] === 'string' ? parsed['job_id'] : null,
  };
}

/** Runs a built-in agent until its final answer, or until a cap. */
export async function runAgent(context: ToolContext, options: AgentRunOptions): Promise<AgentRunResult> {
  const definition = AGENTS[options.agent];
  assertProjectAllowed(context.tenant, options.projectId);
  const maxSteps = Math.min(Math.max(1, options.maxSteps ?? DEFAULT_MAX_STEPS), MAX_STEPS_CEILING);
  const maxTotalTokens = options.maxTotalTokens ?? DEFAULT_MAX_TOTAL_TOKENS;
  const env = options.env ?? process.env;
  const model = options.model ?? env['GRAAL_AGENT_MODEL'] ?? undefined;
  const llm = options.llm ?? resolveTransport(context, options.projectId, env);

  const allowed = new Map<string, ToolDefinition>();
  for (const name of definition.tools) {
    const tool = options.tools.find((item) => item.name === name);
    // An allowlist contains only reads: a write tool never gets into it.
    if (tool && tool.readOnly && tool.name !== 'run_agent') allowed.set(name, tool);
  }
  const functions = [...allowed.values()].map(functionOf);

  const messages: ChatMessage[] = [
    {
      role: 'system',
      content: `${definition.system}\nProject: ${options.projectId} (every tool is scoped to it; do not pass project_id).`,
    },
    { role: 'user', content: options.input },
  ];
  const usage: Usage = { prompt_tokens: 0, completion_tokens: 0, total_tokens: 0 };
  const trace: ToolCallTrace[] = [];
  const refused = new Set<string>();
  const results: Array<{ tool: string; args: Record<string, unknown>; payload: unknown }> = [];
  let lastModel: string | null = null;
  let steps = 0;

  const done = (status: AgentStatus, extra: Partial<AgentRunResult> = {}): AgentRunResult => ({
    agent: options.agent,
    project_id: options.projectId,
    status,
    model: lastModel,
    llm: { kind: llm.kind, target: llm.target },
    steps,
    max_steps: maxSteps,
    usage,
    answer: '',
    result: null,
    tool_calls: trace,
    refused_tools: [...refused],
    ...extra,
  });

  while (steps < maxSteps) {
    if (usage.total_tokens >= maxTotalTokens) return done('token_limit');
    steps += 1;
    let reply;
    try {
      reply = await llm.complete({
        ...(model ? { model } : {}),
        messages,
        tools: functions,
        max_tokens: STEP_MAX_TOKENS,
        temperature: 0,
      });
    } catch (error) {
      const payload = toToolErrorPayload(error);
      return done('llm_error', { error: redactSecrets(payload) as ToolErrorPayload });
    }
    lastModel = reply.model ?? lastModel;
    usage.prompt_tokens += reply.usage.prompt_tokens;
    usage.completion_tokens += reply.usage.completion_tokens;
    usage.total_tokens += reply.usage.total_tokens;

    if (reply.toolCalls.length === 0) {
      const parsed = extractJson(reply.content);
      return done('completed', {
        answer: reply.content,
        result: finalize(options.agent, parsed, results),
      });
    }

    messages.push({ role: 'assistant', content: reply.content || null, tool_calls: reply.toolCalls });
    for (const call of reply.toolCalls) {
      const name = call.function.name;
      const tool = allowed.get(name);
      const parsedArgs = parseArguments(call.function.arguments);
      let payload: unknown;
      if (!tool) {
        refused.add(name);
        trace.push({
          step: steps,
          tool: name,
          arguments: parsedArgs.ok ? parsedArgs.value : call.function.arguments,
          outcome: 'refused',
          kind: 'tool_not_allowed',
        });
        payload = {
          error: true,
          kind: 'tool_not_allowed',
          message: `The tool ${name} is not available to the ${options.agent} agent.`,
          allowed_tools: [...allowed.keys()],
        };
      } else if (!parsedArgs.ok) {
        trace.push({
          step: steps,
          tool: name,
          arguments: call.function.arguments,
          outcome: 'invalid_arguments',
        });
        payload = { error: true, kind: 'invalid_arguments', message: parsedArgs.error };
      } else {
        const args = { ...parsedArgs.value };
        const declaresProject = 'project_id' in tool.inputShape;
        if (args['project_id'] !== undefined && args['project_id'] !== options.projectId) {
          trace.push({ step: steps, tool: name, arguments: args, outcome: 'refused', kind: 'out_of_scope' });
          payload = {
            error: true,
            kind: 'out_of_scope',
            message: `This agent run is scoped to project ${options.projectId}.`,
          };
        } else {
          if (declaresProject) args['project_id'] = options.projectId;
          else delete args['project_id'];
          const validated = z.object(tool.inputShape).safeParse(args);
          if (!validated.success) {
            trace.push({ step: steps, tool: name, arguments: args, outcome: 'invalid_arguments' });
            payload = {
              error: true,
              kind: 'invalid_arguments',
              message: validated.error.issues
                .map((issue) => `${issue.path.join('.') || '(root)'}: ${issue.message}`)
                .join('; '),
            };
          } else {
            const outcome = await invokeTool(tool, context, validated.data);
            payload = outcome.payload;
            if (isPendingApproval(payload)) {
              trace.push({ step: steps, tool: name, arguments: args, outcome: 'pending_approval' });
              return done('pending_approval', { pending_approval: payload });
            }
            const kind = outcome.isError ? (payload as { kind?: string }).kind : undefined;
            trace.push({
              step: steps,
              tool: name,
              arguments: args,
              outcome: outcome.isError ? 'error' : 'ok',
              ...(kind ? { kind } : {}),
            });
            if (!outcome.isError) results.push({ tool: name, args, payload });
          }
        }
      }
      messages.push({ role: 'tool', tool_call_id: call.id, name, content: bounded(payload) });
    }
  }
  return done('max_steps');
}
