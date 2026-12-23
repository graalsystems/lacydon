// SPDX-License-Identifier: Apache-2.0
import { request } from 'node:http';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { StreamableHTTPClientTransport } from '@modelcontextprotocol/sdk/client/streamableHttp.js';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { afterAll, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest';
import { loadConfig } from '../src/config.ts';
import { fake, fakeToken } from '../src/testing/fake-api.ts';
import { startFakeApi } from '../src/testing/serve-fake-api.ts';
import { startHttp, type HttpServerHandle } from '../src/transport/http.ts';
import { DEFAULT_TOOL_COUNT } from '../src/tools/index.ts';

/**
 * The HTTP transport, for real: two Node servers on real ports (the fake `graal-api`
 * and the MCP server), an MCP client that speaks Streamable HTTP. It is the shape required by the
 * demo preflight ("MCP server over HTTP, reachable, list_projects smoke test green").
 *
 * Ports: the fake API and the MCP server take a free port assigned by the system (`0`),
 * so as not to conflict with 5173 (console), 4321 (site) or 7332/7333 (default values).
 */

let api: Awaited<ReturnType<typeof startFakeApi>>;
let mcp: HttpServerHandle;

beforeAll(async () => {
  api = await startFakeApi(0);
  const config = loadConfig({
    GRAAL_API_URL: api.url,
    GRAAL_KEYCLOAK_URL: api.url,
    GRAAL_MCP_PORT: '0',
    GRAAL_MCP_TENANTS: JSON.stringify([
      {
        tenant: 'energie-demo',
        realm: 'energie-demo',
        clientId: 'agent-mcp',
        clientSecret: 'not-a-real-test-secret',
      },
    ]),
  } as NodeJS.ProcessEnv);
  mcp = await startHttp(config);
});

afterAll(async () => {
  await mcp.close();
  await api.close();
});

beforeEach(() => fake.reset());

async function client(tenant?: string): Promise<Client> {
  const transport = new StreamableHTTPClientTransport(new URL(mcp.url), {
    requestInit: tenant ? { headers: { 'X-Graal-Tenant': tenant } } : {},
  });
  const mcpClient = new Client({ name: 'test-http-agent', version: '0.0.0' });
  await mcpClient.connect(transport);
  return mcpClient;
}

describe('transport Streamable HTTP', () => {
  it('/healthz answers without touching the API, and says nothing about the configuration', async () => {
    const before = api.requests();
    const response = await fetch(`${mcp.url.replace('/mcp', '')}/healthz`);
    expect(response.status).toBe(200);
    const text = await response.text();
    // Review of 2026-09-27: the unauthenticated probe published the list of served tenants.
    expect(JSON.parse(text)).toStrictEqual({
      status: 'ok',
      server: 'graal',
      version: '0.1.0',
      tools: DEFAULT_TOOL_COUNT,
    });
    expect(text).not.toContain('energie-demo');
    expect(text).not.toMatch(/tenant|auth|agent-mcp/i);
    expect(api.requests()).toBe(before);
  });

  it('a real MCP client discovers the tools over HTTP (without the destructive ones, by default)', async () => {
    const mcpClient = await client();
    const { tools } = await mcpClient.listTools();
    expect(tools).toHaveLength(DEFAULT_TOOL_COUNT);
    await mcpClient.close();
  });

  it('list_projects answers over HTTP — this is the preflight smoke test', async () => {
    const mcpClient = await client('energie-demo');
    const result = await mcpClient.callTool({ name: 'list_projects', arguments: {} });
    const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
    expect(JSON.parse(text).projects).toHaveLength(2);
    await mcpClient.close();
  });

  it('a chain of writes goes through end to end and leaves its notifications', async () => {
    const mcpClient = await client('energie-demo');
    const read = async (name: string, args: Record<string, unknown>) => {
      const result = await mcpClient.callTool({ name, arguments: args });
      return JSON.parse((result.content as Array<{ text?: string }>)[0]?.text ?? '{}');
    };
    const created = await read('create_job', {
      project_id: 'prj_conso',
      name: 'aggregate-grand-est',
      type: 'bash',
      lines: ['echo "Grand Est aggregate"'],
    });
    const run = await read('run_job', { job_id: created.job_id });
    const scheduled = await read('schedule_job', { job_id: created.job_id, cron_expression: '0 7 * * 1' });

    expect(created.notified && run.notified && scheduled.notified).toBe(true);
    expect(fake.notifications().map((n) => (n['vars'] as { action: string }).action)).toEqual([
      'create_job',
      'run_job',
      'schedule_job',
    ]);
    await mcpClient.close();
  });

  it('an unknown tenant is refused the session with HTTP 403', async () => {
    const response = await fetch(mcp.url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        'X-Graal-Tenant': 'northern-council',
      },
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 1,
        method: 'initialize',
        params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'x', version: '0' } },
      }),
    });
    expect(response.status).toBe(403);
    const body = (await response.json()) as { error: { kind: string; message: string } };
    expect(body.error.kind).toBe('unknown_tenant');
    expect(body.error.message).toContain('northern-council');
  });

  it('an unknown route is refused without a leak', async () => {
    const response = await fetch(`${mcp.url.replace('/mcp', '')}/`);
    expect(response.status).toBe(404);
  });
});

