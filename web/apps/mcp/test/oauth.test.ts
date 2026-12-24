// SPDX-License-Identifier: Apache-2.0
import { request } from 'node:http';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { ConfigError, loadConfig } from '../src/config.ts';
import { fake, fakeToken } from '../src/testing/fake-api.ts';
import { fakeDirectory, startFakeApi } from '../src/testing/serve-fake-api.ts';
import { startHttp, type HttpServerHandle } from '../src/transport/http.ts';

/**
 * The OAuth facade of the claude.ai connector (RFC 9728, 8414, 7591) on a real port, AND the non-regression
 * of Claude Code's Bearer mode on `/mcp`. The `Host` is forced to `mcp.test` (the public name of the config).
 */

const PUBLIC = 'https://mcp.test';
const TENANT = 'energie-demo';
const CLAUDE_CALLBACK = 'https://claude.ai/api/mcp/auth_callback';

let api: Awaited<ReturnType<typeof startFakeApi>>;
let mcp: HttpServerHandle;

const baseEnv = (extra: Record<string, string> = {}) =>
  ({
    GRAAL_API_URL: api.url,
    GRAAL_KEYCLOAK_URL: api.url,
    GRAAL_MCP_PORT: '0',
    GRAAL_MCP_ALLOWED_HOSTS: 'mcp.test',
    GRAAL_MCP_PUBLIC_URL: PUBLIC,
    GRAAL_MCP_TENANTS: JSON.stringify([
      { tenant: TENANT, realm: TENANT, clientId: 'agent-mcp', clientSecret: 'not-a-real-test-secret' },
    ]),
    ...extra,
  }) as NodeJS.ProcessEnv;

beforeAll(async () => {
  api = await startFakeApi(0);
  mcp = await startHttp(loadConfig(baseEnv()));
});
afterAll(async () => {
  await mcp.close();
  await api.close();
});
beforeEach(() => {
  fake.reset();
  fakeDirectory.reset();
});

type Reply = {
  status: number;
  headers: Record<string, string | string[] | undefined>;
  text: string;
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- free-form JSON body, asserted in place
  json: () => any;
};

function call(
  method: string,
  path: string,
  options: { headers?: Record<string, string>; body?: unknown } = {},
): Promise<Reply> {
  const url = new URL(mcp.url);
  const payload = options.body === undefined ? undefined : JSON.stringify(options.body);
  return new Promise((resolve, reject) => {
    const req = request(
      {
        host: url.hostname,
        port: url.port,
        method,
        path,
        headers: {
          Host: 'mcp.test',
          ...(payload
            ? { 'content-type': 'application/json', 'content-length': String(Buffer.byteLength(payload)) }
            : {}),
          ...options.headers,
        },
      },
      (res) => {
        const chunks: Buffer[] = [];
        res.on('data', (c: Buffer) => chunks.push(c));
        res.on('end', () => {
          const text = Buffer.concat(chunks).toString('utf8');
          resolve({ status: res.statusCode ?? 0, headers: res.headers, text, json: () => JSON.parse(text) });
        });
      },
    );
    req.on('error', reject);
    if (payload) req.write(payload);
    req.end();
  });
}

const initialize = {
  jsonrpc: '2.0',
  id: 1,
  method: 'initialize',
  params: { protocolVersion: '2025-06-18', capabilities: {}, clientInfo: { name: 't', version: '0' } },
};
const mcpHeaders = (token?: string) => ({
  accept: 'application/json, text/event-stream',
  ...(token ? { authorization: `Bearer ${token}` } : {}),
});

