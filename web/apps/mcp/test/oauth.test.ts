// SPDX-License-Identifier: Apache-2.0
import { request } from 'node:http';
import { afterAll, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { ConfigError, loadConfig } from '../src/config.ts';
import { fake, fakeToken } from '../src/testing/fake-api.ts';
import { fakeDirectory, startFakeApi } from '../src/testing/serve-fake-api.ts';
import { startHttp, type HttpServerHandle } from '../src/transport/http.ts';

/**
 * La façade OAuth du connecteur claude.ai (RFC 9728, 8414, 7591) sur un vrai port, ET la non-régression
 * du mode Bearer de Claude Code sur `/mcp`. Le `Host` est forcé à `mcp.test` (le nom public de la config).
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
      { tenant: TENANT, realm: TENANT, clientId: 'agent-mcp', clientSecret: 'secret-de-test-non-reel' },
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
  // eslint-disable-next-line @typescript-eslint/no-explicit-any -- corps JSON libre, asserté sur place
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

describe('découverte (RFC 9728 puis RFC 8414)', () => {
  it('sans jeton, /t/<tenant>/mcp répond 401 avec WWW-Authenticate vers les métadonnées de ressource', async () => {
    const r = await call('POST', `/t/${TENANT}/mcp`, { headers: mcpHeaders(), body: initialize });
    expect(r.status).toBe(401);
    expect(r.headers['www-authenticate']).toBe(
      `Bearer resource_metadata="${PUBLIC}/.well-known/oauth-protected-resource/t/${TENANT}/mcp"`,
    );
  });

  it('les métadonnées de ressource désignent le serveur d’autorisation du tenant', async () => {
    const r = await call('GET', `/.well-known/oauth-protected-resource/t/${TENANT}/mcp`);
    expect(r.status).toBe(200);
    expect(r.headers['access-control-allow-origin']).toBe('*');
    expect(r.json()).toMatchObject({
      resource: `${PUBLIC}/t/${TENANT}/mcp`,
      authorization_servers: [`${api.url}/realms/${TENANT}`],
      bearer_methods_supported: ['header'],
    });
  });

  it('les métadonnées RFC 8414 sont servies à l’URL de Keycloak : issuer de Keycloak, seule l’inscription change', async () => {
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

  it('un realm que ce serveur ne connaît pas est rendu tel quel (transparent), inscription de Keycloak comprise', async () => {
    const r = await call('GET', '/.well-known/oauth-authorization-server/realms/master');
    expect(r.status).toBe(200);
    expect(r.json().registration_endpoint).toBe(
      `${api.url}/realms/master/clients-registrations/openid-connect`,
    );
  });

  it('un realm que Keycloak ne connaît pas est un 404 ; Keycloak en panne un 503', async () => {
    expect((await call('GET', '/.well-known/oauth-authorization-server/realms/inconnu-kc')).status).toBe(404);
    fakeDirectory.kcDown = true;
    expect((await call('GET', '/.well-known/oauth-authorization-server/realms/panne-kc')).status).toBe(503);
  });

  it('la façade à issuer propre (/t/<tenant>) n’existe plus', async () => {
    for (const path of [
      `/.well-known/oauth-authorization-server/t/${TENANT}`,
      `/.well-known/openid-configuration/t/${TENANT}`,
      `/t/${TENANT}/.well-known/openid-configuration`,
    ]) {
      expect((await call('GET', path)).status).toBe(404);
    }
  });

  it('un tenant inconnu est un 404, sans rien révéler', async () => {
    const r = await call('GET', '/.well-known/oauth-protected-resource/t/inconnu/mcp');
    expect(r.status).toBe(404);
  });
});

describe('inscription (RFC 7591) en liste blanche', () => {
  const register = (body: unknown, headers: Record<string, string> = {}) =>
    call('POST', `/t/${TENANT}/register`, { body, headers });

  it('accepte claude.ai et rend le client public existant, sans secret', async () => {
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

  it('accepte le rappel loopback de Claude Code et claude.com', async () => {
    expect((await register({ redirect_uris: ['http://localhost:54321/callback'] })).status).toBe(201);
    expect((await register({ redirect_uris: ['http://127.0.0.1:8080/callback'] })).status).toBe(201);
    expect((await register({ redirect_uris: ['https://claude.com/api/mcp/auth_callback'] })).status).toBe(
      201,
    );
  });

  it.each([
    ['URI étrangère', { redirect_uris: ['https://evil.example/cb'] }],
    ['une URI étrangère parmi des valides', { redirect_uris: [CLAUDE_CALLBACK, 'https://evil.example/cb'] }],
    ['joker', { redirect_uris: ['https://claude.ai/*'] }],
    ['préfixe de la bonne URI', { redirect_uris: [`${CLAUDE_CALLBACK}/../x`] }],
    ['loopback sur un autre chemin', { redirect_uris: ['http://localhost:1/steal'] }],
    ['aucune URI', { redirect_uris: [] }],
  ])('refuse : %s', async (_name, body) => {
    const r = await register(body);
    expect(r.status).toBe(400);
    expect(r.json().error).toBe('invalid_redirect_uri');
    expect(r.text).not.toContain('evil.example');
  });

  it.each(['client_secret_post', 'client_secret_basic'])(
    'ramène %s à none, sans secret (demande de claude.ai, RFC 7591 §3.2.1)',
    async (method) => {
      const r = await register({ redirect_uris: [CLAUDE_CALLBACK], token_endpoint_auth_method: method });
      expect(r.status).toBe(201);
      expect(r.json().token_endpoint_auth_method).toBe('none');
      expect(r.json()).not.toHaveProperty('client_secret');
    },
  );

  it('refuse une authentification de client par clé (private_key_jwt)', async () => {
    const r = await register({
      redirect_uris: [CLAUDE_CALLBACK],
      token_endpoint_auth_method: 'private_key_jwt',
    });
    expect(r.status).toBe(400);
    expect(r.json().error).toBe('invalid_client_metadata');
  });

  it('refuse un Origin de navigateur qui n’est pas claude.ai / claude.com', async () => {
    const r = await register({ redirect_uris: [CLAUDE_CALLBACK] }, { origin: 'https://evil.example' });
    expect(r.status).toBe(403);
  });

  it('répond au préflight CORS de claude.ai seulement', async () => {
    const ok = await call('OPTIONS', `/t/${TENANT}/register`, { headers: { origin: 'https://claude.ai' } });
    expect(ok.status).toBe(204);
    const bad = await call('OPTIONS', `/t/${TENANT}/register`, {
      headers: { origin: 'https://evil.example' },
    });
    expect(bad.status).toBe(403);
  });

  it('refuse un JSON invalide', async () => {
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
      req.end('{pas du json');
    });
    expect(status).toBe(400);
  });
});

describe('jeton présenté sur /t/<tenant>/mcp', () => {
  it('un jeton expiré refait partir le flux (401 invalid_token)', async () => {
    const [h, , s] = fakeToken(api.url, TENANT, 'graal-ui').split('.');
    const expired = `${h}.${Buffer.from(JSON.stringify({ iss: `${api.url}/realms/${TENANT}`, azp: 'graal-ui', exp: 1 })).toString('base64url')}.${s}`;
    const r = await call('POST', `/t/${TENANT}/mcp`, { headers: mcpHeaders(expired), body: initialize });
    expect(r.status).toBe(401);
    expect(String(r.headers['www-authenticate'])).toContain('error="invalid_token"');
    expect(String(r.headers['www-authenticate'])).toContain('resource_metadata=');
    expect(r.text).not.toContain(expired);
  });

  it('un jeton d’un autre realm est refusé en 403, sans relancer le flux', async () => {
    const r = await call('POST', `/t/${TENANT}/mcp`, {
      headers: mcpHeaders(fakeToken(api.url, 'autre', 'graal-ui')),
      body: initialize,
    });
    expect(r.status).toBe(403);
    expect(r.headers['www-authenticate']).toBeUndefined();
  });

  it('un jeton illisible reste un 401 avec WWW-Authenticate', async () => {
    const r = await call('POST', `/t/${TENANT}/mcp`, { headers: mcpHeaders('pas-un-jwt'), body: initialize });
    expect(r.status).toBe(401);
    expect(String(r.headers['www-authenticate'])).toContain('resource_metadata=');
  });

  it('un jeton valide ouvre la session MCP', async () => {
    const r = await call('POST', `/t/${TENANT}/mcp`, {
      headers: mcpHeaders(fakeToken(api.url, TENANT, 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(r.status).toBe(200);
    expect(r.text).toContain('serverInfo');
  });
});

describe('Claude Code : le Bearer sur /mcp est inchangé', () => {
  it('un jeton valide ouvre la session, sans OAuth ni WWW-Authenticate', async () => {
    const r = await call('POST', '/mcp', {
      headers: mcpHeaders(fakeToken(api.url, TENANT, 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(r.status).toBe(200);
    expect(r.text).toContain('serverInfo');
  });

  it('/mcp ne porte pas resource_metadata (le tenant n’y est pas dit)', async () => {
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

  it('une Origin de navigateur reste refusée sur /mcp et sur /t/<tenant>/mcp', async () => {
    for (const path of ['/mcp', `/t/${TENANT}/mcp`]) {
      const r = await call('POST', path, {
        headers: { ...mcpHeaders(fakeToken(api.url, TENANT, 'graal-ui')), origin: 'https://claude.ai' },
        body: initialize,
      });
      expect(r.status).toBe(403);
    }
  });
});

describe('gardes et configuration', () => {
  it('le Host est contrôlé sur les routes de découverte aussi', async () => {
    const r = await call('GET', `/.well-known/oauth-protected-resource/t/${TENANT}/mcp`, {
      headers: { Host: 'evil.example' },
    });
    expect(r.status).toBe(403);
  });

  it('sans GRAAL_MCP_PUBLIC_URL, OAuth est désactivé : 404 sur les métadonnées', async () => {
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
    ['hôte public hors ALLOWED_HOSTS', { GRAAL_MCP_PUBLIC_URL: 'https://autre.test' }],
    ['http hors boucle locale', { GRAAL_MCP_PUBLIC_URL: 'http://mcp.test' }],
    ['chemin dans l’origine', { GRAAL_MCP_PUBLIC_URL: 'https://mcp.test/x' }],
    ['URI supplémentaire à joker', { GRAAL_MCP_OAUTH_REDIRECT_URIS: 'https://claude.ai/*' }],
    ['URI supplémentaire en http distant', { GRAAL_MCP_OAUTH_REDIRECT_URIS: 'http://exemple.test/cb' }],
  ])('refuse la configuration : %s', (_name, extra) => {
    expect(() => loadConfig(baseEnv(extra))).toThrow(ConfigError);
  });
});

describe('tenant absent de GRAAL_MCP_TENANTS : realm cherché dans graal-api', () => {
  // Le cache vit autant que le serveur : un nom neuf par test, sinon un test voit le cache du précédent.
  let DYN = '';
  let discovery = '';
  let seq = 0;
  beforeEach(() => {
    DYN = `nouveau-tenant-${(seq += 1)}`;
    discovery = `/.well-known/oauth-protected-resource/t/${DYN}/mcp`;
  });

  it('sert la découverte avec le realm trouvé, et met le résultat en cache', async () => {
    fakeDirectory.realms.set(DYN, 'realm-du-nouveau');
    const r = await call('GET', discovery);
    expect(r.status).toBe(200);
    expect(r.json().authorization_servers).toEqual([`${api.url}/realms/realm-du-nouveau`]);
    await call('GET', discovery);
    expect(fakeDirectory.lookups).toBe(1);
  });

  it('un tenant que graal-api ne connaît pas est un 404, mis en cache un court instant', async () => {
    expect((await call('GET', discovery)).status).toBe(404);
    expect((await call('GET', discovery)).status).toBe(404);
    expect(fakeDirectory.lookups).toBe(1);
  });

  it('un nom qui n’est pas un nom de tenant est un 404 sans aucun appel à graal-api', async () => {
    for (const name of ['Majuscule', '-tiret', 'a.b', 'a_b', 'x'.repeat(64)]) {
      const r = await call('GET', `/.well-known/oauth-protected-resource/t/${name}/mcp`);
      expect(r.status).toBe(404);
    }
    expect(fakeDirectory.lookups).toBe(0);
  });

  it('graal-api en panne est un 503, jamais un faux 404, et rien n’est mis en cache', async () => {
    fakeDirectory.down = true;
    expect((await call('GET', discovery)).status).toBe(503);
    expect((await call('POST', `/t/${DYN}/mcp`, { body: initialize })).status).toBe(503);
    fakeDirectory.down = false;
    fakeDirectory.realms.set(DYN, 'realm-du-nouveau');
    expect((await call('GET', discovery)).status).toBe(200);
  });

  it('le tenant de la configuration passe avant l’annuaire', async () => {
    fakeDirectory.realms.set(TENANT, 'realm-ailleurs');
    const r = await call('GET', `/.well-known/oauth-protected-resource/t/${TENANT}/mcp`);
    expect(r.json().authorization_servers).toEqual([`${api.url}/realms/${TENANT}`]);
    expect(fakeDirectory.lookups).toBe(0);
  });

  it('sans jeton, /t/<tenant>/mcp répond 401 ; avec un jeton du bon realm, la session s’ouvre', async () => {
    fakeDirectory.realms.set(DYN, 'realm-du-nouveau');
    expect((await call('POST', `/t/${DYN}/mcp`, { body: initialize })).status).toBe(401);
    const ok = await call('POST', `/t/${DYN}/mcp`, {
      headers: mcpHeaders(fakeToken(api.url, 'realm-du-nouveau', 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(ok.status).toBe(200);
    expect(ok.text).toContain('serverInfo');
  });

  it('un jeton dont l’iss n’est pas le realm trouvé est un 403', async () => {
    fakeDirectory.realms.set(DYN, 'realm-du-nouveau');
    const r = await call('POST', `/t/${DYN}/mcp`, {
      headers: mcpHeaders(fakeToken(api.url, TENANT, 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(r.status).toBe(403);
  });

  it('/mcp ne consulte pas l’annuaire : liste statique seulement', async () => {
    fakeDirectory.realms.set(DYN, 'realm-du-nouveau');
    const r = await call('POST', '/mcp', {
      headers: mcpHeaders(fakeToken(api.url, 'realm-du-nouveau', 'graal-ui', 'u1')),
      body: initialize,
    });
    expect(r.status).toBe(403);
    expect(fakeDirectory.lookups).toBe(0);
  });
});

describe('métadonnées de Keycloak pour un realm de tenant trouvé dans graal-api', () => {
  it('<tenant>-<uuid> : le tenant est déduit, vérifié par son realm, et l’inscription est celle de ce serveur', async () => {
    const realm = 'autre-11111111-2222-3333-4444-555555555555';
    fakeDirectory.realms.set('autre', realm);
    const r = await call('GET', `/.well-known/oauth-authorization-server/realms/${realm}`);
    expect(r.json().registration_endpoint).toBe(`${PUBLIC}/t/autre/register`);
    expect(r.json().issuer).toBe(`${api.url}/realms/${realm}`);
  });

  it('un tenant dont le realm est un autre n’usurpe pas ce realm', async () => {
    fakeDirectory.realms.set('usurpe', 'realm-reel');
    const r = await call(
      'GET',
      '/.well-known/oauth-authorization-server/realms/usurpe-11111111-2222-3333-4444-555555555555',
    );
    expect(r.json().registration_endpoint).toContain('/clients-registrations/');
  });
});
