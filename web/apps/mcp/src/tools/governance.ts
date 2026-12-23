// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { ApprovalRequiredError, pendingApproval, toToolErrorPayload } from '../api/errors.ts';
import { redactSecrets } from '../api/redact.ts';
import { id } from './shared.ts';
import type { ToolContext, ToolDefinition } from './types.ts';

/**
 * Agent governance, MCP side (ADR 0080 §6). It is ENFORCED by graal-api
 * (`AgentPolicyWebFilter`): this server decides nothing, it makes readable what the API decided.
 *
 * - A request subject to approval gets **202** `approval_required` and is NOT executed. The
 *   client throws `ApprovalRequiredError`; the tool returns a structured `pending_approval` result
 *   (not an error), and does not notify (nothing happened).
 * - Every write accepts `approval_id`: the tool then replays the SAME request (same arguments,
 *   hence same body) with `X-Graal-Approval: <id>`, set on its write request only
 *   (`GraalApiClient.withApproval`). graal-api lets it through once if the fingerprint is the one
 *   that was approved; otherwise 409 `APPROVAL_MISMATCH`, which `toToolErrorPayload` names.
 *
 * Policy refusals (403 `AGENT_*`, 429 `AGENT_RATE_LIMITED`, 409 `APPROVAL_*`) are explicit
 * `kind`s (`src/api/errors.ts`).
 */

export const approvalIdShape = {
  approval_id: id(
    'Only to replay an action a human approved: the approval_id returned by a previous pending_approval result. ' +
      'Call the tool again with EXACTLY the same arguments plus this id; it passes once.',
  ).optional(),
};

/** Adds `approval_id` to a write and returns `pending_approval` on a governance 202. */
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
 * Executes a tool as an MCP session does: same handlers, same explicit errors, same
 * `redactSecrets` net, success or error. The server (`src/server.ts`) and the built-in agents'
 * runtime (`src/agents/runtime.ts`) both go through here.
 *
 * `allowReveal`: only the server sets it, for a `revealsSecret` tool (create_trigger returns
 * the secret of its webhook once in a `RevealedSecret`); never on an error, never for a
 * built-in agent (the secret does not enter a model's context).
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

/** Is a tool's result a wait for approval? */
export function isPendingApproval(
  payload: unknown,
): payload is { status: 'pending_approval'; approval_id: string } {
  return (
    typeof payload === 'object' &&
    payload !== null &&
    (payload as { status?: unknown }).status === 'pending_approval'
  );
}

/** A tool's input schema, as a zod object (validation of a built-in agent's arguments). */
export function inputSchema(tool: ToolDefinition) {
  return z.object(tool.inputShape);
}