describe('authentication', () => {
  it('“presented token” mode: the tenant comes from the token’s realm, not from a header', async () => {
    const transport = new StreamableHTTPClientTransport(new URL(mcp.url), {
      requestInit: {
        headers: { Authorization: `Bearer ${fakeToken(api.url, 'energie-demo', 'agent-mcp')}` },
      },
    });
    const mcpClient = new Client({ name: 'bearer-agent', version: '0.0.0' });
    await mcpClient.connect(transport);
    const result = await mcpClient.callTool({ name: 'list_projects', arguments: {} });
    const payload = JSON.parse((result.content as Array<{ text?: string }>)[0]?.text ?? '{}');
    expect(payload.tenant).toBe('energie-demo');
    await mcpClient.close();
  });

  it('a token from an unknown realm cannot open a session', async () => {
    const response = await fetch(mcp.url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        Authorization: `Bearer ${fakeToken(api.url, 'northern-council', 'agent-mcp')}`,
      },
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 1,
        method: 'initialize',
        params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'x', version: '0' } },
      }),
    });
    expect(response.status).toBe(403);
    const body = (await response.json()) as { error: { kind: string; message: string } };
    expect(body.error.kind).toBe('unknown_tenant');
    expect(body.error.message).toContain('northern-council');
  });

  it('GRAAL_MCP_REQUIRE_BEARER=1: without a token, the session is refused with 401', async () => {
    const strict = await startHttp(
      loadConfig({
        GRAAL_API_URL: api.url,
        GRAAL_KEYCLOAK_URL: api.url,
        GRAAL_MCP_PORT: '0',
        GRAAL_MCP_REQUIRE_BEARER: '1',
        // No secret: this server can issue nothing, it only relays.
        GRAAL_MCP_TENANTS: JSON.stringify([
          { tenant: 'energie-demo', realm: 'energie-demo', clientId: 'agent-mcp' },
        ]),
      } as NodeJS.ProcessEnv),
    );
    const response = await fetch(strict.url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'application/json, text/event-stream' },
      body: JSON.stringify({
        jsonrpc: '2.0',
        id: 1,
        method: 'initialize',
        params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 'x', version: '0' } },
      }),
    });
    expect(response.status).toBe(401);
    await strict.close();
  });

  it('refuses to listen outside loopback with the server credentials', async () => {
    await expect(
      startHttp(
        loadConfig({
          GRAAL_API_URL: api.url,
          GRAAL_KEYCLOAK_URL: api.url,
          GRAAL_MCP_PORT: '0',
          GRAAL_MCP_HOST: '0.0.0.0',
          GRAAL_MCP_TENANTS: JSON.stringify([
            { tenant: 'energie-demo', realm: 'energie-demo', clientId: 'a', clientSecret: 'b' },
          ]),
        } as NodeJS.ProcessEnv),
      ),
    ).rejects.toThrow(/outside loopback/);
  });
});

