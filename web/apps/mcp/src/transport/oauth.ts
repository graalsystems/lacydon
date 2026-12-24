// SPDX-License-Identifier: Apache-2.0
import type { OAuthConfig, ServerConfig, TenantConfig } from '../config.ts';
import { realmOf } from '../auth/token.ts';

/**
 * OAuth for the connectors (claude.ai): RFC 9728 (resource metadata), RFC 8414
 * (authorization server metadata), RFC 7591 (registration), MCP Authorization specification
 * 2025-06-18 / 2025-11-25.
 *
 * This server ISSUES NO TOKEN and creates NO client. Keycloak remains the only authorization server:
 *
 * - `authorization_servers` of the resource designates the tenant's Keycloak realm;
 * - `registration_endpoint` is here, and merely RETURNS the public client that already exists in
 *   each tenant realm (`graal-ui`, `token_endpoint_auth_method: none`, PKCE S256 enforced on the
 *   Keycloak side) if — and only if — each requested `redirect_uri` is in an exact allowlist.
 *   Keycloak refuses anonymous registration, and that is intended: an open DCR would create real clients.
 * - the token obtained is therefore the console's (`azp = graal-ui`): graal-api treats it as a
 *   USER token, signature verified by it, as for a token pasted into a header.
 *
 * The `issuer` is KEYCLOAK'S (`<identity>/realms/<realm>`): a facade that announced another
 * issuer is refused by claude.ai, which compares it with the `iss` (RFC 9207) of the authorization response
 * (measured on 2026-10-29 in prod). The RFC 8414 metadata are therefore served AT KEYCLOAK'S URL
 * (`<identity>/.well-known/oauth-authorization-server/realms/<realm>`, path insertion, routed to this
 * server by the identity VirtualServer); only `registration_endpoint` changes in them.
 */

/** Redirects of the claude.ai connectors. EXACT allowlist (Keycloak compares verbatim). */
export const CLAUDE_REDIRECT_URIS: readonly string[] = [
  'https://claude.ai/api/mcp/auth_callback',
  'https://claude.com/api/mcp/auth_callback',
];

/** Browser origins of the clients above: the only ones allowed on `/register` if an `Origin` is present. */
export const CLAUDE_ORIGINS: readonly string[] = ['https://claude.ai', 'https://claude.com'];

/** Redirect of a Claude Code: `http://localhost:<port>/callback`, or `127.0.0.1` / `[::1]`. */
const LOOPBACK_CALLBACK = /^http:\/\/(?:localhost|127\.0\.0\.1|\[::1\]):([1-9][0-9]{0,4})\/callback$/;

/** Advertised scopes: those `graal-ui` carries by default. Nothing else is requested. */
export const OAUTH_SCOPES: readonly string[] = ['openid', 'profile', 'email'];

const TENANT_NAME = /^[A-Za-z0-9._-]{1,128}$/;

export type OAuthRoute =
  | { kind: 'resource-metadata'; tenant: string }
  | { kind: 'register'; tenant: string }
  | { kind: 'mcp'; tenant: string }
  /** `/.well-known/oauth-authorization-server/realms/<realm>`: relayed here by the identity host (VirtualServer). */
  | { kind: 'kc-metadata'; realm: string };

/** Recognizes the OAuth routes; `undefined` for everything else (404 or the historical `/mcp`). */
export function matchOAuthRoute(pathname: string): OAuthRoute | undefined {
  const patterns: [RegExp, 'resource-metadata' | 'register' | 'mcp' | 'kc-metadata'][] = [
    [/^\/\.well-known\/oauth-protected-resource\/t\/([^/]+)\/mcp$/, 'resource-metadata'],
    [/^\/\.well-known\/oauth-authorization-server\/realms\/([^/]+)$/, 'kc-metadata'],
    [/^\/t\/([^/]+)\/register$/, 'register'],
    [/^\/t\/([^/]+)\/mcp$/, 'mcp'],
  ];
  for (const [pattern, kind] of patterns) {
    const match = pattern.exec(pathname);
    if (!match?.[1]) continue;
    let tenant: string;
    try {
      tenant = decodeURIComponent(match[1]);
    } catch {
      return undefined;
    }
    if (!TENANT_NAME.test(tenant)) return undefined;
    return kind === 'kc-metadata' ? { kind, realm: tenant } : { kind, tenant };
  }
  return undefined;
}

