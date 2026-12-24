// SPDX-License-Identifier: Apache-2.0
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';

/**
 * Preflight smoke test (demo scenario §6, check 6: "`list_projects` answers with the agent's
 * account"). Talks to the MCP server **already running** over HTTP, as Claude will: nothing is
 * simulated, neither the token nor the API.
 *
 *   node web/apps/mcp/scripts/smoke.ts            (or: pnpm -C web/apps/mcp smoke)
 *
 * Variables:
 * - `GRAAL_MCP_URL`     MCP entry point (default `http://127.0.0.1:7332/mcp`);
 * - `GRAAL_MCP_TENANT`  requested tenant (`X-Graal-Tenant` header), otherwise the server's default tenant;
 * - `GRAAL_MCP_BEARER`  token to present ("presented token" mode), otherwise graal Application mode;
 * - `GRAAL_MCP_SMOKE_PROJECT`  name or identifier of a project that MUST be visible (demo: `previsions`).
 *
 * Exit codes, for `dev/seed/preflight.sh`:
 *   0 green · 1 `list_projects` returned a tool error · 2 MCP server unreachable ·
 *   3 session refused (unknown tenant, token required) · 4 expected project missing.
 */
const url = process.env['GRAAL_MCP_URL'] ?? 'http://127.0.0.1:7332/mcp';
const tenant = process.env['GRAAL_MCP_TENANT'];
const bearer = process.env['GRAAL_MCP_BEARER'];
const expectedProject = process.env['GRAAL_MCP_SMOKE_PROJECT'];

const out = (line: string) => process.stdout.write(`${line}\n`);
const fail = (code: number, line: string): never => {
  process.stderr.write(`smoke MCP : ${line}\n`);
  process.exit(code);
};

async function main(): Promise<void> {
  const healthz = new URL('/healthz', url);
  let health: { tools?: number };
  try {
    const response = await fetch(healthz, { signal: AbortSignal.timeout(5_000) });
    if (!response.ok) fail(2, `${healthz} → HTTP ${response.status}`);
    health = (await response.json()) as typeof health;
  } catch (error) {
    return fail(
      2,
      `MCP server unreachable at ${healthz} (${error instanceof Error ? error.message : String(error)})`,
    );
  }

  const headers: Record<string, string> = {
    ...(tenant ? { 'X-Graal-Tenant': tenant } : {}),
    ...(bearer ? { Authorization: `Bearer ${bearer}` } : {}),
  };
  const client = new Client({ name: 'smoke-preflight', version: '0.1.0' });
  try {
    await client.connect(new StreamableHTTPClientTransport(new URL(url), { requestInit: { headers } }));
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    // The transport returns the JSON-RPC body of the refused session (`kind` unknown_tenant for an
    // unknown tenant, the BearerRequired message when the caller's token is required).
    const refused = /unknown_tenant|caller.s token|HTTP 40[13]/.test(message);
    return fail(refused ? 3 : 2, `MCP session refused: ${message}`);
  }

  const result = await client.callTool({ name: 'list_projects', arguments: {} });
  const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
  let payload: {
    tenant?: string;
    total?: number;
    projects?: Array<{ id?: string; name?: string }>;
    message?: string;
    kind?: string;
  };
  try {
    payload = JSON.parse(text) as typeof payload;
  } catch {
    payload = { message: text };
  }
  await client.close();

  if (result.isError) {
    return fail(1, `list_projects → ${payload.kind ?? 'error'}: ${payload.message ?? text}`);
  }
  const projects = payload.projects ?? [];
  if (expectedProject && !projects.some((p) => p.id === expectedProject || p.name === expectedProject)) {
    return fail(
      4,
      `project "${expectedProject}" missing (${projects.map((p) => p.name ?? p.id).join(', ') || 'no project'})`,
    );
  }
  out(
    `smoke MCP: ok — tenant ${payload.tenant}, ${payload.total} project(s)` +
      `${expectedProject ? `, "${expectedProject}" visible` : ''}, ${health.tools} tools, ${bearer ? 'presented token' : 'graal Application'} (${url})`,
  );
}

await main();
