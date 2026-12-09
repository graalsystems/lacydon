// SPDX-License-Identifier: Apache-2.0
import { governed } from './governance.ts';
import { readTools as plainReadTools } from './read.ts';
import { writeTools as plainWriteTools } from './write.ts';
import type { ToolDefinition } from './types.ts';

/**
 * Le catalogue d'outils du serveur MCP graal (ADR 0022, qui remplace le compte de l'ADR 0012 ;
 * l'ADR 0026 en a retiré `search`, remplacé par `list_audit_actions`).
 *
 * Les chiffres sont tranchés ici et nulle part ailleurs : `test/contract.test.ts` les vérifie, et
 * chaque outil s'adosse à une opération réelle du contrat que le backend sert (pas une opération
 * du repli 501).
 *
 * Les outils destructifs (`destructive: true` : arrêter un run, supprimer un espace de travail ou
 * des fichiers) font partie du catalogue mais ne sont **enregistrés** que si l'exploitant pose
 * `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` (`src/server.ts`). Par défaut, un agent ne détruit rien.
 *
 * Chaque outil passe par `governed` (ADR 0080 §6) : un 202 `approval_required` de graal-api devient
 * un résultat `pending_approval`, et chaque écriture accepte `approval_id` pour rejouer l'action
 * validée. L'ADR 0080 §7 ajoute les outils de la passerelle LLM, du RAG, des assistants, de la
 * dérive, de la gouvernance et `run_agent` (agents intégrés, `src/agents/`).
 */
const readTools = plainReadTools.map(governed);
const writeTools = plainWriteTools.map(governed);

export const TOOLS: ToolDefinition[] = [...readTools, ...writeTools];

export const READ_TOOL_COUNT = readTools.length;
export const WRITE_TOOL_COUNT = writeTools.length;
export const DESTRUCTIVE_TOOL_COUNT = writeTools.filter((tool) => tool.destructive).length;
export const TOOL_COUNT = TOOLS.length;
/** Ce qu'un serveur sans `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` enregistre. */
export const DEFAULT_TOOL_COUNT = TOOL_COUNT - DESTRUCTIVE_TOOL_COUNT;

/** Les outils qu'une session enregistre, selon l'option de l'exploitant. */
export function exposedTools(allowDestructive: boolean, profile?: McpProfile): ToolDefinition[] {
  if (profile === 'read') return TOOLS.filter((tool) => tool.readOnly && !tool.destructive);
  return allowDestructive ? TOOLS : TOOLS.filter((tool) => !tool.destructive);
}

/**
 * Profil d'une session, choisi par l'appelant avec `?profile=read` sur l'URL du serveur : les seuls outils de
 * lecture, aucun outil d'écriture ni destructif, même si l'exploitant a ouvert les destructifs. Il ne fait
 * que RESTREINDRE (jamais d'outil de plus que le serveur n'en expose) ; les droits restent ceux du jeton. C'est
 * la porte des clients qui ne doivent rien écrire, par exemple un assistant d'Agentic Platform (DA1).
 */
export type McpProfile = 'read';

/** `undefined` quand le paramètre est absent ; lève sur une valeur inconnue (refusée, jamais ignorée). */
export function parseProfile(value: string | null): McpProfile | undefined {
  if (value === null || value === '') return undefined;
  if (value === 'read') return 'read';
  throw new RangeError(`Profil inconnu « ${value.slice(0, 32)} » : seul \`read\` existe.`);
}

export { readTools, writeTools };
export * from './types.ts';
