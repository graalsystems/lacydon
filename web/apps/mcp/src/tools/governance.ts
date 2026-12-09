// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { ApprovalRequiredError, pendingApproval, toToolErrorPayload } from '../api/errors.ts';
import { redactSecrets } from '../api/redact.ts';
import { id } from './shared.ts';
import type { ToolContext, ToolDefinition } from './types.ts';

/**
 * La gouvernance des agents, côté MCP (ADR 0080 §6). Elle est APPLIQUÉE par graal-api
 * (`AgentPolicyWebFilter`) : ce serveur ne décide rien, il rend lisible ce que l'API a décidé.
 *
 * - Une requête soumise à validation reçoit **202** `approval_required` et n'est PAS exécutée. Le
 *   client lève `ApprovalRequiredError` ; l'outil rend un résultat structuré `pending_approval`
 *   (pas une erreur), et ne notifie pas (rien n'a eu lieu).
 * - Toute écriture accepte `approval_id` : l'outil rejoue alors la MÊME requête (mêmes arguments,
 *   donc même corps) avec `X-Graal-Approval: <id>`, posé sur sa requête d'écriture seulement
 *   (`GraalApiClient.withApproval`). graal-api la laisse passer une fois si l'empreinte est celle
 *   qui a été validée ; sinon 409 `APPROVAL_MISMATCH`, que `toToolErrorPayload` nomme.
 *
 * Les refus de politique (403 `AGENT_*`, 429 `AGENT_RATE_LIMITED`, 409 `APPROVAL_*`) sont des
 * `kind` nommés (`src/api/errors.ts`).
 */

export const approvalIdShape = {
  approval_id: id(
    'Only to replay an action a human approved: the approval_id returned by a previous pending_approval result. ' +
      'Call the tool again with EXACTLY the same arguments plus this id; it passes once.',
  ).optional(),
};

/** Ajoute `approval_id` à une écriture et rend `pending_approval` sur un 202 de la gouvernance. */
export function governed(tool: ToolDefinition): ToolDefinition {
  const replayable = !tool.readOnly;
  return {
    ...tool,
    inputShape: replayable ? { ...tool.inputShape, ...approvalIdShape } : tool.inputShape,
    async run(context: ToolContext, args: Record<string, unknown>) {
      let effective = context;
      let rest = args;
      if (replayable) {
        const { approval_id: approvalId, ...others } = args as { approval_id?: string };
        rest = others;
        if (approvalId) effective = { ...context, api: context.api.withApproval(approvalId) };
      }
      try {
        return await tool.run(effective, rest as never);
      } catch (error) {
        if (error instanceof ApprovalRequiredError) return pendingApproval(tool.name, error, replayable);
        throw error;
      }
    },
  } as ToolDefinition;
}

export type ToolOutcome = { payload: unknown; isError: boolean };

/**
 * Exécute un outil comme le fait une session MCP : mêmes handlers, mêmes erreurs nommées, même
 * filet `redactSecrets`, succès comme erreur. Le serveur (`src/server.ts`) et le runtime des agents
 * intégrés (`src/agents/runtime.ts`) passent tous deux par ici.
 *
 * `allowReveal` : seul le serveur le pose, pour un outil `revealsSecret` (create_trigger rend une
 * fois le secret de son webhook dans un `RevealedSecret`) ; jamais sur une erreur, jamais pour un
 * agent intégré (le secret n'entre pas dans le contexte d'un modèle).
 */
export async function invokeTool(
  tool: ToolDefinition,
  context: ToolContext,
  args: unknown,
  options: { allowReveal?: boolean } = {},
): Promise<ToolOutcome> {
  try {
    const data = await tool.run(context, args as never);
    return { payload: redactSecrets(data, 0, { allowReveal: options.allowReveal === true }), isError: false };
  } catch (error) {
    return { payload: redactSecrets(toToolErrorPayload(error)), isError: true };
  }
}

/** Le résultat d'un outil est-il une attente de validation ? */
export function isPendingApproval(
  payload: unknown,
): payload is { status: 'pending_approval'; approval_id: string } {
  return (
    typeof payload === 'object' &&
    payload !== null &&
    (payload as { status?: unknown }).status === 'pending_approval'
  );
}

/** Le schéma d'entrée d'un outil, en objet zod (validation des arguments d'un agent intégré). */
export function inputSchema(tool: ToolDefinition) {
  return z.object(tool.inputShape);
}
