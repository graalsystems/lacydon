// SPDX-License-Identifier: Apache-2.0
import { loadConfig, redact } from './config.ts';
import { startHttp } from './transport/http.ts';
import { startStdio } from './transport/stdio.ts';
import { startMetricsServer } from './telemetry.ts';
import { DESTRUCTIVE_TOOL_COUNT, TOOL_COUNT } from './tools/index.ts';

/**
 * Point d'entrée du serveur MCP graal.
 *
 *   graal-mcp            → transport stdio (dogfooding, `.mcp.json`)
 *   graal-mcp --http     → transport Streamable HTTP (démo, preflight)
 *   graal-mcp --tools    → liste les outils et l'opération du contrat derrière chacun
 *   graal-mcp --agent <nom> --project <id> --input "…"  → lance un agent intégré, résultat JSON sur stdout
 *
 * En stdio, **stdout appartient au protocole** : toute trace passe par stderr.
 */
const log = (line: string) => process.stderr.write(`${line}\n`);

async function main(): Promise<void> {
  const argv = process.argv.slice(2);

  if (argv.includes('--tools')) {
    const { TOOLS } = await import('./tools/index.ts');
    for (const tool of TOOLS) {
      const ops = tool.operations.map((op) => `${op.method} ${op.path} (${op.operationId})`).join(' · ');
      const kind = tool.readOnly ? 'lecture    ' : tool.destructive ? 'destructif ' : 'écriture   ';
      log(`${kind} ${tool.name.padEnd(22)} ${ops}`);
    }
    log(
      `${TOOL_COUNT} outils, dont ${DESTRUCTIVE_TOOL_COUNT} destructifs enregistrés seulement avec GRAAL_MCP_ALLOW_DESTRUCTIVE=1.`,
    );
    return;
  }

  if (argv[0] === '--agent') {
    const { runAgentCli } = await import('./agents/cli.ts');
    process.exitCode = await runAgentCli(argv, process.env, (text) => process.stdout.write(`${text}\n`), log);
    return;
  }

  const config = loadConfig();

  // Listener SÉPARÉ du port principal (que l'ingress route en entier) ; vide = aucun.
  if (config.metricsPort !== undefined) {
    const metrics = await startMetricsServer(config.metricsPort, config.httpHost);
    log(`métriques Prometheus sur http://${config.httpHost}:${metrics.port}/metrics`);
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
