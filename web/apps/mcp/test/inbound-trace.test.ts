// SPDX-License-Identifier: Apache-2.0
import { request } from 'node:http';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { loadConfig } from '../src/config.ts';
import { fake, fakeToken } from '../src/testing/fake-api.ts';
import { fakeDirectory, startFakeApi } from '../src/testing/serve-fake-api.ts';
import { startHttp, type HttpServerHandle } from '../src/transport/http.ts';

/**
 * Deux preuves sur le transport HTTP, hors boucle locale (`Host` public, `GRAAL_MCP_REQUIRE_BEARER=1`) :
 *
 * 1. un jeton `client_credentials` d'une Application (`azp` = son client, jamais `graal-ui`) ouvre la
 *    session sur `/t/<tenant>/mcp` ET sur `/mcp`, et un appel d'outil d'écriture réussit sous ce jeton ;
 * 2. un `traceparent` W3C entrant valide est repris et propagé tel quel vers graal-api ; absent ou invalide,
 *    une trace neuve est tirée comme avant.
 *
 * Limite : le faux ne vérifie pas la signature du jeton ; c'est graal-api qui le fait (invariant 1).
 */

const PUBLIC = 'https://mcp.graal.systems';
const TENANT = 'energie-demo';
const TRACE_ID = '4bf92f3577b34da6a3ce929d0e0e4736';
const SPAN_ID = '00f067aa0ba902b7';

let api: Awaited<ReturnType<typeof startFakeApi>>;
let mcp: HttpServerHandle;

beforeAll(async () => {
  api = await startFakeApi(0);
  mcp = await startHttp(
    loadConfig({
      GRAAL_API_URL: api.url,
      GRAAL_KEYCLOAK_URL: api.url,
      GRAAL_MCP_PORT: '0',
      GRAAL_MCP_ALLOWED_HOSTS: 'mcp.graal.systems',
      GRAAL_MCP_PUBLIC_URL: PUBLIC,
      GRAAL_MCP_REQUIRE_BEARER: '1',
      GRAAL_MCP_TENANTS: JSON.stringify([
        { tenant: TENANT, realm: TENANT, clientId: 'agent-mcp', clientSecret: 'secret-de-test-non-reel' },
      ]),
    } as NodeJS.ProcessEnv),
  );
});
afterAll(async () => {
  await mcp.close();
  await api.close();
});
beforeEach(() => {
  fake.reset();
  fakeDirectory.reset();
});

function post(path: string, headers: Record<string, string>, body: unknown) {
  const url = new URL(mcp.url);
  const payload = JSON.stringify(body);
  return new Promise<{ status: number; text: string }>((resolve, reject) => {
    const req = request(
      {
        host: url.hostname,
        port: url.port,
        method: 'POST',
        path,
        headers: {
          Host: 'mcp.graal.systems',
          'content-type': 'application/json',
          'content-length': String(Buffer.byteLength(payload)),
          accept: 'application/json, text/event-stream',
          ...headers,
        },
      },
      (res) => {
        const chunks: Buffer[] = [];
        res.on('data', (c: Buffer) => chunks.push(c));
        res.on('end', () =>
          resolve({ status: res.statusCode ?? 0, text: Buffer.concat(chunks).toString('utf8') }),
        );
      },
    );
    req.on('error', reject);
    req.end(payload);
  });
}

const callTool = (name: string, args: Record<string, unknown>) => ({
  jsonrpc: '2.0',
  id: 2,
  method: 'tools/call',
  params: { name, arguments: args },
});

/** Le résultat d'outil d'une réponse MCP (JSON direct ou flux SSE `data: {…}`). */
function toolPayload(text: string): { isError?: boolean; payload: Record<string, unknown> } {
  const line = text.startsWith('{')
    ? text
    : (text.split('\n').find((l) => l.startsWith('data: ')) ?? '').slice(6);
  const result = JSON.parse(line).result as { isError?: boolean; content: Array<{ text: string }> };
  return { isError: result.isError ?? false, payload: JSON.parse(result.content[0]?.text ?? '{}') };
}

// Un jeton d'Application : `azp` = son client (≠ graal-ui), pas de revendication `user`.
const applicationToken = () => fakeToken(api.url, TENANT, 'application-projet-limite');

describe('jeton client_credentials d’une Application sur le transport HTTP public', () => {
  for (const path of [`/t/${TENANT}/mcp`, '/mcp']) {
    it(`${path} : accepté, et une écriture (run_job) passe sous ce jeton`, async () => {
      const headers = { authorization: `Bearer ${applicationToken()}` };
      const read = await post(path, headers, callTool('list_projects', {}));
      expect(read.status).toBe(200);
      expect(toolPayload(read.text).isError).toBe(false);

      const write = await post(
        path,
        headers,
        callTool('run_job', { job_id: 'job_1a7e', idempotency_key: `k-${path}`, external_ref: 'ref-1' }),
      );
      expect(write.status).toBe(200);
      const { isError, payload } = toolPayload(write.text);
      expect(isError).toBe(false);
      expect(payload.status).toBe('queued');
    });
  }

  it('sans jeton, REQUIRE_BEARER refuse (401) : le mode Application est coupé', async () => {
    const r = await post(`/t/${TENANT}/mcp`, {}, callTool('list_projects', {}));
    expect(r.status).toBe(401);
  });
});

describe('traceparent W3C entrant', () => {
  const headers = (traceparent?: string) => ({
    authorization: `Bearer ${applicationToken()}`,
    ...(traceparent === undefined ? {} : { traceparent }),
  });

  it('valide : repris tel quel sur toutes les requêtes vers graal-api', async () => {
    const inbound = `00-${TRACE_ID}-${SPAN_ID}-01`;
    const r = await post(`/t/${TENANT}/mcp`, headers(inbound), callTool('list_projects', {}));
    expect(toolPayload(r.text).isError).toBe(false);
    expect(fake.traceparents().length).toBeGreaterThan(0);
    expect(new Set(fake.traceparents())).toEqual(new Set([inbound]));
  });

  it('drapeaux non échantillonnés conservés (00)', async () => {
    const inbound = `00-${TRACE_ID}-${SPAN_ID}-00`;
    await post('/mcp', headers(inbound), callTool('list_projects', {}));
    expect(new Set(fake.traceparents())).toEqual(new Set([inbound]));
  });

  it.each([
    ['invalide', 'pas-un-traceparent'],
    ['en majuscules', `00-${TRACE_ID.toUpperCase()}-${SPAN_ID}-01`],
    ['trace-id nul', `00-${'0'.repeat(32)}-${SPAN_ID}-01`],
    ['parent-id nul', `00-${TRACE_ID}-${'0'.repeat(16)}-01`],
    ['répété (deux valeurs)', `00-${TRACE_ID}-${SPAN_ID}-01, 00-${TRACE_ID}-${SPAN_ID}-01`],
  ])('%s : ignoré, une trace neuve est tirée', async (_label, value) => {
    const r = await post('/mcp', headers(value), callTool('list_projects', {}));
    expect(toolPayload(r.text).isError).toBe(false);
    const seen = new Set(fake.traceparents());
    expect(seen.size).toBe(1);
    const [only] = [...seen];
    expect(only).toMatch(/^00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]$/);
    expect(only).not.toContain(TRACE_ID);
  });

  it('absent : une trace neuve, comme avant', async () => {
    await post('/mcp', headers(), callTool('list_projects', {}));
    const seen = new Set(fake.traceparents());
    expect(seen.size).toBe(1);
    expect([...seen][0]).toMatch(/^00-[0-9a-f]{32}-[0-9a-f]{16}-0[01]$/);
  });
});
