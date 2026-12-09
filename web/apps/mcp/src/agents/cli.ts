// SPDX-License-Identifier: Apache-2.0
import { redactSecrets } from '../api/redact.ts';
import { toToolErrorPayload } from '../api/errors.ts';
import { TokenProvider } from '../auth/token.ts';
import { loadConfig, resolveTenant } from '../config.ts';
import { createToolContext } from '../server.ts';
import { AGENT_NAMES, isAgentName, type AgentName } from './definitions.ts';
import { runAgent, type AgentStatus } from './runtime.ts';

/**
 * `graal-mcp --agent <nom> --project <id> --input "…" [--max-steps n] [--model alias]`
 * (`pnpm -C web/apps/mcp agent …`) : lance un agent intégré hors session MCP, avec la configuration
 * d'une session stdio (mêmes variables `GRAAL_MCP_*`, même identité). Le résultat part en JSON sur
 * **stdout** ; les erreurs, sur stderr.
 *
 * Codes de sortie : 0 conclu · 1 erreur (configuration, modèle) · 2 arguments invalides ·
 * 3 en attente de validation humaine · 4 plafond atteint (étapes ou jetons).
 */

export type AgentCliArgs = {
  agent: AgentName;
  projectId: string;
  input: string;
  maxSteps?: number;
  model?: string;
};

export class AgentCliUsageError extends Error {}

export const AGENT_USAGE = `usage : graal-mcp --agent <${AGENT_NAMES.join('|')}> --project <id> --input "…" [--max-steps n] [--model alias]`;

/** Lit les arguments qui suivent `--agent`. */
export function parseAgentArgs(argv: readonly string[]): AgentCliArgs {
  const rest = argv[0] === '--agent' ? argv.slice(1) : [...argv];
  const name = rest.shift();
  if (!name || !isAgentName(name))
    throw new AgentCliUsageError(`agent inconnu : ${name ?? '(aucun)'}\n${AGENT_USAGE}`);
  const values: Record<string, string> = {};
  while (rest.length) {
    const flag = rest.shift()!;
    if (!['--project', '--input', '--max-steps', '--model'].includes(flag)) {
      throw new AgentCliUsageError(`option inconnue : ${flag}\n${AGENT_USAGE}`);
    }
    const value = rest.shift();
    if (value === undefined) throw new AgentCliUsageError(`${flag} attend une valeur\n${AGENT_USAGE}`);
    values[flag] = value;
  }
  if (!values['--project'] || !values['--input']) throw new AgentCliUsageError(AGENT_USAGE);
  const maxSteps = values['--max-steps'] === undefined ? undefined : Number(values['--max-steps']);
  if (maxSteps !== undefined && (!Number.isInteger(maxSteps) || maxSteps < 1)) {
    throw new AgentCliUsageError(`--max-steps attend un entier positif\n${AGENT_USAGE}`);
  }
  return {
    agent: name,
    projectId: values['--project'],
    input: values['--input'],
    ...(maxSteps === undefined ? {} : { maxSteps }),
    ...(values['--model'] ? { model: values['--model'] } : {}),
  };
}

const EXIT: Record<AgentStatus, number> = {
  completed: 0,
  llm_error: 1,
  pending_approval: 3,
  max_steps: 4,
  token_limit: 4,
};

export async function runAgentCli(
  argv: readonly string[],
  env: NodeJS.ProcessEnv,
  out: (text: string) => void,
  err: (text: string) => void,
): Promise<number> {
  let args: AgentCliArgs;
  try {
    args = parseAgentArgs(argv);
  } catch (error) {
    err(error instanceof Error ? error.message : String(error));
    return 2;
  }
  try {
    const config = loadConfig(env);
    const tenant = resolveTenant(config, env['GRAAL_MCP_TENANT']);
    const context = createToolContext({ config, tenant, tokens: new TokenProvider(config) });
    const { TOOLS } = await import('../tools/index.ts');
    const result = await runAgent(context, {
      agent: args.agent,
      projectId: args.projectId,
      input: args.input,
      tools: TOOLS,
      maxSteps: args.maxSteps,
      model: args.model,
      env,
    });
    out(JSON.stringify(redactSecrets(result), null, 2));
    return EXIT[result.status];
  } catch (error) {
    err(JSON.stringify(redactSecrets(toToolErrorPayload(error))));
    return 1;
  }
}
