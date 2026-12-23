// SPDX-License-Identifier: Apache-2.0
import { governed } from './governance.ts';
import { readTools as plainReadTools } from './read.ts';
import { writeTools as plainWriteTools } from './write.ts';
import type { ToolDefinition } from './types.ts';

/**
 * The tool catalog of the graal MCP server (ADR 0022, which replaces the count of ADR 0012;
 * ADR 0026 removed `search` from it, replaced by `list_audit_actions`).
 *
 * The figures are decided here and nowhere else: `test/contract.test.ts` checks them, and
 * each tool is backed by a real contract operation that the backend serves (not an operation
 * of the 501 fallback).
 *
 * The destructive tools (`destructive: true`: stopping a run, deleting a workspace or
 * files) are part of the catalog but are only **registered** if the operator sets
 * `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` (`src/server.ts`). By default, an agent destroys nothing.
 *
 * Each tool goes through `governed` (ADR 0080 §6): a 202 `approval_required` from graal-api becomes
 * a `pending_approval` result, and each write accepts `approval_id` to replay the approved
 * action. ADR 0080 §7 adds the tools of the LLM gateway, RAG, assistants,
 * drift, governance and `run_agent` (built-in agents, `src/agents/`).
 */
const readTools = plainReadTools.map(governed);
const writeTools = plainWriteTools.map(governed);

export const TOOLS: ToolDefinition[] = [...readTools, ...writeTools];

export const READ_TOOL_COUNT = readTools.length;
export const WRITE_TOOL_COUNT = writeTools.length;
export const DESTRUCTIVE_TOOL_COUNT = writeTools.filter((tool) => tool.destructive).length;
export const TOOL_COUNT = TOOLS.length;
/** What a server without `GRAAL_MCP_ALLOW_DESTRUCTIVE=1` registers. */
export const DEFAULT_TOOL_COUNT = TOOL_COUNT - DESTRUCTIVE_TOOL_COUNT;

/** The tools a session registers, according to the operator's option. */
export function exposedTools(allowDestructive: boolean, profile?: McpProfile): ToolDefinition[] {
  if (profile === 'read') return TOOLS.filter((tool) => tool.readOnly && !tool.destructive);
  return allowDestructive ? TOOLS : TOOLS.filter((tool) => !tool.destructive);
}

/**
 * Profile of a session, chosen by the caller with `?profile=read` on the server URL: only the read
 * tools, no write or destructive tool, even if the operator has opened the destructive ones. It only
 * RESTRICTS (never one tool more than the server exposes); permissions remain those of the token. It is
 * the door for clients that must write nothing, for example an Agentic Platform assistant (DA1).
 */
export type McpProfile = 'read';

/** `undefined` when the parameter is absent; throws on an unknown value (refused, never ignored). */
export function parseProfile(value: string | null): McpProfile | undefined {
  if (value === null || value === '') return undefined;
  if (value === 'read') return 'read';
  throw new RangeError(`Unknown profile "${value.slice(0, 32)}": only \`read\` exists.`);
}

export { readTools, writeTools };
export * from './types.ts';
