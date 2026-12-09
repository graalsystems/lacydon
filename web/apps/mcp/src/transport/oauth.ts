// SPDX-License-Identifier: Apache-2.0
import type { OAuthConfig, ServerConfig, TenantConfig } from '../config.ts';
import { realmOf } from '../auth/token.ts';

/**
 * OAuth pour les connecteurs (claude.ai) : RFC 9728 (métadonnées de la ressource), RFC 8414
 * (métadonnées du serveur d'autorisation), RFC 7591 (inscription), spécification MCP Authorization
 * 2025-06-18 / 2025-11-25.
 *
 * Ce serveur N'ÉMET AUCUN JETON et ne crée AUCUN client. Keycloak reste le seul serveur d'autorisation :
 *
 * - `authorization_servers` de la ressource désigne le realm Keycloak du tenant ;
 * - `registration_endpoint` est ici, et se contente de RENDRE le client public qui existe déjà dans
 *   chaque realm de tenant (`graal-ui`, `token_endpoint_auth_method: none`, PKCE S256 imposé côté
 *   Keycloak) si — et seulement si — chaque `redirect_uri` demandée est dans une liste blanche exacte.
 *   Keycloak refuse l'inscription anonyme, et c'est voulu : une DCR ouverte créerait de vrais clients.
 * - le jeton obtenu est donc celui de la console (`azp = graal-ui`) : graal-api le traite comme un
 *   jeton d'UTILISATEUR, signature vérifiée par lui, comme pour un jeton collé dans un en-tête.
 *
 * L'`issuer` est CELUI DE KEYCLOAK (`<identity>/realms/<realm>`) : une façade qui annoncerait un autre
 * émetteur est refusée par claude.ai, qui le compare à l'`iss` (RFC 9207) de la réponse d'autorisation
 * (mesuré le 2026-10-29 en prod). Les métadonnées RFC 8414 sont donc servies À L'URL DE KEYCLOAK
 * (`<identity>/.well-known/oauth-authorization-server/realms/<realm>`, insertion de chemin, routée vers ce
 * serveur par le VirtualServer d'identité) ; seul `registration_endpoint` y change.
 */

/** Redirections des connecteurs de claude.ai. Liste blanche EXACTE (Keycloak compare à l'identique). */
export const CLAUDE_REDIRECT_URIS: readonly string[] = [
  'https://claude.ai/api/mcp/auth_callback',
  'https://claude.com/api/mcp/auth_callback',
];

/** Origines de navigateur des clients ci-dessus : les seules admises sur `/register` si un `Origin` est présent. */
export const CLAUDE_ORIGINS: readonly string[] = ['https://claude.ai', 'https://claude.com'];

/** Redirection d'un Claude Code : `http://localhost:<port>/callback`, ou `127.0.0.1` / `[::1]`. */
const LOOPBACK_CALLBACK = /^http:\/\/(?:localhost|127\.0\.0\.1|\[::1\]):([1-9][0-9]{0,4})\/callback$/;

/** Étendues annoncées : celles que `graal-ui` porte par défaut. Rien d'autre n'est demandé. */
export const OAUTH_SCOPES: readonly string[] = ['openid', 'profile', 'email'];

const TENANT_NAME = /^[A-Za-z0-9._-]{1,128}$/;

export type OAuthRoute =
  | { kind: 'resource-metadata'; tenant: string }
  | { kind: 'register'; tenant: string }
  | { kind: 'mcp'; tenant: string }
  /** `/.well-known/oauth-authorization-server/realms/<realm>` : relayé ici par l'hôte d'identité (VirtualServer). */
  | { kind: 'kc-metadata'; realm: string };

/** Reconnaît les routes OAuth ; `undefined` pour tout le reste (404 ou `/mcp` historique). */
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

/** RFC 9728 §3 : la ressource, son serveur d'autorisation, et comment y présenter le jeton. */
export function protectedResourceMetadata(oauth: OAuthConfig, tenant: string, keycloakIssuer: string) {
  return {
    resource: resourceUrl(oauth, tenant),
    // Le VRAI émetteur (Keycloak) : le client le compare à l'`iss` de la réponse d'autorisation (RFC 9207).
    authorization_servers: [keycloakIssuer],
    bearer_methods_supported: ['header'],
    scopes_supported: [...OAUTH_SCOPES],
    resource_name: `graal (${tenant})`,
  };
}

/** L'émetteur d'un realm, tel que Keycloak l'annonce (`KC_HOSTNAME`) : `<keycloak public>/realms/<realm>`. */
export const keycloakIssuer = (config: ServerConfig, realm: string) =>
  `${config.keycloakUrl}/realms/${encodeURIComponent(realm)}`;

/**
 * RFC 8414 d'un tenant : le document de Keycloak, identique en tout point (issuer compris) sauf
 * `registration_endpoint`, remplacé par l'inscription en liste blanche de ce serveur (la DCR de Keycloak
 * refuse l'anonyme, et une DCR ouverte créerait de vrais clients).
 */
