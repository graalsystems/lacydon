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
 * `?profile=read` profile (DA1, "talk to your data"): a client that must write nothing, like an
 * assistant of the Agentic Platform, sees NO write tool. The test fails if the filter goes:
 * without it, `create_job` would be listed and callable with the person's token.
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
      // The destructive tools are OPENED by the operator: the read profile hides them anyway.
      GRAAL_MCP_ALLOW_DESTRUCTIVE: '1',
      GRAAL_MCP_TENANTS: JSON.stringify([
        {
          tenant: 'energie-demo',
          realm: 'energie-demo',
          clientId: 'agent-mcp',
          clientSecret: 'not-a-real-test-secret',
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
  it('lists only read tools, and those of the DA1 user journey', async () => {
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
    // Testing a kerberized or http-in-run connection launches a run (write since 2026-11-26).
    expect(names).not.toContain('test_connection');
    expect(tools).toHaveLength(READ_TOOL_COUNT);
    await c.close();
  });

  it('without the parameter, the full catalog remains exposed (the profile changes nothing by default)', async () => {
    const c = await client();
    const { tools } = await c.listTools();
    expect(tools.length).toBeGreaterThan(READ_TOOL_COUNT);
    expect(exposedTools(false)).toHaveLength(DEFAULT_TOOL_COUNT);
    await c.close();
  });

  it('a write tool called anyway is unknown to the server', async () => {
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

  it('an unknown profile is refused with 400, never ignored', async () => {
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