// --- transport guards: DNS rebinding and body size (review of 2026-09-27, C2 (c)) -------------

type RawResponse = { status: number; headers: Record<string, string | string[] | undefined>; text: string };

/**
 * Raw `POST` through `node:http`: `fetch` does not let you choose the `Host` header, and that is what
 * a DNS rebinding attack forges. `chunks` sends the body as `Transfer-Encoding: chunked`,
 * without `Content-Length`: the limit must also hold when the size is not announced.
 */
function rawPost(
  target: string,
  headers: Record<string, string>,
  body: string | string[],
): Promise<RawResponse> {
  const url = new URL(target);
  const chunked = Array.isArray(body);
  return new Promise((resolve, reject) => {
    const req = request(
      {
        host: url.hostname,
        port: url.port,
        path: url.pathname,
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json, text/event-stream',
          'X-Graal-Tenant': 'energie-demo',
          ...(chunked ? {} : { 'Content-Length': String(Buffer.byteLength(body)) }),
          ...headers,
        },
      },
      (res) => {
        const chunks: Buffer[] = [];
        res.on('data', (chunk: Buffer) => chunks.push(chunk));
        res.on('end', () =>
          resolve({
            status: res.statusCode ?? 0,
            headers: res.headers,
            text: Buffer.concat(chunks).toString('utf8'),
          }),
        );
      },
    );
    req.on('error', reject);
    if (chunked) {
      for (const chunk of body) req.write(chunk);
      req.end();
    } else req.end(body);
  });
}

/** The call measured by the review: `tools/call list_projects`, without prior `initialize`. */
const LIST_PROJECTS = JSON.stringify({
  jsonrpc: '2.0',
  id: 1,
  method: 'tools/call',
  params: { name: 'list_projects', arguments: {} },
});

/** A JSON-RPC `ping` padded to exactly `bytes` bytes. */
function pingOfSize(bytes: number): string {
  const skeleton = JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'ping', params: { _pad: '' } });
  return skeleton.replace('"_pad":""', `"_pad":"${'x'.repeat(bytes - Buffer.byteLength(skeleton))}"`);
}

const ONE_MIB = 1_048_576;