export function withRegistration(doc: Record<string, unknown>, oauth: OAuthConfig, tenant: string) {
  return { ...doc, registration_endpoint: `${oauth.publicUrl}/t/${tenant}/register` };
}

/** En-tête `WWW-Authenticate` d'un 401 (RFC 9728 §5.1, RFC 6750 §3). */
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
 * Le jeton présenté sur `/t/<tenant>/mcp` : renvoie une cause lisible s'il ne peut pas servir, sinon
 * `undefined`. Ne vérifie PAS la signature (c'est graal-api qui la vérifie, à chaque appel) : seulement
 * ce qui permet de répondre 401 — donc de faire reprendre le flux au client — plutôt que de laisser
 * passer un jeton périmé ou d'un autre realm jusqu'à un échec d'outil que le client ne sait pas lire.
 * Le jeton n'est jamais journalisé ni cité.
 */
export type TokenProblem = {
  /** 401 : le client peut reprendre le flux ; 403 : le jeton est lisible mais n'est pas pour ce tenant. */
  status: 401 | 403;
  description: string;
};

export function tokenProblem(
  token: string,
  tenant: TenantConfig,
  keycloakUrl: string,
  nowMs: number = Date.now(),
): TokenProblem | undefined {
  const unreadable: TokenProblem = { status: 401, description: 'jeton illisible (JWT attendu)' };
  const payload = token.split('.')[1];
  if (token.split('.').length !== 3 || !payload) return unreadable;
  let claims: { exp?: unknown };
  try {
    claims = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8')) as { exp?: unknown };
  } catch {
    return unreadable;
  }
  // Le realm est celui que l'annuaire a trouvé pour le tenant du chemin : un jeton d'un autre realm
  // n'est pas « à refaire » (le même flux donnerait le même jeton), il n'est pas pour ce tenant : 403.
  if (realmOf(token, keycloakUrl) !== tenant.realm)
    return { status: 403, description: 'jeton émis par un autre realm que celui du tenant' };
  if (typeof claims.exp === 'number' && claims.exp * 1000 <= nowMs)
    return { status: 401, description: 'jeton expiré' };
  return undefined;
}

/** Une redirect_uri est-elle admise ? Égalité EXACTE avec la liste blanche, ou le motif de Claude Code. */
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
 * RFC 7591, sans rien créer : rend le client public du realm si la demande est celle d'un client
 * public à code d'autorisation et que TOUTES ses `redirect_uris` sont dans la liste blanche.
 * Aucun secret n'existe, aucun n'est rendu.
 */
export function registerClient(oauth: OAuthConfig, body: unknown): RegistrationResult {
  const refuse = (error: string, error_description: string): RegistrationResult => ({
    status: 400,
    body: { error, error_description },
  });
  if (typeof body !== 'object' || body === null || Array.isArray(body)) {
    return refuse('invalid_client_metadata', 'Corps JSON objet attendu (RFC 7591).');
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
      `redirect_uris : une à ${MAX_REDIRECT_URIS} URI (chaînes) attendues.`,
    );
  }
  const rejected = (uris as string[]).filter((uri) => !isAllowedRedirectUri(oauth, uri));
  if (rejected.length > 0) {
    // On nomme la cause, jamais la valeur renvoyée par l'appelant.
    return refuse(
      'invalid_redirect_uri',
      `${rejected.length} redirect_uri hors de la liste blanche de ce serveur.`,
    );
  }

  // claude.ai demande `client_secret_post` (mesuré le 2026-10-30, ofid_b0c0803ea15436a2). RFC 7591
  // §3.2.1 : le serveur peut remplacer une valeur demandée, le client doit utiliser celles rendues —
  // on rend donc `none`, sans secret. Seules les méthodes à secret partagé sont ainsi ramenées à
  // `none` ; une méthode à clé (private_key_jwt, tls_client_auth) reste refusée.
  const method = metadata['token_endpoint_auth_method'];
  const replaceable = new Set(['none', 'client_secret_post', 'client_secret_basic']);
  if (method !== undefined && !(typeof method === 'string' && replaceable.has(method))) {
    return refuse(
      'invalid_client_metadata',
      'Seul token_endpoint_auth_method "none" (client public + PKCE) est offert.',
    );
  }
  const allowedGrants = new Set(['authorization_code', 'refresh_token']);
  const grants = metadata['grant_types'];
  if (
    grants !== undefined &&
    !(Array.isArray(grants) && grants.every((g) => typeof g === 'string' && allowedGrants.has(g)))
  ) {
    return refuse('invalid_client_metadata', 'grant_types : authorization_code et refresh_token seulement.');
  }
  const responses = metadata['response_types'];
  if (responses !== undefined && !(Array.isArray(responses) && responses.every((r) => r === 'code'))) {
    return refuse('invalid_client_metadata', 'response_types : "code" seulement.');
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
