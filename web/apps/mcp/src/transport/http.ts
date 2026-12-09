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
 * Transport Streamable HTTP — c'est la forme exigée par la démo (« serveur MCP en HTTP, joignable,
 * `list_projects` en smoke vert au preflight »).
 *
 * Mode **sans session** : un transport et un serveur sont créés par requête, liés au tenant lu dans
 * l'en-tête `X-Graal-Tenant` (ou `?tenant=`), puis refermés. Conséquence voulue : le tenant est
 * décidé par le porteur de la connexion, jamais par le contenu d'un appel d'outil, et aucune
 * structure n'est partagée entre deux tenants d'une requête à l'autre.
 *
 * `GET /healthz` répond sans toucher à l'API : c'est le contrôle de vivacité du preflight et des
 * sondes. Il n'est pas authentifié, il ne dit donc RIEN de la configuration : ni les tenants
 * servis (la revue du 2026-09-27 les y a trouvés), ni le mode d'authentification.
 *
 * Tout le reste passe d'abord par les gardes de `guard.ts` (Host, Origin, taille du corps), avant
 * la moindre ouverture de session.
 */
export const TENANT_HEADER = 'x-graal-tenant';

/**
 * Deux modes d'authentification, et un seul invariant : **le tenant n'est jamais un argument
 * d'outil**.
 *
 * 1. *jeton présenté* — l'appelant envoie `Authorization: Bearer <jeton d'agent>`, exactement ce
 *    que propose l'écran « Connecter un agent » de la console. Le serveur relaie ce jeton et
 *    déduit le tenant du **realm** qu'il porte. Il ne détient aucun secret.
 * 2. *Application graal* — le serveur détient les identifiants (client credentials) et le tenant
 *    est choisi par l'en-tête `X-Graal-Tenant`. C'est le mode décrit par le plan (P9), pratique
 *    pour la démo, mais **quiconque atteint le port obtient les droits de l'agent** : il est donc
 *    réservé au loopback, et `GRAAL_MCP_REQUIRE_BEARER=1` l'interdit tout à fait.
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

/** Erreur JSON-RPC hors session : même forme que celles du SDK (`id: null`). */
function rpcError(code: number, message: string, data?: Record<string, unknown>) {
  return { jsonrpc: '2.0', error: data ? { code, message, data } : { code, message }, id: null };
}

/** Le détail d'une erreur, pour le journal seulement (jamais pour le client). */
const detailOf = (error: unknown) =>
  error instanceof Error ? (error.stack ?? error.message) : String(error);

/** Une valeur d'en-tête choisie par l'appelant ne part au journal qu'échappée. */
const quoted = (value: string) => JSON.stringify(value.slice(0, 200));

export type HttpServerHandle = { server: Server; port: number; url: string; close: () => Promise<void> };

/** Le mode « Application graal » a été refusé par configuration. */
export class BearerRequired extends Error {
  constructor() {
    super(
      'Ce serveur MCP exige le jeton de l’appelant : en-tête `Authorization: Bearer <jeton d’agent>`. ' +
        'Le geste exact est dans la console, écran « Connecter un agent ».',
    );
    this.name = 'BearerRequired';
  }
}

