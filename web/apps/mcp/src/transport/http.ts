// SPDX-License-Identifier: Apache-2.0
import {
  createServer as createHttpServer,
  type IncomingMessage,
  type Server,
  type ServerResponse,
} from 'node:http';
import { randomUUID } from 'node:crypto';
import { StreamableHTTPServerTransport } from '@modelcontextprotocol/sdk/server/streamableHttp.js';
import { PresentedToken, realmOf, TokenProvider, type TokenSource } from '../auth/token.ts';
import { toToolErrorPayload } from '../api/errors.ts';
import {
  isWildcardHost,
  tenantByRealm,
  UnknownTenantError,
  type ServerConfig,
  type TenantConfig,
} from '../config.ts';
import { createServer, openSession, SERVER_NAME, SERVER_VERSION } from '../server.ts';
import { exposedTools, parseProfile, type McpProfile } from '../tools/index.ts';
import { TenantDirectory, TenantDirectoryUnavailable } from './tenant-directory.ts';
import { KeycloakMetadata, KeycloakUnavailable } from './keycloak-metadata.ts';
import { parseTraceparent, type TraceContext } from '../telemetry.ts';
import { BodyNotJson, BodyTooLarge, checkHost, checkOrigin, readJsonBody } from './guard.ts';
import {
  keycloakIssuer,
  CLAUDE_ORIGINS,
  matchOAuthRoute,
  protectedResourceMetadata,
  registerClient,
  tokenProblem,
  withRegistration,
  wwwAuthenticate,
  type OAuthRoute,
} from './oauth.ts';

/**
 * Streamable HTTP transport — it is the shape required by the demo ("MCP server over HTTP, reachable,
 * `list_projects` smoke test green at preflight").
 *
 * **Sessionless** mode: a transport and a server are created per request, bound to the tenant read from
 * the `X-Graal-Tenant` header (or `?tenant=`), then closed. Intended consequence: the tenant is
 * decided by the bearer of the connection, never by the content of a tool call, and no
 * structure is shared between two tenants from one request to the next.
 *
 * `GET /healthz` answers without touching the API: it is the liveness check of the preflight and of the
 * probes. It is not authenticated, so it says NOTHING about the configuration: neither the tenants
 * served (the review of 2026-09-27 found them there), nor the authentication mode.
 *
 * Everything else first goes through the guards of `guard.ts` (Host, Origin, body size), before
 * any session is opened.
 */
export const TENANT_HEADER = 'x-graal-tenant';

/**
 * Two authentication modes, and a single invariant: **the tenant is never a tool
 * argument**.
 *
 * 1. *presented token* — the caller sends `Authorization: Bearer <agent token>`, exactly what
 *    the console's "Connect an agent" screen offers. The server relays that token and
 *    deduces the tenant from the **realm** it carries. It holds no secret.
 * 2. *graal Application* — the server holds the credentials (client credentials) and the tenant
 *    is chosen by the `X-Graal-Tenant` header. This is the mode described by the plan (P9), convenient
 *    for the demo, but **whoever reaches the port gets the agent's permissions**: it is therefore
 *    reserved to loopback, and `GRAAL_MCP_REQUIRE_BEARER=1` forbids it altogether.
 */
const LOOPBACK = new Set(['127.0.0.1', '::1', 'localhost']);

function json(
  res: ServerResponse,
  status: number,
  payload: unknown,
  headers: Record<string, string> = {},
): void {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    'Content-Type': 'application/json',
    'Content-Length': Buffer.byteLength(body),
    ...headers,
  });
  res.end(body);
}

/** JSON-RPC error outside a session: same shape as the SDK's (`id: null`). */
function rpcError(code: number, message: string, data?: Record<string, unknown>) {
  return { jsonrpc: '2.0', error: data ? { code, message, data } : { code, message }, id: null };
}

/** The detail of an error, for the log only (never for the client). */
const detailOf = (error: unknown) =>
  error instanceof Error ? (error.stack ?? error.message) : String(error);

/** A header value chosen by the caller only goes to the log escaped. */
const quoted = (value: string) => JSON.stringify(value.slice(0, 200));

export type HttpServerHandle = { server: Server; port: number; url: string; close: () => Promise<void> };