describe('discovery (RFC 9728 then RFC 8414)', () => {
  it('without a token, /t/<tenant>/mcp answers 401 with WWW-Authenticate pointing to the resource metadata', async () => {
    const r = await call('POST', `/t/${TENANT}/mcp`, { headers: mcpHeaders(), body: initialize });
    expect(r.status).toBe(401);
    expect(r.headers['www-authenticate']).toBe(
      `Bearer resource_metadata="${PUBLIC}/.well-known/oauth-protected-resource/t/${TENANT}/mcp"`,
    );
  });

  it('the resource metadata designates the authorization server of the tenant', async () => {
    const r = await call('GET', `/.well-known/oauth-protected-resource/t/${TENANT}/mcp`);
    expect(r.status).toBe(200);
    expect(r.headers['access-control-allow-origin']).toBe('*');
    expect(r.json()).toMatchObject({
      resource: `${PUBLIC}/t/${TENANT}/mcp`,
      authorization_servers: [`${api.url}/realms/${TENANT}`],
      bearer_methods_supported: ['header'],
    });
  });

  it('the RFC 8414 metadata is served at the Keycloak URL: Keycloak’s issuer, only registration changes', async () => {
    const path = `/.well-known/oauth-authorization-server/realms/${TENANT}`;
    const r = await call('GET', path);
    expect(r.status).toBe(200);
    const meta = r.json();
    expect(meta.issuer).toBe(`${api.url}/realms/${TENANT}`);
    expect(meta.registration_endpoint).toBe(`${PUBLIC}/t/${TENANT}/register`);
    expect(meta.code_challenge_methods_supported).toEqual(['S256']);
    expect(meta.authorization_response_iss_parameter_supported).toBe(true);
    expect(meta.authorization_endpoint).toBe(`${api.url}/realms/${TENANT}/protocol/openid-connect/auth`);
    expect(r.headers['access-control-allow-origin']).toBe('*');
  });

  it('a realm this server does not know is returned as is (transparent), Keycloak registration included', async () => {
    const r = await call('GET', '/.well-known/oauth-authorization-server/realms/master');
    expect(r.status).toBe(200);
    expect(r.json().registration_endpoint).toBe(
      `${api.url}/realms/master/clients-registrations/openid-connect`,
    );
  });

  it('a realm Keycloak does not know is a 404; Keycloak down a 503', async () => {
    expect((await call('GET', '/.well-known/oauth-authorization-server/realms/unknown-kc')).status).toBe(404);
    fakeDirectory.kcDown = true;
    expect((await call('GET', '/.well-known/oauth-authorization-server/realms/kc-outage')).status).toBe(503);
  });

  it('the facade with its own issuer (/t/<tenant>) no longer exists', async () => {
    for (const path of [
      `/.well-known/oauth-authorization-server/t/${TENANT}`,
      `/.well-known/openid-configuration/t/${TENANT}`,
      `/t/${TENANT}/.well-known/openid-configuration`,
    ]) {
      expect((await call('GET', path)).status).toBe(404);
    }
  });

  it('an unknown tenant is a 404, revealing nothing', async () => {
    const r = await call('GET', '/.well-known/oauth-protected-resource/t/unknown/mcp');
    expect(r.status).toBe(404);
  });
});

