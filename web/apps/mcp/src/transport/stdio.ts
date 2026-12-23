// SPDX-License-Identifier: Apache-2.0
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { TokenProvider } from '../auth/token.ts';
import type { ServerConfig } from '../config.ts';
import { openSession } from '../server.ts';

/**
 * stdio transport — it is the shape used by dogfooding (`.mcp.json` at the root of the repository).
 * The tenant comes from the environment: one stdio session = one tenant, period.
 *
 * Nothing must ever be written to stdout: it is the JSON-RPC channel. Traces go to stderr.
 */
export async function startStdio(config: ServerConfig): Promise<void> {
  const tokens = new TokenProvider(config);
  const server = openSession(config, tokens, process.env['GRAAL_MCP_TENANT']);
  await server.connect(new StdioServerTransport());
}