/** The "graal Application" mode has been refused by configuration. */
export class BearerRequired extends Error {
  constructor() {
    super(
      'This MCP server requires the caller’s token: header `Authorization: Bearer <agent token>`. ' +
        'The exact step is in the console, "Connect an agent" screen.',
    );
    this.name = 'BearerRequired';
  }
}

/** Mode 1: the caller presents its token; the tenant comes from that token's realm. */
function openPresentedSession(
  config: ServerConfig,
  bearer: string,
  requested: string | undefined,
  /** Tenant already resolved (and its token checked) on `/t/<tenant>/mcp`: it replaces the static list. */
  resolved?: TenantConfig,
  profile?: McpProfile,
  inboundTrace?: TraceContext,
) {
  const tenant = resolved ?? tenantByRealm(config, realmOf(bearer, config.keycloakUrl));
  if (requested && requested !== tenant.tenant) {
    throw new UnknownTenantError(requested, [tenant.tenant]);
  }
  return createServer({
    config,
    tenant,
    tokens: new PresentedToken(bearer, config.keycloakUrl),
    ...(profile ? { profile } : {}),
    ...(inboundTrace ? { inboundTrace } : {}),
  });
}

/** Mode 2: the server holds the credentials of the graal Application of the requested tenant. */
function openApplicationSession(
  config: ServerConfig,
  tokens: TokenSource,
  requested: string | undefined,
  profile?: McpProfile,
  inboundTrace?: TraceContext,
) {
  if (config.requireBearer) throw new BearerRequired();
  return openSession(config, tokens, requested, profile, inboundTrace);
}

