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
 * Le transport HTTP, pour de vrai : deux serveurs Node sur des ports réels (le faux `graal-api`
 * et le serveur MCP), un client MCP qui parle Streamable HTTP. C'est la forme exigée par le
 * preflight de la démo (« serveur MCP en HTTP, joignable, list_projects en smoke vert »).
 *
 * Ports : le faux API et le serveur MCP prennent un port libre attribué par le système (`0`),
 * pour ne pas entrer en conflit avec 5173 (console), 4321 (site) ni 7332/7333 (valeurs par défaut).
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
        clientSecret: 'secret-de-test-non-reel',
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
  it('/healthz répond sans toucher à l’API, et sans rien dire de la configuration', async () => {
    const before = api.requests();
    const response = await fetch(`${mcp.url.replace('/mcp', '')}/healthz`);
    expect(response.status).toBe(200);
    const text = await response.text();
    // Revue du 2026-09-27 : la sonde non authentifiée publiait la liste des tenants servis.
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

  it('un client MCP réel découvre les outils par HTTP (sans les destructifs, par défaut)', async () => {
    const mcpClient = await client();
    const { tools } = await mcpClient.listTools();
    expect(tools).toHaveLength(DEFAULT_TOOL_COUNT);
    await mcpClient.close();
  });

  it('list_projects répond par HTTP — c’est le smoke du preflight', async () => {
    const mcpClient = await client('energie-demo');
    const result = await mcpClient.callTool({ name: 'list_projects', arguments: {} });
    const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
    expect(JSON.parse(text).projects).toHaveLength(2);
    await mcpClient.close();
  });

  it('un enchaînement d’écriture passe de bout en bout et laisse ses notifications', async () => {
    const mcpClient = await client('energie-demo');
    const read = async (name: string, args: Record<string, unknown>) => {
      const result = await mcpClient.callTool({ name, arguments: args });
      return JSON.parse((result.content as Array<{ text?: string }>)[0]?.text ?? '{}');
    };
    const created = await read('create_job', {
      project_id: 'prj_conso',
      name: 'agregat-grand-est',
      type: 'bash',
      lines: ['echo "agrégat Grand Est"'],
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

  it('un tenant inconnu se voit refuser la session en HTTP 403', async () => {
    const response = await fetch(mcp.url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        'X-Graal-Tenant': 'collectivite-nord',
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
    expect(body.error.message).toContain('collectivite-nord');
  });

  it('une route inconnue est refusée sans fuite', async () => {
    const response = await fetch(`${mcp.url.replace('/mcp', '')}/`);
    expect(response.status).toBe(404);
  });
});

describe('authentification', () => {
  it('mode « jeton présenté » : le tenant vient du realm du jeton, pas d’un en-tête', async () => {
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

  it('un jeton d’un realm inconnu ne peut pas ouvrir de session', async () => {
    const response = await fetch(mcp.url, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'application/json, text/event-stream',
        Authorization: `Bearer ${fakeToken(api.url, 'collectivite-nord', 'agent-mcp')}`,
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
    expect(body.error.message).toContain('collectivite-nord');
  });

  it('GRAAL_MCP_REQUIRE_BEARER=1 : sans jeton, la session est refusée en 401', async () => {
    const strict = await startHttp(
      loadConfig({
        GRAAL_API_URL: api.url,
        GRAAL_KEYCLOAK_URL: api.url,
        GRAAL_MCP_PORT: '0',
        GRAAL_MCP_REQUIRE_BEARER: '1',
        // Aucun secret : ce serveur ne peut rien émettre, il ne fait que relayer.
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

  it('refuse d’écouter hors loopback avec les identifiants du serveur', async () => {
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
    ).rejects.toThrow(/hors loopback/);
  });
});

// --- gardes du transport : DNS rebinding et taille du corps (revue du 2026-09-27, C2 (c)) ------

type RawResponse = { status: number; headers: Record<string, string | string[] | undefined>; text: string };

/**
 * `POST` brut par `node:http` : `fetch` ne laisse pas choisir l'en-tête `Host`, et c'est lui que
 * falsifie une attaque par DNS rebinding. `chunks` envoie le corps en `Transfer-Encoding: chunked`,
 * sans `Content-Length` : la limite doit tenir aussi quand la taille n'est pas annoncée.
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

/** L'appel mesuré par la revue : `tools/call list_projects`, sans `initialize` préalable. */
const LIST_PROJECTS = JSON.stringify({
  jsonrpc: '2.0',
  id: 1,
  method: 'tools/call',
  params: { name: 'list_projects', arguments: {} },
});

/** Un `ping` JSON-RPC rembourré à exactement `bytes` octets. */
function pingOfSize(bytes: number): string {
  const skeleton = JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'ping', params: { _pad: '' } });
  return skeleton.replace('"_pad":""', `"_pad":"${'x'.repeat(bytes - Buffer.byteLength(skeleton))}"`);
}

const ONE_MIB = 1_048_576;

describe('gardes du transport : DNS rebinding', () => {
  it('témoin : la même requête avec un Host légitime atteint bien l’API (le compteur voit l’appel)', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, {}, LIST_PROJECTS);
    expect(response.status).toBe(200);
    expect(response.text).toContain('conso-energie');
    expect(api.requests()).toBeGreaterThan(before);
  });

  it('Host étranger (« attaquant.example ») → 403, et aucun appel au faux API', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, { Host: 'attaquant.example' }, LIST_PROJECTS);
    expect(response.status).toBe(403);
    const body = JSON.parse(response.text) as { jsonrpc: string; error: { code: number; message: string } };
    expect(body.jsonrpc).toBe('2.0');
    expect(body.error.code).toBe(-32000);
    expect(body.error.message).toContain('attaquant.example');
    expect(response.text).not.toContain('conso-energie');
    expect(api.requests()).toBe(before);
  });

  it('Host étranger avec le BON port → 403 : c’est le nom qui compte, pas le port', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, { Host: `attaquant.example:${mcp.port}` }, LIST_PROJECTS);
    expect(response.status).toBe(403);
    expect(api.requests()).toBe(before);
  });

  it('la mesure exacte de la revue (Host ET Origin de l’attaquant) → 403, aucun appel', async () => {
    const before = api.requests();
    const response = await rawPost(
      mcp.url,
      { Host: 'attaquant.example', Origin: 'http://attaquant.example' },
      LIST_PROJECTS,
    );
    expect(response.status).toBe(403);
    expect(api.requests()).toBe(before);
  });

  it('Origin étrangère (Host légitime) → 403, et aucun appel au faux API', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, { Origin: 'http://attaquant.example' }, LIST_PROJECTS);
    expect(response.status).toBe(403);
    expect(JSON.parse(response.text).error.message).toContain('attaquant.example');
    expect(api.requests()).toBe(before);
  });

  it('Origin « null » (fichier local, iframe sandboxée) → 403', async () => {
    const response = await rawPost(mcp.url, { Origin: 'null' }, LIST_PROJECTS);
    expect(response.status).toBe(403);
  });

  it('même la boucle locale en Origin est refusée par défaut : aucun navigateur n’est attendu', async () => {
    const response = await rawPost(mcp.url, { Origin: `http://127.0.0.1:${mcp.port}` }, LIST_PROJECTS);
    expect(response.status).toBe(403);
  });

  it('les gardes précèdent la session : un tenant inconnu sous un Host étranger reste un 403 de garde', async () => {
    const response = await rawPost(
      mcp.url,
      { Host: 'attaquant.example', 'X-Graal-Tenant': 'collectivite-nord' },
      LIST_PROJECTS,
    );
    expect(response.status).toBe(403);
    expect(response.text).not.toContain('collectivite-nord');
  });

  it('GRAAL_MCP_ALLOWED_HOSTS et GRAAL_MCP_ALLOWED_ORIGINS : ce qui est déclaré passe, le reste non', async () => {
    const declared = await startHttp(
      loadConfig({
        GRAAL_API_URL: api.url,
        GRAAL_KEYCLOAK_URL: api.url,
        GRAAL_MCP_PORT: '0',
        GRAAL_MCP_ALLOWED_HOSTS: 'MCP.exemple.fr:443, 127.0.0.1',
        GRAAL_MCP_ALLOWED_ORIGINS: 'https://console.exemple.fr',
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
    try {
      // Le nom déclaré passe, quel que soit le port, et sans égard à la casse.
      expect((await rawPost(declared.url, { Host: 'mcp.exemple.fr' }, LIST_PROJECTS)).status).toBe(200);
      // L'origine déclarée passe ; une autre origine du même domaine, non.
      expect(
        (await rawPost(declared.url, { Origin: 'https://console.exemple.fr' }, LIST_PROJECTS)).status,
      ).toBe(200);
      expect(
        (await rawPost(declared.url, { Origin: 'https://autre.exemple.fr' }, LIST_PROJECTS)).status,
      ).toBe(403);
      // La liste REMPLACE les défauts : `localhost`, non déclaré, est refusé.
      expect((await rawPost(declared.url, { Host: 'localhost' }, LIST_PROJECTS)).status).toBe(403);
    } finally {
      await declared.close();
    }
  });

  it('refuse d’écouter sur toutes les interfaces sans GRAAL_MCP_ALLOWED_HOSTS', async () => {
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

describe('gardes du transport : taille du corps', () => {
  it('corps annoncé à plus de 1 Mio → 413, et aucun appel au faux API', async () => {
    const before = api.requests();
    const response = await rawPost(mcp.url, {}, pingOfSize(ONE_MIB + 1));
    expect(response.status).toBe(413);
    expect(response.headers['connection']).toBe('close');
    expect(JSON.parse(response.text).error.message).toContain(String(ONE_MIB));
    expect(api.requests()).toBe(before);
  });

  it('corps en chunked, sans taille annoncée, au-delà de 1 Mio → 413 aussi', async () => {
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

  it('corps d’exactement 1 Mio → accepté (la limite est « au-delà »)', async () => {
    const body = pingOfSize(ONE_MIB);
    expect(Buffer.byteLength(body)).toBe(ONE_MIB);
    const response = await rawPost(mcp.url, {}, body);
    expect(response.status).toBe(200);
    // Réponse en flux SSE (`Accept` le permet) : la ligne `data:` porte la réponse au ping.
    const data = /^data: (.+)$/m.exec(response.text)?.[1] ?? '{}';
    expect(JSON.parse(data)).toMatchObject({ jsonrpc: '2.0', id: 1, result: {} });
  });

  it('la limite est réglable (GRAAL_MCP_MAX_BODY_BYTES)', async () => {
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
            clientSecret: 'secret-de-test-non-reel',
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

  it('un corps qui n’est pas du JSON → 400, erreur d’analyse JSON-RPC (-32700), pas un 500', async () => {
    const response = await rawPost(mcp.url, {}, '{"jsonrpc": "2.0", "id": 1, "method":');
    expect(response.status).toBe(400);
    expect(JSON.parse(response.text).error.code).toBe(-32700);
  });
});

describe('erreur interne (500)', () => {
  it('le client reçoit « internal error » et une référence, jamais le détail ; le journal a les deux', async () => {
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
            clientSecret: 'secret-de-test-non-reel',
          },
        ]),
      } as NodeJS.ProcessEnv),
      (line) => lines.push(line),
    );
    // Une panne imprévue APRÈS l'ouverture de session : seul le gestionnaire de haut niveau la voit.
    const spy = vi
      .spyOn(StreamableHTTPServerTransport.prototype, 'handleRequest')
      .mockRejectedValueOnce(
        new Error('détail interne : secret-de-test-non-reel lu dans /var/run/graal/cle'),
      );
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
      expect(line, 'la ligne de journal porte la même référence').toBeDefined();
      expect(line).toContain('secret-de-test-non-reel');
    } finally {
      spy.mockRestore();
      await logged.close();
    }
  });
});
