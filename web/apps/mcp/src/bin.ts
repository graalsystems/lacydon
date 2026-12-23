// SPDX-License-Identifier: Apache-2.0
import { loadConfig, redact } from './config.ts';
import { startHttp } from './transport/http.ts';
import { startStdio } from './transport/stdio.ts';
import { startMetricsServer } from './telemetry.ts';
import { DESTRUCTIVE_TOOL_COUNT, TOOL_COUNT } from './tools/index.ts';

/**
 * Entry point of the graal MCP server.
 *
 *   graal-mcp            → stdio transport (dogfooding, `.mcp.json`)
 *   graal-mcp --http     → Streamable HTTP transport (demo, preflight)
 *   graal-mcp --tools    → lists the tools and the contract operation behind each one
 *   graal-mcp --agent <name> --project <id> --input "…"  → runs a built-in agent, JSON result on stdout
 *
 * In stdio, **stdout belongs to the protocol**: every trace goes through stderr.
 */
const log = (line: string) => process.stderr.write(`${line}\n`);

async function main(): Promise<void> {
  const argv = process.argv.slice(2);

  if (argv.includes('--tools')) {
    const { TOOLS } = await import('./tools/index.ts');
    for (const tool of TOOLS) {
      const ops = tool.operations.map((op) => `${op.method} ${op.path} (${op.operationId})`).join(' · ');
      const kind = tool.readOnly ? 'read    ' : tool.destructive ? 'destructif ' : 'write      ';
      log(`${kind} ${tool.name.padEnd(22)} ${ops}`);
    }
    log(
      `${TOOL_COUNT} tools, including ${DESTRUCTIVE_TOOL_COUNT} destructive ones registered only with GRAAL_MCP_ALLOW_DESTRUCTIVE=1.`,
    );
    return;
  }

  if (argv[0] === '--agent') {
    const { runAgentCli } = await import('./agents/cli.ts');
    process.exitCode = await runAgentCli(argv, process.env, (text) => process.stdout.write(`${text}\n`), log);
    return;
  }

  const config = loadConfig();

  // Listener SEPARATE from the main port (which the ingress routes entirely); empty = none.
  if (config.metricsPort !== undefined) {
    const metrics = await startMetricsServer(config.metricsPort, config.httpHost);
    log(`Prometheus metrics on http://${config.httpHost}:${metrics.port}/metrics`);
  }

  if (argv.includes('--http')) {
    log(JSON.stringify(redact(config)));
    await startHttp(config, log);
    return;
  }

  await startStdio(config);
}

main().catch((error: unknown) => {
  log(`graal-mcp: ${error instanceof Error ? error.message : String(error)}`);
  process.exitCode = 1;
});