describe('transport guards: DNS rebinding', () => {
  it('control: the same request with a legitimate Host does reach the API (the counter sees the call)', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, {}, LIST_PROJECTS);
    expect(response.status).toBe(200);
    expect(response.text).toContain('conso-energie');
    expect(api.requests()).toBeGreaterThan(before);
  });

  it('foreign Host ("attacker.example") → 403, and no call to the fake API', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, { Host: 'attacker.example' }, LIST_PROJECTS);
    expect(response.status).toBe(403);
    const body = JSON.parse(response.text) as { jsonrpc: string; error: { code: number; message: string } };
    expect(body.jsonrpc).toBe('2.0');
    expect(body.error.code).toBe(-32000);
    expect(body.error.message).toContain('attacker.example');
    expect(response.text).not.toContain('conso-energie');
    expect(api.requests()).toBe(before);
  });

  it('foreign Host with the RIGHT port → 403: the name matters, not the port', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, { Host: `attacker.example:${mcp.port}` }, LIST_PROJECTS);
    expect(response.status).toBe(403);
    expect(api.requests()).toBe(before);
  });

  it('the exact measurement of the review (attacker’s Host AND Origin) → 403, no call', async () => {
    const before = api.requests();
    const response = await rawPost(
      mcp.url,
      { Host: 'attacker.example', Origin: 'http://attacker.example' },
      LIST_PROJECTS,
    );
    expect(response.status).toBe(403);
    expect(api.requests()).toBe(before);
  });

  it('foreign Origin (legitimate Host) → 403, and no call to the fake API', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, { Origin: 'http://attacker.example' }, LIST_PROJECTS);
    expect(response.status).toBe(403);
    expect(JSON.parse(response.text).error.message).toContain('attacker.example');
    expect(api.requests()).toBe(before);
  });

  it('Origin "null" (local file, sandboxed iframe) → 403', async () => {
    const response = await rawPost(mcp.url, { Origin: 'null' }, LIST_PROJECTS);
    expect(response.status).toBe(403);
  });

  it('even the loopback as Origin is refused by default: no browser is expected', async () => {
    const response = await rawPost(mcp.url, { Origin: `http://127.0.0.1:${mcp.port}` }, LIST_PROJECTS);
    expect(response.status).toBe(403);
  });

  it('the guards come before the session: an unknown tenant under a foreign Host remains a guard 403', async () => {
    const response = await rawPost(
      mcp.url,
      { Host: 'attacker.example', 'X-Graal-Tenant': 'northern-council' },
      LIST_PROJECTS,
    );
    expect(response.status).toBe(403);
    expect(response.text).not.toContain('northern-council');
  });

  it('GRAAL_MCP_ALLOWED_HOSTS and GRAAL_MCP_ALLOWED_ORIGINS: what is declared passes, the rest does not', async () => {
    const declared = await startHttp(
      loadConfig({
        GRAAL_API_URL: api.url,
        GRAAL_KEYCLOAK_URL: api.url,
        GRAAL_MCP_PORT: '0',
        GRAAL_MCP_ALLOWED_HOSTS: 'MCP.example.com:443, 127.0.0.1',
        GRAAL_MCP_ALLOWED_ORIGINS: 'https://console.example.com',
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
    try {
      // The declared name gets through, whatever the port, and regardless of case.
      expect((await rawPost(declared.url, { Host: 'mcp.example.com' }, LIST_PROJECTS)).status).toBe(200);
      // The declared origin gets through; another origin of the same domain does not.
      expect(
        (await rawPost(declared.url, { Origin: 'https://console.example.com' }, LIST_PROJECTS)).status,
      ).toBe(200);
      expect(
        (await rawPost(declared.url, { Origin: 'https://other.example.com' }, LIST_PROJECTS)).status,
      ).toBe(403);
      // The list REPLACES the defaults: `localhost`, not declared, is refused.
      expect((await rawPost(declared.url, { Host: 'localhost' }, LIST_PROJECTS)).status).toBe(403);
    } finally {
      await declared.close();
    }
  });

  it('refuses to listen on all interfaces without GRAAL_MCP_ALLOWED_HOSTS', async () => {
    await expect(
      startHttp(
        loadConfig({
          GRAAL_API_URL: api.url,
          GRAAL_KEYCLOAK_URL: api.url,
          GRAAL_MCP_PORT: '0',
          GRAAL_MCP_HOST: '0.0.0.0',
          GRAAL_MCP_REQUIRE_BEARER: '1',
          GRAAL_MCP_TENANTS: JSON.stringify([
            { tenant: 'energie-demo', realm: 'energie-demo', clientId: 'a' },
          ]),
        } as NodeJS.ProcessEnv),
      ),
    ).rejects.toThrow(/GRAAL_MCP_ALLOWED_HOSTS/);
  });
});

describe('transport guards: body size', () => {
  it('body announced at more than 1 MiB → 413, and no call to the fake API', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, {}, pingOfSize(ONE_MIB + 1));
    expect(response.status).toBe(413);
    expect(response.headers['connection']).toBe('close');
    expect(JSON.parse(response.text).error.message).toContain(String(ONE_MIB));
    expect(api.requests()).toBe(before);
  });

  it('chunked body, without announced size, beyond 1 MiB → 413 too', async () => {
    const before = api.requests();
    const piece = 'x'.repeat(64 * 1024);
    const response = await rawPost(
      mcp.url,
      {},
      Array.from({ length: 20 }, () => piece),
    );
    expect(response.status).toBe(413);
    expect(api.requests()).toBe(before);
  });

  it('body of exactly 1 MiB → accepted (the limit is "beyond")', async () => {
    const body = pingOfSize(ONE_MIB);
    expect(Buffer.byteLength(body)).toBe(ONE_MIB);
    const response = await rawPost(mcp.url, {}, body);
    expect(response.status).toBe(200);
    // Response as an SSE stream (`Accept` allows it): the `data:` line carries the response to the ping.
    const data = /^data: (.+)$/m.exec(response.text)?.[1] ?? '{}';
    expect(JSON.parse(data)).toMatchObject({ jsonrpc: '2.0', id: 1, result: {} });
  });

  it('the limit is adjustable (GRAAL_MCP_MAX_BODY_BYTES)', async () => {
    const small = await startHttp(
      loadConfig({
        GRAAL_API_URL: api.url,
        GRAAL_KEYCLOAK_URL: api.url,
        GRAAL_MCP_PORT: '0',
        GRAAL_MCP_MAX_BODY_BYTES: '2048',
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
    try {
      expect((await rawPost(small.url, {}, pingOfSize(2049))).status).toBe(413);
      expect((await rawPost(small.url, {}, pingOfSize(2048))).status).toBe(200);
    } finally {
      await small.close();
    }
  });

  it('a body that is not JSON → 400, JSON-RPC parse error (-32700), not a 500', async () => {
    const response = await rawPost(mcp.url, {}, '{"jsonrpc": "2.0", "id": 1, "method":');
    expect(response.status).toBe(400);
    expect(JSON.parse(response.text).error.code).toBe(-32700);
  });
});

describe('internal error (500)', () => {
  it('the client gets "internal error" and a reference, never the detail; the log has both', async () => {
    const lines: string[] = [];
    const logged = await startHttp(
      loadConfig({
        GRAAL_API_URL: api.url,
        GRAAL_KEYCLOAK_URL: api.url,
        GRAAL_MCP_PORT: '0',
        GRAAL_MCP_TENANTS: JSON.stringify([
          {
            tenant: 'energie-demo',
            realm: 'energie-demo',
            clientId: 'agent-mcp',
            clientSecret: 'not-a-real-test-secret',
          },
        ]),
      } as NodeJS.ProcessEnv),
      (line) => lines.push(line),
    );
    // An unexpected failure AFTER the session is opened: only the top-level handler sees it.
    const spy = vi
      .spyOn(StreamableHTTPServerTransport.prototype, 'handleRequest')
      .mockRejectedValueOnce(new Error('internal detail: not-a-real-test-secret read in /var/run/graal/key'));
    try {
      const response = await fetch(logged.url, {
        method: 'POST',
        headers: {
          'Content-Type': 'application/json',
          Accept: 'application/json, text/event-stream',
          'X-Graal-Tenant': 'energie-demo',
        },
        body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'ping' }),
      });
      expect(response.status).toBe(500);
      const text = await response.text();
      expect(text).not.toMatch(/secret|\/var\/run/);
      const body = JSON.parse(text) as {
        jsonrpc: string;
        error: { code: number; message: string; data: { ref: string } };
        id: null;
      };
      expect(body).toMatchObject({
        jsonrpc: '2.0',
        error: { code: -32603, message: 'internal error' },
        id: null,
      });
      expect(body.error.data.ref).toMatch(/^[0-9a-f]{8}$/);

      const line = lines.find((l) => l.includes(`[ref ${body.error.data.ref}]`));
      expect(line, 'the log line carries the same reference').toBeDefined();
      expect(line).toContain('not-a-real-test-secret');
    } finally {
      spy.mockRestore();
      await logged.close();
    }
  });
});
