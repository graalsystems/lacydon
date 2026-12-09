// SPDX-License-Identifier: Apache-2.0
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { loadConfig } from '../src/config.ts';
import { fake } from '../src/testing/fake-api.ts';
import { startFakeApi } from '../src/testing/serve-fake-api.ts';
import { startHttp, type HttpServerHandle } from '../src/transport/http.ts';
import { DEFAULT_TOOL_COUNT, exposedTools, parseProfile, READ_TOOL_COUNT } from '../src/tools/index.ts';

/**
 * Profil `?profile=read` (DA1, « talk to your data ») : un client qui ne doit rien écrire, comme un
 * assistant de l'Agentic Platform, ne voit AUCUN outil d'écriture. Le test échoue si le filtre saute :
 * sans lui, `create_job` serait listé et appelable avec le jeton de la personne.
 */

let api: Awaited<ReturnType<typeof startFakeApi>>;
let mcp: HttpServerHandle;

beforeAll(async () => {
  api = await startFakeApi(0);
  mcp = await startHttp(
    loadConfig({
      GRAAL_API_URL: api.url,
      GRAAL_KEYCLOAK_URL: api.url,
      GRAAL_MCP_PORT: '0',
      // Les destructifs sont OUVERTS par l'exploitant : le profil de lecture les masque quand même.
      GRAAL_MCP_ALLOW_DESTRUCTIVE: '1',
      GRAAL_MCP_TENANTS: JSON.stringify([
        {
          tenant: 'energie-demo',
          realm: 'energie-demo',
          clientId: 'agent-mcp',
          clientSecret: 'secret-de-test-non-reel',
        },
      ]),
    } as NodeJS.ProcessEnv),
  );
});
afterAll(async () => {
  await mcp.close();
  await api.close();
});
beforeEach(() => fake.reset());

async function client(query = ''): Promise<Client> {
  const transport = new StreamableHTTPClientTransport(new URL(`${mcp.url}${query}`), {
    requestInit: { headers: { 'X-Graal-Tenant': 'energie-demo' } },
  });
  const c = new Client({ name: 'test-profile', version: '0.0.0' });
  await c.connect(transport);
  return c;
}

describe('profil de lecture (?profile=read)', () => {
  it('ne liste que des outils de lecture, et ceux de la parcours DA1', async () => {
    const c = await client('?profile=read');
    const { tools } = await c.listTools();
    const names = tools.map((t) => t.name);
    expect(tools.every((t) => t.annotations?.readOnlyHint === true)).toBe(true);
    expect(tools.every((t) => t.annotations?.destructiveHint !== true)).toBe(true);
    for (const need of [
      'search_catalog',
      'get_table',
      'get_table_history',
      'get_lineage',
      'list_glossary_terms',
      'query_sql',
    ]) {
      expect(names).toContain(need);
    }
    expect(names).not.toContain('create_job');
    expect(names).not.toContain('run_job');
    // Le test d'une connexion kerbérisée ou http en run lance un run (écriture depuis le 2026-11-26).
    expect(names).not.toContain('test_connection');
    expect(tools).toHaveLength(READ_TOOL_COUNT);
    await c.close();
  });

  it('sans le paramètre, le catalogue complet reste exposé (le profil ne change rien par défaut)', async () => {
    const c = await client();
    const { tools } = await c.listTools();
    expect(tools.length).toBeGreaterThan(READ_TOOL_COUNT);
    expect(exposedTools(false)).toHaveLength(DEFAULT_TOOL_COUNT);
    await c.close();
  });

  it('un outil d’écriture appelé quand même est inconnu du serveur', async () => {
    const c = await client('?profile=read');
    const result = await c
      .callTool({
        name: 'create_job',
        arguments: { project_id: 'prj_conso', name: 'x', type: 'bash', lines: ['echo'] },
      })
      .catch((e: unknown) => e);
    const refused = result instanceof Error || (result as { isError?: boolean }).isError === true;
    expect(refused).toBe(true);
    expect(fake.notifications()).toHaveLength(0);
    await c.close();
  });

  it('un profil inconnu est refusé en 400, jamais ignoré', async () => {
    const response = await fetch(`${mcp.url}?profile=admin`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        'X-Graal-Tenant': 'energie-demo',
      },
      body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/list' }),
    });
    expect(response.status).toBe(400);
    expect(() => parseProfile('admin')).toThrow(RangeError);
    expect(parseProfile(null)).toBeUndefined();
  });
});
