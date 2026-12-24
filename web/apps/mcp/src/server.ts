// SPDX-License-Identifier: Apache-2.0
import { McpServer } from '@modelcontextprotocol/sdk/server/mcp.js';
import type { CallToolResult } from '@modelcontextprotocol/sdk/types.js';
import { GraalApiClient } from './api/client.ts';
import type { TokenSource } from './auth/token.ts';
import { resolveTenant, type ServerConfig, type TenantConfig } from './config.ts';
import { createNotifier } from './notify.ts';
import { instrumentToolCall, type TraceContext } from './telemetry.ts';
import { exposedTools, type McpProfile } from './tools/index.ts';
import { invokeTool } from './tools/governance.ts';
import { registerCatalogResources } from './resources.ts';
import type { ToolContext, ToolDefinition } from './tools/index.ts';

/**
 * Builds an MCP server **bound to a single tenant**.
 *
 * The tenant is resolved once, when the session opens (environment variable in stdio,
 * `X-Graal-Tenant` header in HTTP) and is never a tool argument: an agent therefore cannot
 * change tenant along the way.
 */

export const SERVER_NAME = 'graal';
export const SERVER_VERSION = '0.1.0';

/** Server instructions: they tell the model what is exposed to THIS session. */
export function instructions(tools: ToolDefinition[], allowDestructive: boolean): string {
  const read = tools.filter((t) => t.readOnly).length;
  const destructive = tools.filter((t) => t.destructive).length;
  const write = tools.length - read;
  return [
    'MCP server of the graal data & AI platform.',
    '',
    `${tools.length} tools: ${read} read, ${write} write${destructive ? ` (including ${destructive} destructive)` : ''}.`,
    allowDestructive
      ? 'Destructive tools (stopping a run or a backfill, deleting a workspace, files or a trigger) are opened by the operator: call them only on an explicit request from the user.'
      : 'No destructive tool is exposed on this server: an agent neither stops nor deletes anything (GRAAL_MCP_ALLOW_DESTRUCTIVE is not set).',
    '',
    'The tenant is carried by the server’s credentials, never by an argument: no tool takes one.',
    'Every write action pushes a notification visible live in the console, with the actor agent-mcp.',
    'No tool returns the value of a secret, a token or a key: list_secrets only gives names.',
    'Only exception: create_trigger returns ONCE the signing secret of the webhook it just created; pass it to the user, do not copy it anywhere else.',
    'A data connection (create_connection) designates its secret by secret_id: no tool accepts or returns its value.',
    '',
    'Data: search_catalog (facets) → get_table (columns, qualified_name) → preview_table → query_sql with that',
    'qualified_name. Never guess the SQL name of a table: a table without a qualified_name cannot be queried.',
    '',
    'Workflows: validate_workflow → create_workflow (or update_workflow, by name) → run_workflow →',
    'get_workflow_run_steps (outputs, progress). An approval step is only decided (decide_workflow_step) on',
    'the user’s explicit instruction.',
    '',
    'Errors: a tool that answers `kind: "feature_disabled"` (HTTP 501) reports a feature disabled on this',
    'installation. This is a legitimate answer of the contract, not an outage: do not retry, take another route.',
    '',
    'Governance: graal-api applies the agent’s policy. An action subject to approval returns',
    '`status: "pending_approval"` with an `approval_id`: nothing was executed. Follow get_approval_status, then',
    'call the same tool again with the same arguments and `approval_id` once the request is "approved".',
    'Refusals (`agent_revoked`, `agent_not_allowed`, `agent_outside_hours`, `agent_rate_limited`, `agent_compute_not_allowed`, `agent_cost_limit`, `agent_capacity_limit`) cannot be worked around.',
  ].join('\n');
}

export type SessionOptions = {
  /** `read`: only the read tools are registered (`?profile=read`, see `tools/index.ts`). */
  profile?: McpProfile;
  config: ServerConfig;
  tenant: TenantConfig;
  tokens: TokenSource;
  /** The incoming `traceparent` of the HTTP request (already validated), reused by each tool call. */
  inboundTrace?: TraceContext | undefined;
};

export function createToolContext(options: SessionOptions): ToolContext {
  const api = new GraalApiClient(options.config, options.tenant, options.tokens);
  return { api, tenant: options.tenant, notify: createNotifier(api, options.config.notify) };
}

function asResult(payload: unknown, isError: boolean): CallToolResult {
  // The safety net (no value stored under a secret name comes out, success or error) has already
  // been applied by `invokeTool`; applying it again here would mask the `RevealedSecret` that a
  // `revealsSecret` tool (create_trigger, webhook secret returned once) was allowed to return.
  return {
    content: [{ type: 'text', text: JSON.stringify(payload, null, 2) }],
    ...(isError ? { isError: true } : {}),
  };
}

/**
 * Each tool call goes through `instrumentToolCall` (`src/telemetry.ts`): a JSON line on
 * stderr (name, read-only, duration, outcome, tenant, traceId — NEVER the arguments or the result),
 * the two Prometheus metrics, and a W3C `traceparent` set on all the tool's requests.
 */
function register(
  server: McpServer,
  tool: ToolDefinition,
  context: ToolContext,
  traceSampleRatio: number,
  inboundTrace?: TraceContext,
): void {
  server.registerTool(
    tool.name,
    {
      title: tool.title,
      description: tool.description,
      inputSchema: tool.inputShape,
      annotations: {
        title: tool.title,
        readOnlyHint: tool.readOnly,
        // Only the tools marked `destructive` are, and they are only registered opt-in.
        destructiveHint: tool.destructive === true,
        idempotentHint: tool.readOnly || tool.idempotent === true,
        openWorldHint: true,
      },
    },
    async (args: unknown): Promise<CallToolResult> => {
      const { payload, isError } = await instrumentToolCall(
        {
          tool: tool.name,
          readOnly: tool.readOnly,
          tenant: context.tenant.tenant,
          sampleRatio: traceSampleRatio,
          inbound: inboundTrace,
        },
        () => invokeTool(tool, context, args, { allowReveal: tool.revealsSecret === true }),
      );
      return asResult(payload, isError);
    },
  );
}

/** MCP server ready to be plugged into a transport. */
export function createServer(options: SessionOptions): McpServer {
  const allowDestructive = options.config.allowDestructive;
  const tools = exposedTools(allowDestructive, options.profile);
  const server = new McpServer(
    { name: SERVER_NAME, version: SERVER_VERSION },
    { capabilities: { tools: {} }, instructions: instructions(tools, allowDestructive) },
  );
  const context = createToolContext(options);
  for (const tool of tools)
    register(server, tool, context, options.config.traceSampleRatio, options.inboundTrace);
  // The catalog and glossary as resources, for a knowledge base (ADR 0123): reads,
  // served to every profile, under the session's identity like the tools.
  registerCatalogResources(server, context);
  return server;
}

/** Opens a session for a given tenant: throws `UnknownTenantError` if the tenant is unknown. */
export function openSession(
  config: ServerConfig,
  tokens: TokenSource,
  requestedTenant?: string,
  profile?: McpProfile,
  inboundTrace?: TraceContext,
): McpServer {
  const tenant = resolveTenant(config, requestedTenant);
  return createServer({
    config,
    tenant,
    tokens,
    ...(profile ? { profile } : {}),
    ...(inboundTrace ? { inboundTrace } : {}),
  });
}
