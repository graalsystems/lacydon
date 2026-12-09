// SPDX-License-Identifier: Apache-2.0
import { StdioServerTransport } from '@modelcontextprotocol/sdk/server/stdio.js';
import { TokenProvider } from '../auth/token.ts';
import type { ServerConfig } from '../config.ts';
import { openSession } from '../server.ts';

/**
 * Transport stdio — c'est la forme utilisée par le dogfooding (`.mcp.json` à la racine du dépôt).
 * Le tenant vient de l'environnement : une session stdio = un tenant, point.
 *
 * Rien ne doit jamais être écrit sur stdout : c'est le canal JSON-RPC. Les traces vont sur stderr.
 */
export async function startStdio(config: ServerConfig): Promise<void> {
  const tokens = new TokenProvider(config);
  const server = openSession(config, tokens, process.env['GRAAL_MCP_TENANT']);
  await server.connect(new StdioServerTransport());
}