export const resourceUrl = (oauth: OAuthConfig, tenant: string) => `${oauth.publicUrl}/t/${tenant}/mcp`;
export const issuerUrl = (oauth: OAuthConfig, tenant: string) => `${oauth.publicUrl}/t/${tenant}`;
export const resourceMetadataUrl = (oauth: OAuthConfig, tenant: string) =>
  `${oauth.publicUrl}/.well-known/oauth-protected-resource/t/${tenant}/mcp`;

/** RFC 9728 §3: the resource, its authorization server, and how to present the token to it. */
export function protectedResourceMetadata(oauth: OAuthConfig, tenant: string, keycloakIssuer: string) {
  return {
    resource: resourceUrl(oauth, tenant),
    // The REAL issuer (Keycloak): the client compares it with the `iss` of the authorization response (RFC 9207).
    authorization_servers: [keycloakIssuer],
    bearer_methods_supported: ['header'],
    scopes_supported: [...OAUTH_SCOPES],
    resource_name: `graal (${tenant})`,
  };
}

/** The issuer of a realm, as Keycloak announces it (`KC_HOSTNAME`): `<keycloak public>/realms/<realm>`. */
export const keycloakIssuer = (config: ServerConfig, realm: string) =>
  `${config.keycloakUrl}/realms/${encodeURIComponent(realm)}`;

/**
 * RFC 8414 of a tenant: Keycloak's document, identical in every respect (issuer included) except
 * `registration_endpoint`, replaced by this server's allowlisted registration (Keycloak's DCR
 * refuses anonymous requests, and an open DCR would create real clients).
 */
export function withRegistration(doc: Record<string, unknown>, oauth: OAuthConfig, tenant: string) {
  return { ...doc, registration_endpoint: `${oauth.publicUrl}/t/${tenant}/register` };
}

/** `WWW-Authenticate` header of a 401 (RFC 9728 §5.1, RFC 6750 §3). */
export function wwwAuthenticate(
  oauth: OAuthConfig,
  tenant: string,
  problem?: { error: 'invalid_token'; description: string },
): string {
  const parts = problem ? [`error="${problem.error}"`, `error_description="${problem.description}"`] : [];
  parts.push(`resource_metadata="${resourceMetadataUrl(oauth, tenant)}"`);
  return `Bearer ${parts.join(', ')}`;
}

/**
 * The token presented on `/t/<tenant>/mcp`: returns a readable cause if it cannot be used, otherwise
 * `undefined`. Does NOT verify the signature (graal-api verifies it, on every call): only
 * what makes it possible to answer 401 — hence to make the client resume the flow — rather than let
 * an expired token or one from another realm through to a tool failure that the client cannot read.
 * The token is never logged or quoted.
 */
export type TokenProblem = {
  /** 401: the client can resume the flow; 403: the token is readable but is not for this tenant. */
  status: 401 | 403;
  description: string;
};

export function tokenProblem(
  token: string,
  tenant: TenantConfig,
  keycloakUrl: string,
  nowMs: number = Date.now(),
): TokenProblem | undefined {
  const unreadable: TokenProblem = { status: 401, description: 'unreadable token (JWT expected)' };
  const payload = token.split('.')[1];
  if (token.split('.').length !== 3 || !payload) return unreadable;
  let claims: { exp?: unknown };
  try {
    claims = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8')) as { exp?: unknown };
  } catch {
    return unreadable;
  }
  // The realm is the one the directory found for the tenant of the path: a token from another realm
  // is not "to be redone" (the same flow would give the same token), it is not for this tenant: 403.
  if (realmOf(token, keycloakUrl) !== tenant.realm)
    return { status: 403, description: 'token issued by a realm other than the tenant’s' };
  if (typeof claims.exp === 'number' && claims.exp * 1000 <= nowMs)
    return { status: 401, description: 'token expired' };
  return undefined;
}