/** Mode 1 : l'appelant présente son jeton ; le tenant vient du realm de ce jeton. */
function openPresentedSession(
  config: ServerConfig,
  bearer: string,
  requested: string | undefined,
  /** Tenant déjà résolu (et son jeton contrôlé) sur `/t/<tenant>/mcp` : il remplace la liste statique. */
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

/** Mode 2 : le serveur détient les identifiants de l'Application graal du tenant demandé. */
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
      // Le détail (message, pile) peut porter un chemin, une URL interne, un secret : il part au
      // journal (stderr) sous une référence courte, et le client ne reçoit que cette référence.
      const ref = randomUUID().slice(0, 8);
      log(`erreur 500 [ref ${ref}] ${req.method ?? ''} ${quoted(req.url ?? '')} : ${detailOf(error)}`);
      if (!res.headersSent) json(res, 500, rpcError(-32603, 'internal error', { ref }));
      else res.end();
    });
  });

  // Annuaire des tenants de `/t/<tenant>/…` : `GRAAL_MCP_TENANTS` d'abord (surcharge facultative),
  // sinon graal-api. `/mcp` n'y touche pas : sa liste reste statique.
  const directory = config.oauth
    ? new TenantDirectory(config.apiBaseUrl, config.oauth.clientId, { log })
    : undefined;
  const tenantOf = async (name: string): Promise<TenantConfig | undefined> =>
    config.tenants.get(name) ?? (await directory?.find(name));

  const unavailable = (res: ServerResponse) =>
    json(res, 503, { error: 'Annuaire des tenants indisponible, réessayer.' }, { 'Retry-After': '5' });

  /**
   * Métadonnées (RFC 9728, RFC 8414) et inscription (RFC 7591). Publiques et sans effet : l'`Origin`
   * n'est pas exigé dans la liste des navigateurs admis sur `/mcp` ; `GET` rend des documents publics
   * (`Access-Control-Allow-Origin: *`), `POST /register` n'accepte un `Origin` que celui de claude.ai /
   * claude.com. Rien n'est créé nulle part, aucun jeton n'est lu.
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
      json(res, 404, { error: 'Tenant inconnu de ce serveur MCP.' });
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
          { error: 'invalid_request', error_description: 'POST attendu.' },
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
            { error: 'invalid_client_metadata', error_description: 'Corps trop volumineux.' },
            { ...cors, Connection: 'close' },
          );
          return;
        }
        if (error instanceof BodyNotJson) {
          json(res, 400, { error: 'invalid_client_metadata', error_description: 'JSON attendu.' }, cors);
          return;
        }
        throw error;
      }
      const result = registerClient(oauth, body);
      if (result.status === 400) log(`inscription refusée (${route.tenant}) : ${result.body.error}`);
      json(res, result.status, result.body, { ...cors, 'Cache-Control': 'no-store' });
      return;
    }

    if (req.method !== 'GET' && req.method !== 'HEAD') {
      json(res, 405, { error: 'GET attendu.' }, { ...cors, Allow: 'GET, OPTIONS' });
      return;
    }
    json(res, 200, protectedResourceMetadata(oauth, route.tenant, keycloakIssuer(config, tenant.realm)), {
      ...cors,
      'Cache-Control': 'public, max-age=60',
    });
  }

  const keycloakMetadata = new KeycloakMetadata(config.keycloakInternalUrl, { log });

  /**
   * `GET /.well-known/oauth-authorization-server/realms/<realm>` sur l'hôte d'IDENTITÉ (le VirtualServer de
   * Keycloak relaie ce seul chemin ici, avec l'en-tête `Host` de ce serveur). Le document est celui de
   * Keycloak, issuer compris ; pour un realm de tenant connu seul `registration_endpoint` change. Un autre
   * realm est rendu tel quel (transparent) : les autres clients de Keycloak ne voient aucune différence.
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
      json(res, 405, { error: 'GET attendu.' }, { ...cors, Allow: 'GET, OPTIONS' });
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
    // Base fixe : l'en-tête `Host` est choisi par l'appelant, il ne sert pas à lire le chemin.
    const url = new URL(req.url ?? '/', 'http://graal-mcp.invalid');

    if (url.pathname === '/healthz') {
      // Rien qui décrive la configuration : ni tenants, ni mode d'authentification.
      json(res, 200, {
        status: 'ok',
        server: SERVER_NAME,
        version: SERVER_VERSION,
        tools: exposedTools(config.allowDestructive).length,
      });
      return;
    }

    const refuse = (refusal: NonNullable<ReturnType<typeof checkHost>>) => {
      log(`refus 403 (${refusal.reason}) : ${quoted(refusal.value)} ${req.method ?? ''} ${url.pathname}`);
      json(res, refusal.status, rpcError(-32000, refusal.message));
    };

    // Le nom d'hôte est gardé pour TOUTE route (DNS rebinding).
    const hostRefusal = checkHost(config, req.headers);
    if (hostRefusal) {
      refuse(hostRefusal);
      return;
    }

    // Routes OAuth (connecteurs) : seulement si GRAAL_MCP_PUBLIC_URL est posée.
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
        json(res, 404, { error: 'Tenant inconnu de ce serveur MCP.' });
        return;
      }
    }

    // `/mcp` (jeton en en-tête) et `/t/<tenant>/mcp` (connecteur) : mêmes gardes, Origin comprise.
    const originRefusal = checkOrigin(req.headers.origin, config.allowedOrigins);
    if (originRefusal) {
      refuse(originRefusal);
      return;
    }

    if (url.pathname !== '/mcp' && route?.kind !== 'mcp') {
      json(res, 404, { error: 'Point d’entrée MCP : POST /mcp. Vivacité : GET /healthz.' });
      return;
    }

    // Connecteur : sans jeton valable pour CE tenant, 401 + WWW-Authenticate (RFC 9728 §5.1), avant de
    // lire le corps. C'est ce qui fait découvrir le serveur d'autorisation au client.
    if (route?.kind === 'mcp' && config.oauth) {
      const presented = /^Bearer (.+)$/.exec(req.headers.authorization ?? '')?.[1];
      const problem =
        presented && resolvedTenant && tokenProblem(presented, resolvedTenant, config.keycloakUrl);
      if (problem && problem.status === 403) {
        // Un jeton lisible mais d'un autre realm : refus net, sans relancer le flux d'autorisation.
        log(`refus 403 (jeton d'un autre realm) : /t/${route.tenant}/mcp`);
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
              message: problem ? problem.description : 'Authentification requise.',
            },
            id: null,
          },
          { 'WWW-Authenticate': challenge },
        );
        return;
      }
    }

    // `?profile=read` : les seuls outils de lecture. Une valeur inconnue est refusée (400), jamais ignorée.
    let profile: McpProfile | undefined;
    try {
      profile = parseProfile(url.searchParams.get('profile'));
    } catch (error) {
      json(res, 400, rpcError(-32602, error instanceof Error ? error.message : 'Profil refusé.'));
      return;
    }

    // Le corps est lu (et borné) avant toute session : un corps refusé ne coûte ni jeton ni appel.
    let body: unknown;
    if (req.method === 'POST') {
      try {
        body = await readJsonBody(req, config.maxBodyBytes);
      } catch (error) {
        if (error instanceof BodyTooLarge) {
          log(`refus 413 : ${error.message}`);
          // `Connection: close` : le reste du corps n'est pas lu, la connexion ne sert plus.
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
    // Sur `/t/<tenant>/mcp`, le tenant est celui du chemin : ni l'en-tête ni `?tenant=` ne le changent.
    const requested =
      route?.kind === 'mcp'
        ? route.tenant
        : ((Array.isArray(header) ? header[0] : header) ?? url.searchParams.get('tenant') ?? undefined);

    // `traceparent` W3C entrant : s'il est valide, les appels d'outils de cette requête s'inscrivent dans la
    // trace de l'appelant (le MÊME en-tête part vers graal-api) ; invalide ou absent, trace neuve comme avant.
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
      // Un tenant inconnu est une erreur de session, pas un résultat d'outil : elle est refusée ici.
      const status = error instanceof UnknownTenantError ? 403 : error instanceof BearerRequired ? 401 : 500;
      json(
        res,
        status,
        { jsonrpc: '2.0', error: { code: -32001, ...toToolErrorPayload(error) } },
        // RFC 6750 §3 : un 401 annonce son schéma. Sans `resource_metadata` à dessein : `/mcp` ne dit pas
        // de quel tenant il s'agit ; le connecteur utilise `/t/<tenant>/mcp`.
        status === 401 ? { 'WWW-Authenticate': 'Bearer realm="graal-mcp"' } : {},
      );
      return;
    }

    // sessionIdGenerator: undefined => mode sans session (une requête, un serveur, un tenant).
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
      `Refus d'écouter sur ${config.httpHost} avec les identifiants du serveur : ` +
        'hors loopback, exiger le jeton de l’appelant (GRAAL_MCP_REQUIRE_BEARER=1).',
    );
  }
  // Écouter sur toutes les interfaces, c'est être joint sous un nom que la configuration doit
  // dire : sans lui, la garde n'admettrait que la boucle locale et refuserait tout le reste en 403.
  // Échouer ici, au démarrage, plutôt qu'à la première requête d'un client.
  if (isWildcardHost(config.httpHost) && !config.allowedHostsDeclared) {
    throw new Error(
      `Refus d'écouter sur ${config.httpHost} sans GRAAL_MCP_ALLOWED_HOSTS : ` +
        'déclarer le ou les noms sous lesquels ce serveur est joint (ex. mcp.exemple.fr), ' +
        'seuls admis dans l’en-tête Host (protection contre le DNS rebinding).',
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
    `serveur MCP graal sur ${publicUrl} (${exposedTools(config.allowDestructive).length} outils, vivacité : /healthz, ` +
      `authentification : ${config.requireBearer ? 'jeton de l’appelant exigé' : 'jeton de l’appelant, sinon Application graal'} ; ` +
      `hôtes admis : ${config.allowedHosts.join(', ')} ; origines admises : ${config.allowedOrigins.join(', ') || 'aucune'} ; ` +
      `corps ≤ ${config.maxBodyBytes} octets)`,
  );

  return {
    server: httpServer,
    port,
    url: publicUrl,
    close: () => new Promise<void>((resolve) => httpServer.close(() => resolve())),
  };
}
