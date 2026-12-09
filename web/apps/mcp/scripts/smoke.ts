// SPDX-License-Identifier: Apache-2.0
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';

/**
 * Smoke du preflight (scénario de démo §6, contrôle 6 : « `list_projects` répond avec le compte
 * de l'agent »). Parle au serveur MCP **déjà lancé** en HTTP, comme Claude le fera : rien n'est
 * simulé, ni le jeton, ni l'API.
 *
 *   node web/apps/mcp/scripts/smoke.ts            (ou : pnpm -C web/apps/mcp smoke)
 *
 * Variables :
 * - `GRAAL_MCP_URL`     point d'entrée MCP (défaut `http://127.0.0.1:7332/mcp`) ;
 * - `GRAAL_MCP_TENANT`  tenant demandé (en-tête `X-Graal-Tenant`), sinon le tenant par défaut du serveur ;
 * - `GRAAL_MCP_BEARER`  jeton à présenter (mode « jeton présenté »), sinon mode Application graal ;
 * - `GRAAL_MCP_SMOKE_PROJECT`  nom ou identifiant d'un projet qui DOIT être visible (démo : `previsions`).
 *
 * Codes de sortie, pour `dev/seed/preflight.sh` :
 *   0 vert · 1 `list_projects` a rendu une erreur d'outil · 2 serveur MCP injoignable ·
 *   3 session refusée (tenant inconnu, jeton exigé) · 4 projet attendu absent.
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
      `serveur MCP injoignable sur ${healthz} (${error instanceof Error ? error.message : String(error)})`,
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
    // Le transport remonte le corps JSON-RPC de la session refusée (`kind` unknown_tenant pour un
    // tenant inconnu, le message de BearerRequired quand le jeton de l'appelant est exigé).
    const refused = /unknown_tenant|jeton de l.appelant|HTTP 40[13]/.test(message);
    return fail(refused ? 3 : 2, `session MCP refusée : ${message}`);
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
    return fail(1, `list_projects → ${payload.kind ?? 'erreur'} : ${payload.message ?? text}`);
  }
  const projects = payload.projects ?? [];
  if (expectedProject && !projects.some((p) => p.id === expectedProject || p.name === expectedProject)) {
    return fail(
      4,
      `projet « ${expectedProject} » absent (${projects.map((p) => p.name ?? p.id).join(', ') || 'aucun projet'})`,
    );
  }
  out(
    `smoke MCP : ok — tenant ${payload.tenant}, ${payload.total} projet(s)` +
      `${expectedProject ? `, « ${expectedProject} » visible` : ''}, ${health.tools} outils, ${bearer ? 'jeton présenté' : 'Application graal'} (${url})`,
  );
}

await main();