describe('allowlisted registration (RFC 7591)', () => {
  const register = (body: unknown, headers: Record<string, string> = {}) =>
    call('POST', `/t/${TENANT}/register`, { body, headers });

  it('accepts claude.ai and returns the existing public client, without a secret', async () => {
    const r = await register(
      { redirect_uris: [CLAUDE_CALLBACK], token_endpoint_auth_method: 'none' },
      { origin: 'https://claude.ai' },
    );
    expect(r.status).toBe(201);
    expect(r.headers['access-control-allow-origin']).toBe('https://claude.ai');
    const body = r.json();
    expect(body.client_id).toBe('graal-ui');
    expect(body).not.toHaveProperty('client_secret');
  });

  it('accepts the loopback callback of Claude Code and claude.com', async () => {
    expect((await register({ redirect_uris: ['http://localhost:54321/callback'] })).status).toBe(201);
    expect((await register({ redirect_uris: ['http://127.0.0.1:8080/callback'] })).status).toBe(201);
    expect((await register({ redirect_uris: ['https://claude.com/api/mcp/auth_callback'] })).status).toBe(
      201,
    );
  });

  it.each([
    ['foreign URI', { redirect_uris: ['https://evil.example/cb'] }],
    ['a foreign URI among valid ones', { redirect_uris: [CLAUDE_CALLBACK, 'https://evil.example/cb'] }],
    ['joker', { redirect_uris: ['https://claude.ai/*'] }],
    ['prefix of the right URI', { redirect_uris: [`${CLAUDE_CALLBACK}/../x`] }],
    ['loopback on another path', { redirect_uris: ['http://localhost:1/steal'] }],
    ['no URI', { redirect_uris: [] }],
  ])('refuse : %s', async (_name, body) => {
    const r = await register(body);
    expect(r.status).toBe(400);
    expect(r.json().error).toBe('invalid_redirect_uri');
    expect(r.text).not.toContain('evil.example');
  });

  it.each(['client_secret_post', 'client_secret_basic'])(
    'reduces %s to none, without a secret (claude.ai request, RFC 7591 §3.2.1)',
    async (method) => {
      const r = await register({ redirect_uris: [CLAUDE_CALLBACK], token_endpoint_auth_method: method });
      expect(r.status).toBe(201);
      expect(r.json().token_endpoint_auth_method).toBe('none');
      expect(r.json()).not.toHaveProperty('client_secret');
    },
  );

  it('refuses client authentication by key (private_key_jwt)', async () => {
    const r = await register({
      redirect_uris: [CLAUDE_CALLBACK],
      token_endpoint_auth_method: 'private_key_jwt',
    });
    expect(r.status).toBe(400);
    expect(r.json().error).toBe('invalid_client_metadata');
  });

  it('refuses a browser Origin that is not claude.ai / claude.com', async () => {
    const r = await register({ redirect_uris: [CLAUDE_CALLBACK] }, { origin: 'https://evil.example' });
    expect(r.status).toBe(403);
  });

  it('answers the CORS preflight of claude.ai only', async () => {
    const ok = await call('OPTIONS', `/t/${TENANT}/register`, { headers: { origin: 'https://claude.ai' } });
    expect(ok.status).toBe(204);
    const bad = await call('OPTIONS', `/t/${TENANT}/register`, {
      headers: { origin: 'https://evil.example' },
    });
    expect(bad.status).toBe(403);
  });

  it('rejects invalid JSON', async () => {
    const url = new URL(mcp.url);
    const status = await new Promise<number>((resolve, reject) => {
      const req = request(
        {
          host: url.hostname,
          port: url.port,
          method: 'POST',
          path: `/t/${TENANT}/register`,
          headers: { Host: 'mcp.test', 'content-type': 'application/json' },
        },
        (res) => {
          res.resume();
          res.on('end', () => resolve(res.statusCode ?? 0));
        },
      );
      req.on('error', reject);
      req.end('{not json');
    });
    expect(status).toBe(400);
  });
});