/** Is a redirect_uri allowed? EXACT equality with the allowlist, or the Claude Code pattern. */
export function isAllowedRedirectUri(oauth: OAuthConfig, uri: string): boolean {
  if (CLAUDE_REDIRECT_URIS.includes(uri) || oauth.extraRedirectUris.includes(uri)) return true;
  const loopback = LOOPBACK_CALLBACK.exec(uri);
  return loopback?.[1] !== undefined && Number(loopback[1]) <= 65_535;
}

export type RegistrationResult =
  | { status: 201; body: Record<string, unknown> }
  | { status: 400; body: { error: string; error_description: string } };

const MAX_REDIRECT_URIS = 10;

/**
 * RFC 7591, without creating anything: returns the realm's public client if the request is that of a public
 * authorization code client and ALL its `redirect_uris` are in the allowlist.
 * No secret exists, none is returned.
 */
export function registerClient(oauth: OAuthConfig, body: unknown): RegistrationResult {
  const refuse = (error: string, error_description: string): RegistrationResult => ({
    status: 400,
    body: { error, error_description },
  });
  if (typeof body !== 'object' || body === null || Array.isArray(body)) {
    return refuse('invalid_client_metadata', 'A JSON object body is expected (RFC 7591).');
  }
  const metadata = body as Record<string, unknown>;

  const uris = metadata['redirect_uris'];
  if (
    !Array.isArray(uris) ||
    uris.length === 0 ||
    uris.length > MAX_REDIRECT_URIS ||
    !uris.every((u) => typeof u === 'string')
  ) {
    return refuse(
      'invalid_redirect_uri',
      `redirect_uris: one to ${MAX_REDIRECT_URIS} URIs (strings) expected.`,
    );
  }
  const rejected = (uris as string[]).filter((uri) => !isAllowedRedirectUri(oauth, uri));
  if (rejected.length > 0) {
    // We name the cause, never the value sent by the caller.
    return refuse('invalid_redirect_uri', `${rejected.length} redirect_uri outside this server’s allowlist.`);
  }

  // claude.ai asks for `client_secret_post` (measured on 2026-10-30, ofid_b0c0803ea15436a2). RFC 7591
  // §3.2.1: the server may replace a requested value, the client must use the ones returned —
  // so we return `none`, without a secret. Only the shared-secret methods are brought back to
  // `none` this way; a key-based method (private_key_jwt, tls_client_auth) remains refused.
  const method = metadata['token_endpoint_auth_method'];
  const replaceable = new Set(['none', 'client_secret_post', 'client_secret_basic']);
  if (method !== undefined && !(typeof method === 'string' && replaceable.has(method))) {
    return refuse(
      'invalid_client_metadata',
      'Only token_endpoint_auth_method "none" (public client + PKCE) is offered.',
    );
  }
  const allowedGrants = new Set(['authorization_code', 'refresh_token']);
  const grants = metadata['grant_types'];
  if (
    grants !== undefined &&
    !(Array.isArray(grants) && grants.every((g) => typeof g === 'string' && allowedGrants.has(g)))
  ) {
    return refuse('invalid_client_metadata', 'grant_types: authorization_code and refresh_token only.');
  }
  const responses = metadata['response_types'];
  if (responses !== undefined && !(Array.isArray(responses) && responses.every((r) => r === 'code'))) {
    return refuse('invalid_client_metadata', 'response_types: "code" only.');
  }

  return {
    status: 201,
    body: {
      client_id: oauth.clientId,
      redirect_uris: uris,
      token_endpoint_auth_method: 'none',
      grant_types: ['authorization_code', 'refresh_token'],
      response_types: ['code'],
    },
  };
}