export async function startHttp(
  config: ServerConfig,
  log: (line: string) => void = () => {},
): Promise<HttpServerHandle> {
  const tokens = new TokenProvider(config);

  const httpServer = createHttpServer((req, res) => {
    void handle(req, res).catch((error: unknown) => {
      // The detail (message, stack) may carry a path, an internal URL, a secret: it goes to the
      // log (stderr) under a short reference, and the client only receives that reference.
      const ref = randomUUID().slice(0, 8);
      log(`error 500 [ref ${ref}] ${req.method ?? ''} ${quoted(req.url ?? '')} : ${detailOf(error)}`);
      if (!res.headersSent) json(res, 500, rpcError(-32603, 'internal error', { ref }));
      else res.end();
    });
  });

  // Tenant directory of `/t/<tenant>/…`: `GRAAL_MCP_TENANTS` first (optional override),
  // otherwise graal-api. `/mcp` does not touch it: its list stays static.
  const directory = config.oauth
    ? new TenantDirectory(config.apiBaseUrl, config.oauth.clientId, { log })
    : undefined;
  const tenantOf = async (name: string): Promise<TenantConfig | undefined> =>
    config.tenants.get(name) ?? (await directory?.find(name));

  const unavailable = (res: ServerResponse) =>
    json(res, 503, { error: 'Tenant directory unavailable, retry.' }, { 'Retry-After': '5' });

  /**
   * Metadata (RFC 9728, RFC 8414) and registration (RFC 7591). Public and without effect: the `Origin`
   * is not required to be in the list of browsers allowed on `/mcp`; `GET` returns public documents
   * (`Access-Control-Allow-Origin: *`), `POST /register` only accepts an `Origin` from claude.ai /
   * claude.com. Nothing is created anywhere, no token is read.
   */
  async function handleOAuthDiscovery(
    req: IncomingMessage,
    res: ServerResponse,
    route: Exclude<OAuthRoute, { kind: 'mcp' | 'kc-metadata' }>,
    oauth: NonNullable<ServerConfig['oauth']>,
    refuse: (refusal: NonNullable<ReturnType<typeof checkOrigin>>) => void,
  ): Promise<void> {
    let tenant: TenantConfig | undefined;
    try {
      tenant = await tenantOf(route.tenant);
    } catch (error) {
      if (!(error instanceof TenantDirectoryUnavailable)) throw error;
      unavailable(res);
      return;
    }
    if (!tenant) {
      json(res, 404, { error: 'Tenant unknown to this MCP server.' });
      return;
    }
    const isRegister = route.kind === 'register';
    const origin = Array.isArray(req.headers.origin) ? req.headers.origin[0] : req.headers.origin;
    const cors: Record<string, string> = {};
    if (isRegister) {
      const refusal = checkOrigin(req.headers.origin, CLAUDE_ORIGINS);
      if (refusal) {
        refuse(refusal);
        return;
      }
      if (origin !== undefined) cors['Access-Control-Allow-Origin'] = origin;
      cors['Vary'] = 'Origin';
    } else {
      cors['Access-Control-Allow-Origin'] = '*';
    }

    if (req.method === 'OPTIONS') {
      res.writeHead(204, {
        ...cors,
        'Access-Control-Allow-Methods': isRegister ? 'POST, OPTIONS' : 'GET, OPTIONS',
        'Access-Control-Allow-Headers': 'content-type, mcp-protocol-version',
        'Access-Control-Max-Age': '600',
      });
      res.end();
      return;
    }

    if (isRegister) {
      if (req.method !== 'POST') {
        json(
          res,
          405,
          { error: 'invalid_request', error_description: 'POST expected.' },
          { ...cors, Allow: 'POST, OPTIONS' },
        );
        return;
      }
      let body: unknown;
      try {
        body = await readJsonBody(req, Math.min(config.maxBodyBytes, 16_384));
      } catch (error) {
        if (error instanceof BodyTooLarge) {
          json(
            res,
            413,
            { error: 'invalid_client_metadata', error_description: 'Request body too large.' },
            { ...cors, Connection: 'close' },
          );
          return;
        }
        if (error instanceof BodyNotJson) {
          json(res, 400, { error: 'invalid_client_metadata', error_description: 'JSON expected.' }, cors);
          return;
        }
        throw error;
      }
      const result = registerClient(oauth, body);
      if (result.status === 400) log(`registration refused (${route.tenant}): ${result.body.error}`);
      json(res, result.status, result.body, { ...cors, 'Cache-Control': 'no-store' });
      return;
    }

    if (req.method !== 'GET' && req.method !== 'HEAD') {
      json(res, 405, { error: 'GET expected.' }, { ...cors, Allow: 'GET, OPTIONS' });
      return;
    }
    json(res, 200, protectedResourceMetadata(oauth, route.tenant, keycloakIssuer(config, tenant.realm)), {
      ...cors,
      'Cache-Control': 'public, max-age=60',
    });
  }

  const keycloakMetadata = new KeycloakMetadata(config.keycloakInternalUrl, { log });

  /**
   * `GET /.well-known/oauth-authorization-server/realms/<realm>` on the IDENTITY host (Keycloak's
   * VirtualServer relays this path alone here, with this server's `Host` header). The document is
   * Keycloak's, issuer included; for a known tenant realm only `registration_endpoint` changes. Another
   * realm is returned as is (transparent): Keycloak's other clients see no difference.
   */
  async function handleKeycloakMetadata(
    req: IncomingMessage,
    res: ServerResponse,
    realm: string,
    oauth: NonNullable<ServerConfig['oauth']>,
  ): Promise<void> {
    const cors = { 'Access-Control-Allow-Origin': '*' };
    if (req.method === 'OPTIONS') {
      res.writeHead(204, {
        ...cors,
        'Access-Control-Allow-Methods': 'GET, OPTIONS',
        'Access-Control-Allow-Headers': 'content-type, mcp-protocol-version',
        'Access-Control-Max-Age': '600',
      });
      res.end();
      return;
    }
    if (req.method !== 'GET' && req.method !== 'HEAD') {
      json(res, 405, { error: 'GET expected.' }, { ...cors, Allow: 'GET, OPTIONS' });
      return;
    }
    try {
      const doc = await keycloakMetadata.get(realm);
      if (!doc) {
        json(res, 404, { error: 'not_found' }, cors);
        return;
      }
      const tenant =
        [...config.tenants.values()].find((t) => t.realm === realm) ?? (await directory?.findByRealm(realm));
      json(res, 200, tenant ? withRegistration(doc, oauth, tenant.tenant) : doc, {
        ...cors,
        'Cache-Control': 'public, max-age=60',
      });
    } catch (error) {
      if (!(error instanceof KeycloakUnavailable) && !(error instanceof TenantDirectoryUnavailable))
        throw error;
      unavailable(res);
    }
  }

  async function handle(req: IncomingMessage, res: ServerResponse): Promise<void> {
    // Fixed base: the `Host` header is chosen by the caller, it is not used to read the path.
    const url = new URL(req.url ?? '/', 'http://graal-mcp.invalid');

    if (url.pathname === '/healthz') {
      // Nothing that describes the configuration: neither tenants nor authentication mode.
      json(res, 200, {
        status: 'ok',
        server: SERVER_NAME,
        version: SERVER_VERSION,
        tools: exposedTools(config.allowDestructive).length,
      });
      return;
    }

    const refuse = (refusal: NonNullable<ReturnType<typeof checkHost>>) => {
      log(`refusal 403 (${refusal.reason}) : ${quoted(refusal.value)} ${req.method ?? ''} ${url.pathname}`);
      json(res, refusal.status, rpcError(-32000, refusal.message));
    };

    // The host name is guarded for EVERY route (DNS rebinding).
    const hostRefusal = checkHost(config, req.headers);
    if (hostRefusal) {
      refuse(hostRefusal);
      return;
    }

    // OAuth routes (connectors): only if GRAAL_MCP_PUBLIC_URL is set.
    let resolvedTenant: TenantConfig | undefined;
    const route = config.oauth ? matchOAuthRoute(url.pathname) : undefined;
    if (route && config.oauth) {
      if (route.kind === 'kc-metadata') {
        await handleKeycloakMetadata(req, res, route.realm, config.oauth);
        return;
      }
      if (route.kind !== 'mcp') {
        await handleOAuthDiscovery(req, res, route, config.oauth, refuse);
        return;
      }
      try {
        resolvedTenant = await tenantOf(route.tenant);
      } catch (error) {
        if (!(error instanceof TenantDirectoryUnavailable)) throw error;
        unavailable(res);
        return;
      }
      if (!resolvedTenant) {
        json(res, 404, { error: 'Tenant unknown to this MCP server.' });
        return;
      }
    }

    // `/mcp` (header token) and `/t/<tenant>/mcp` (connector): same guards, Origin included.
    const originRefusal = checkOrigin(req.headers.origin, config.allowedOrigins);
    if (originRefusal) {
      refuse(originRefusal);
      return;
    }

    if (url.pathname !== '/mcp' && route?.kind !== 'mcp') {
      json(res, 404, { error: 'MCP entry point: POST /mcp. Liveness: GET /healthz.' });
      return;
    }

    // Connector: without a valid token for THIS tenant, 401 + WWW-Authenticate (RFC 9728 §5.1), before
    // reading the body. It is what makes the client discover the authorization server.
    if (route?.kind === 'mcp' && config.oauth) {
      const presented = /^Bearer (.+)$/.exec(req.headers.authorization ?? '')?.[1];
      const problem =
        presented && resolvedTenant && tokenProblem(presented, resolvedTenant, config.keycloakUrl);
      if (problem && problem.status === 403) {
        // A readable token but from another realm: flat refusal, without restarting the authorization flow.
        log(`403 refusal (token from another realm): /t/${route.tenant}/mcp`);
        json(res, 403, {
          jsonrpc: '2.0',
          error: { code: -32001, error: true, kind: 'forbidden', message: problem.description },
          id: null,
        });
        return;
      }
      if (!presented || problem) {
        const challenge = wwwAuthenticate(
          config.oauth,
          route.tenant,
          problem ? { error: 'invalid_token', description: problem.description } : undefined,
        );
        json(
          res,
          401,
          {
            jsonrpc: '2.0',
            error: {
              code: -32001,
              error: true,
              kind: 'unauthorized',
              message: problem ? problem.description : 'Authentication required.',
            },
            id: null,
          },
          { 'WWW-Authenticate': challenge },
        );
        return;
      }
    }

    // `?profile=read`: only the read tools. An unknown value is refused (400), never ignored.
    let profile: McpProfile | undefined;
    try {
      profile = parseProfile(url.searchParams.get('profile'));
    } catch (error) {
      json(res, 400, rpcError(-32602, error instanceof Error ? error.message : 'Profile refused.'));
      return;
    }

    // The body is read (and bounded) before any session: a refused body costs neither a token nor a call.
    let body: unknown;
    if (req.method === 'POST') {
      try {
        body = await readJsonBody(req, config.maxBodyBytes);
      } catch (error) {
        if (error instanceof BodyTooLarge) {
          log(`refusal 413 : ${error.message}`);
          // `Connection: close`: the rest of the body is not read, the connection is no longer used.
          json(res, 413, rpcError(-32000, error.message), { Connection: 'close' });
          return;
        }
        if (error instanceof BodyNotJson) {
          json(res, 400, rpcError(-32700, error.message));
          return;
        }
        throw error;
      }
    }

    const bearer = /^Bearer (.+)$/.exec(req.headers.authorization ?? '')?.[1];
    const header = req.headers[TENANT_HEADER];
    // On `/t/<tenant>/mcp`, the tenant is that of the path: neither the header nor `?tenant=` changes it.
    const requested =
      route?.kind === 'mcp'
        ? route.tenant
        : ((Array.isArray(header) ? header[0] : header) ?? url.searchParams.get('tenant') ?? undefined);

    // Incoming W3C `traceparent`: if valid, the tool calls of this request join the
    // caller's trace (the SAME header goes to graal-api); invalid or absent, a fresh trace as before.
    const traceHeader = req.headers['traceparent'];
    const inboundTrace = parseTraceparent(Array.isArray(traceHeader) ? undefined : traceHeader);

    let server;
    try {
      server = bearer
        ? openPresentedSession(
            config,
            bearer,
            requested,
            route?.kind === 'mcp' ? resolvedTenant : undefined,
            profile,
            inboundTrace,
          )
        : openApplicationSession(config, tokens, requested, profile, inboundTrace);
    } catch (error) {
      // An unknown tenant is a session error, not a tool result: it is refused here.
      const status = error instanceof UnknownTenantError ? 403 : error instanceof BearerRequired ? 401 : 500;
      json(
        res,
        status,
        { jsonrpc: '2.0', error: { code: -32001, ...toToolErrorPayload(error) } },
        // RFC 6750 §3: a 401 announces its scheme. Deliberately without `resource_metadata`: `/mcp` does not say
        // which tenant is concerned; the connector uses `/t/<tenant>/mcp`.
        status === 401 ? { 'WWW-Authenticate': 'Bearer realm="graal-mcp"' } : {},
      );
      return;
    }

    // sessionIdGenerator: undefined => sessionless mode (one request, one server, one tenant).
    const transport = new StreamableHTTPServerTransport({ sessionIdGenerator: undefined });
    res.on('close', () => {
      void transport.close();
      void server.close();
    });
    await server.connect(transport);
    await transport.handleRequest(req, res, body);
  }

  if (!config.requireBearer && !LOOPBACK.has(config.httpHost)) {
    throw new Error(
      `Refusing to listen on ${config.httpHost} with the server credentials: ` +
        'outside loopback, require the caller’s token (GRAAL_MCP_REQUIRE_BEARER=1).',
    );
  }
  // Listening on all interfaces means being reached under a name that the configuration must
  // state: without it, the guard would only allow local loopback and refuse everything else with 403.
  // Fail here, at startup, rather than on a client's first request.
  if (isWildcardHost(config.httpHost) && !config.allowedHostsDeclared) {
    throw new Error(
      `Refusing to listen on ${config.httpHost} without GRAAL_MCP_ALLOWED_HOSTS: ` +
        'declare the name or names under which this server is reached (e.g. mcp.example.com), ' +
        'the only ones accepted in the Host header (protection against DNS rebinding).',
    );
  }

  await new Promise<void>((resolve, reject) => {
    httpServer.once('error', reject);
    httpServer.listen(config.httpPort, config.httpHost, resolve);
  });

  const address = httpServer.address();
  const port = typeof address === 'object' && address ? address.port : config.httpPort;
  const publicUrl = `http://${config.httpHost}:${port}/mcp`;
  log(
    `graal MCP server on ${publicUrl} (${exposedTools(config.allowDestructive).length} tools, liveness: /healthz, ` +
      `authentication: ${config.requireBearer ? 'caller’s token required' : 'caller’s token, otherwise graal Application'}; ` +
      `accepted hosts: ${config.allowedHosts.join(', ')}; accepted origins: ${config.allowedOrigins.join(', ') || 'none'}; ` +
      `body ≤ ${config.maxBodyBytes} bytes)`,
  );

  return {
    server: httpServer,
    port,
    url: publicUrl,
    close: () => new Promise<void>((resolve) => httpServer.close(() => resolve())),
  };
}