describe('presented token on /t/<tenant>/mcp', () => {
  it('an expired token restarts the flow (401 invalid_token)', async () => {
    const [h, , s] = fakeToken(api.url, TENANT, 'graal-ui').split('.');
    const expired = `${h}.${Buffer.from(JSON.stringify({ iss: `${api.url}/realms/${TENANT}`, azp: 'graal-ui', exp: 1 })).toString('base64url')}.${s}`;
    const r = await call('POST', `/t/${TENANT}/mcp`, { headers: mcpHeaders(expired), body: initialize });
    expect(r.status).toBe(401);
    expect(String(r.headers['www-authenticate'])).toContain('error="invalid_token"');
    expect(String(r.headers['www-authenticate'])).toContain('resource_metadata=');
    expect(r.text).not.toContain(expired);
  });

  it('a token from another realm is refused with 403, without restarting the flow', async () => {
    const r = await call('POST', `/t/${TENANT}/mcp`, {
      headers: mcpHeaders(fakeToken(api.url, 'other', 'graal-ui')),
      body: initialize,
    });
    expect(r.status).toBe(403);
    expect(r.headers['www-authenticate']).toBeUndefined();
  });

  it('an unreadable token remains a 401 with WWW-Authenticate', async () => {
    const r = await call('POST', `/t/${TENANT}/mcp`, { headers: mcpHeaders('not-a-jwt'), body: initialize });
    expect(r.status).toBe(401);
    expect(String(r.headers['www-authenticate'])).toContain('resource_metadata=');
  });

  it('a valid token opens the MCP session', async () => {
    const r = await call('POST', `/t/${TENANT}/mcp`, {
      headers: mcpHeaders(fakeToken(api.url, TENANT, 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(r.status).toBe(200);
    expect(r.text).toContain('serverInfo');
  });
});

describe('Claude Code: the Bearer on /mcp is unchanged', () => {
  it('a valid token opens the session, without OAuth or WWW-Authenticate', async () => {
    const r = await call('POST', '/mcp', {
      headers: mcpHeaders(fakeToken(api.url, TENANT, 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(r.status).toBe(200);
    expect(r.text).toContain('serverInfo');
  });

  it('/mcp does not carry resource_metadata (the tenant is not stated there)', async () => {
    const strict = await startHttp(loadConfig(baseEnv({ GRAAL_MCP_REQUIRE_BEARER: '1' })));
    try {
      const url = new URL(strict.url);
      const status = await new Promise<{ code: number; challenge: unknown }>((resolve, reject) => {
        const req = request(
          {
            host: url.hostname,
            port: url.port,
            method: 'POST',
            path: '/mcp',
            headers: {
              Host: 'mcp.test',
              'content-type': 'application/json',
              accept: 'application/json, text/event-stream',
            },
          },
          (res) => {
            res.resume();
            res.on('end', () =>
              resolve({ code: res.statusCode ?? 0, challenge: res.headers['www-authenticate'] }),
            );
          },
        );
        req.on('error', reject);
        req.end(JSON.stringify(initialize));
      });
      expect(status.code).toBe(401);
      expect(String(status.challenge)).not.toContain('resource_metadata');
    } finally {
      await strict.close();
    }
  });

  it('a browser Origin is still refused on /mcp and on /t/<tenant>/mcp', async () => {
    for (const path of ['/mcp', `/t/${TENANT}/mcp`]) {
      const r = await call('POST', path, {
        headers: { ...mcpHeaders(fakeToken(api.url, TENANT, 'graal-ui')), origin: 'https://claude.ai' },
        body: initialize,
      });
      expect(r.status).toBe(403);
    }
  });
});

describe('guards and configuration', () => {
  it('the Host is checked on the discovery routes too', async () => {
    const r = await call('GET', `/.well-known/oauth-protected-resource/t/${TENANT}/mcp`, {
      headers: { Host: 'evil.example' },
    });
    expect(r.status).toBe(403);
  });

  it('without GRAAL_MCP_PUBLIC_URL, OAuth is disabled: 404 on the metadata', async () => {
    const env = baseEnv();
    delete env['GRAAL_MCP_PUBLIC_URL'];
    const off = await startHttp(loadConfig(env));
    try {
      const url = new URL(off.url);
      const code = await new Promise<number>((resolve, reject) => {
        const req = request(
          {
            host: url.hostname,
            port: url.port,
            path: `/.well-known/oauth-protected-resource/t/${TENANT}/mcp`,
            headers: { Host: 'mcp.test' },
          },
          (res) => {
            res.resume();
            res.on('end', () => resolve(res.statusCode ?? 0));
          },
        );
        req.on('error', reject);
        req.end();
      });
      expect(code).toBe(404);
    } finally {
      await off.close();
    }
  });

  it.each([
    ['public host outside ALLOWED_HOSTS', { GRAAL_MCP_PUBLIC_URL: 'https://other.test' }],
    ['http outside the loopback', { GRAAL_MCP_PUBLIC_URL: 'http://mcp.test' }],
    ['path in the origin', { GRAAL_MCP_PUBLIC_URL: 'https://mcp.test/x' }],
    ['additional URI with a wildcard', { GRAAL_MCP_OAUTH_REDIRECT_URIS: 'https://claude.ai/*' }],
    ['additional URI in remote http', { GRAAL_MCP_OAUTH_REDIRECT_URIS: 'http://example.test/cb' }],
  ])('refuses the configuration: %s', (_name, extra) => {
    expect(() => loadConfig(baseEnv(extra))).toThrow(ConfigError);
  });
});

describe('tenant absent from GRAAL_MCP_TENANTS: realm looked up in graal-api', () => {
  // The cache lives as long as the server: a new name per test, otherwise a test sees the previous one's cache.
  let DYN = '';
  let discovery = '';
  let seq = 0;
  beforeEach(() => {
    DYN = `new-tenant-${(seq += 1)}`;
    discovery = `/.well-known/oauth-protected-resource/t/${DYN}/mcp`;
  });

  it('serves discovery with the realm found, and caches the result', async () => {
    fakeDirectory.realms.set(DYN, 'realm-of-the-new-one');
    const r = await call('GET', discovery);
    expect(r.status).toBe(200);
    expect(r.json().authorization_servers).toEqual([`${api.url}/realms/realm-of-the-new-one`]);
    await call('GET', discovery);
    expect(fakeDirectory.lookups).toBe(1);
  });

  it('a tenant graal-api does not know is a 404, cached for a short moment', async () => {
    expect((await call('GET', discovery)).status).toBe(404);
    expect((await call('GET', discovery)).status).toBe(404);
    expect(fakeDirectory.lookups).toBe(1);
  });

  it('a name that is not a tenant name is a 404 without any call to graal-api', async () => {
    for (const name of ['Majuscule', '-dash', 'a.b', 'a_b', 'x'.repeat(64)]) {
      const r = await call('GET', `/.well-known/oauth-protected-resource/t/${name}/mcp`);
      expect(r.status).toBe(404);
    }
    expect(fakeDirectory.lookups).toBe(0);
  });

  it('graal-api down is a 503, never a false 404, and nothing is cached', async () => {
    fakeDirectory.down = true;
    expect((await call('GET', discovery)).status).toBe(503);
    expect((await call('POST', `/t/${DYN}/mcp`, { body: initialize })).status).toBe(503);
    fakeDirectory.down = false;
    fakeDirectory.realms.set(DYN, 'realm-of-the-new-one');
    expect((await call('GET', discovery)).status).toBe(200);
  });

  it('the tenant of the configuration takes precedence over the directory', async () => {
    fakeDirectory.realms.set(TENANT, 'realm-elsewhere');
    const r = await call('GET', `/.well-known/oauth-protected-resource/t/${TENANT}/mcp`);
    expect(r.json().authorization_servers).toEqual([`${api.url}/realms/${TENANT}`]);
    expect(fakeDirectory.lookups).toBe(0);
  });

  it('without a token, /t/<tenant>/mcp answers 401; with a token of the right realm, the session opens', async () => {
    fakeDirectory.realms.set(DYN, 'realm-of-the-new-one');
    expect((await call('POST', `/t/${DYN}/mcp`, { body: initialize })).status).toBe(401);
    const ok = await call('POST', `/t/${DYN}/mcp`, {
      headers: mcpHeaders(fakeToken(api.url, 'realm-of-the-new-one', 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(ok.status).toBe(200);
    expect(ok.text).toContain('serverInfo');
  });

  it('a token whose iss is not the realm found is a 403', async () => {
    fakeDirectory.realms.set(DYN, 'realm-of-the-new-one');
    const r = await call('POST', `/t/${DYN}/mcp`, {
      headers: mcpHeaders(fakeToken(api.url, TENANT, 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(r.status).toBe(403);
  });

  it('/mcp does not consult the directory: static list only', async () => {
    fakeDirectory.realms.set(DYN, 'realm-of-the-new-one');
    const r = await call('POST', '/mcp', {
      headers: mcpHeaders(fakeToken(api.url, 'realm-of-the-new-one', 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(r.status).toBe(403);
    expect(fakeDirectory.lookups).toBe(0);
  });
});

describe('Keycloak metadata for a tenant realm found in graal-api', () => {
  it('<tenant>-<uuid>: the tenant is deduced, verified by its realm, and registration is that of this server', async () => {
    const realm = 'other-11111111-2222-3333-4444-555555555555';
    fakeDirectory.realms.set('other', realm);
    const r = await call('GET', `/.well-known/oauth-authorization-server/realms/${realm}`);
    expect(r.json().registration_endpoint).toBe(`${PUBLIC}/t/other/register`);
    expect(r.json().issuer).toBe(`${api.url}/realms/${realm}`);
  });

  it('a tenant whose realm is another one does not usurp this realm', async () => {
    fakeDirectory.realms.set('forged', 'realm-reel');
    const r = await call(
      'GET',
      '/.well-known/oauth-authorization-server/realms/forged-11111111-2222-3333-4444-555555555555',
    );
    expect(r.json().registration_endpoint).toContain('/clients-registrations/');
  });
});
