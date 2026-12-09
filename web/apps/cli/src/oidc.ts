// SPDX-License-Identifier: Apache-2.0
import type { Context } from './context.ts';
import { CliError, EXIT } from './errors.ts';
import { checkUrl, clean, http, num, str } from './http.ts';
import type { Session } from './store.ts';

export const DEFAULT_CLIENT_ID = 'graal-cli';
const DEVICE_GRANT = 'urn:ietf:params:oauth:grant-type:device_code';
const FORM = { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' };
/** Un realm Keycloak : il finit dans une URL et, jamais, dans un chemin de fichier. */
const KEYCLOAK_REALM = /^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$/;
/** RFC 8628 §6.1 : un code court, lisible ; rien d'autre ne s'affiche. */
const USER_CODE = /^[A-Za-z0-9-]{4,32}$/;

export function checkKeycloakRealm(realm: string, what: string): string {
  if (!KEYCLOAK_REALM.test(realm)) throw new CliError(EXIT.error, `${what}: unexpected realm name: refused.`);
  return realm;
}

/** `--url` : l'origine de la console (`https://app.graal.systems`) ou la base du contrat (`…/api/v1`). */
export function normalizeTarget(raw: string, ctx: Pick<Context, 'env'>): { origin: string; apiUrl: string } {
  const url = checkUrl(raw, '--url', ctx);
  const path = url.pathname.replace(/\/+$/, '');
  if (path !== '' && path !== '/api/v1') {
    throw new CliError(
      EXIT.usage,
      `--url: give the address of the console (https://app.example.com), not ${raw}.`,
    );
  }
  if (url.search || url.hash) throw new CliError(EXIT.usage, '--url: no query string nor fragment.');
  return { origin: url.origin, apiUrl: `${url.origin}/api/v1` };
}

/**
 * Comme la console : son `env.js` (servi par l'origine, rempli par le chart) dit où est Keycloak
 * (`oidcBaseUrl`) et où est l'API (`apiUrl`). Rien de secret n'y est. Absent ou illisible : `{}` —
 * l'appelant exige alors `--oidc-url`. L'API doit être à la MÊME origine que `--url` (le jeton d'accès
 * y part) ; `oidcBaseUrl` passe par `checkUrl` dans `discover`.
 */
export async function readConsoleEnv(
  ctx: Context,
  origin: string,
): Promise<{ oidcBaseUrl?: string; apiUrl?: string }> {
  let text: string;
  try {
    const response = await http(ctx, `${origin}/env.js`, { headers: { Accept: '*/*' }, timeoutMs: 10_000 });
    if (response.status !== 200) return {};
    text = response.text;
  } catch {
    return {};
  }
  const field = (name: string) => {
    const match = new RegExp(`\\b${name}\\s*:\\s*(['"])([^'"\\n\\r]*)\\1`).exec(text);
    const value = match?.[2]?.trim();
    // Une variable que l'envsubst n'a pas remplacée (`${GRAAL_…}`) n'est pas une valeur.
    return value && !value.includes('${') ? value : undefined;
  };
  const result: { oidcBaseUrl?: string; apiUrl?: string } = {};
  const oidc = field('oidcBaseUrl');
  const api = field('apiUrl');
  if (oidc) result.oidcBaseUrl = oidc;
  if (api) {
    let apiUrl: URL;
    try {
      apiUrl = new URL(api, `${origin}/`);
    } catch {
      return result;
    }
    if (apiUrl.origin !== origin) {
      throw new CliError(
        EXIT.error,
        `env.js of ${origin} sends the API to another origin (${clean(apiUrl.origin)}): refused.`,
        'Pass --url <the API>/api/v1 and --oidc-url explicitly.',
      );
    }
    result.apiUrl = apiUrl.toString().replace(/\/+$/, '');
  }
  return result;
}

/** Le lookup public `tenant → realm` de la console (`GET /tenants/{id}?attribute=realm`). */
export async function lookupRealm(ctx: Context, apiUrl: string, tenant: string): Promise<string> {
  const response = await http(ctx, `${apiUrl}/tenants/${encodeURIComponent(tenant)}?attribute=realm`, {
    headers: { Accept: 'application/*+json' },
  });
  if (response.status === 404 || response.status === 401) {
    throw new CliError(EXIT.refused, `tenant "${tenant}" is unknown to ${new URL(apiUrl).origin}.`);
  }
  if (response.status !== 200) {
    throw new CliError(
      response.status >= 500 ? EXIT.unavailable : EXIT.error,
      `realm lookup: HTTP ${response.status}.`,
    );
  }
  const realm = str(response.json, 'realm');
  if (!realm) throw new CliError(EXIT.error, 'realm lookup: no realm in the answer.');
  return checkKeycloakRealm(realm, 'realm lookup');
}

export type Provider = {
  issuer: string;
  deviceEndpoint: string;
  tokenEndpoint: string;
  revocationEndpoint?: string;
};

/** Découverte OIDC du realm ; l'émetteur doit être EXACTEMENT `<base>/realms/<realm>`, et ses points dessous. */
export async function discover(ctx: Context, oidcBaseUrl: string, realm: string): Promise<Provider> {
  const base = checkUrl(oidcBaseUrl, '--oidc-url', ctx).toString().replace(/\/+$/, '');
  const expected = `${base}/realms/${encodeURIComponent(checkKeycloakRealm(realm, '--realm'))}`;
  const response = await http(ctx, `${expected}/.well-known/openid-configuration`, {
    headers: { Accept: 'application/json' },
  });
  if (response.status === 404) {
    throw new CliError(
      EXIT.refused,
      `realm "${realm}" is unknown to ${clean(base)}.`,
      'Check --oidc-url and --realm.',
    );
  }
  if (response.status !== 200) {
    throw new CliError(EXIT.unavailable, `OIDC discovery: HTTP ${response.status}.`);
  }
  const issuer = str(response.json, 'issuer');
  if (issuer !== expected) {
    throw new CliError(
      EXIT.error,
      `OIDC discovery: issuer ${clean(issuer ?? '(none)')} is not ${expected}: refused.`,
    );
  }
  const endpoint = (key: string) => {
    const value = str(response.json, key);
    if (!value) return undefined;
    // Comparé APRÈS normalisation : `…/realms/x/../../y` ou `%2e%2e` ne sortent pas de l'émetteur.
    let href: string;
    try {
      href = new URL(value).href;
    } catch {
      href = '';
    }
    if (!href.startsWith(`${expected}/`) || /%2e/i.test(value)) {
      throw new CliError(EXIT.error, `OIDC discovery: ${key} is outside the issuer: refused.`);
    }
    return href;
  };
  const deviceEndpoint = endpoint('device_authorization_endpoint');
  const tokenEndpoint = endpoint('token_endpoint');
  if (!deviceEndpoint || !tokenEndpoint) {
    throw new CliError(EXIT.error, 'the identity provider does not offer the device flow.');
  }
  const provider: Provider = { issuer, deviceEndpoint, tokenEndpoint };
  const revocation = endpoint('revocation_endpoint');
  if (revocation) provider.revocationEndpoint = revocation;
  return provider;
}

export type Tokens = {
  accessToken: string;
  accessExpiresAt: number;
  refreshToken?: string;
  refreshExpiresAt?: number;
};

function tokensFrom(json: unknown, now: number): Tokens {
  const accessToken = str(json, 'access_token');
  if (!accessToken) throw new CliError(EXIT.error, 'token endpoint: no access_token in the answer.');
  const tokens: Tokens = { accessToken, accessExpiresAt: now + (num(json, 'expires_in') ?? 60) * 1000 };
  const refresh = str(json, 'refresh_token');
  if (refresh) {
    tokens.refreshToken = refresh;
    const lifetime = num(json, 'refresh_expires_in');
    // Keycloak écrit 0 pour un jeton hors ligne : pas d'échéance connue.
    if (lifetime) tokens.refreshExpiresAt = now + lifetime * 1000;
  }
  return tokens;
}

/** Les revendications d'un JWT, SANS vérification : affichage et contrôle de cohérence seulement. */
export function claims(jwt: string): Record<string, unknown> {
  const part = jwt.split('.')[1];
  if (!part) return {};
  try {
    const value: unknown = JSON.parse(Buffer.from(part, 'base64url').toString('utf8'));
    return typeof value === 'object' && value !== null ? (value as Record<string, unknown>) : {};
  } catch {
    return {};
  }
}

/**
 * Device flow (RFC 8628) sur le client public `graal-cli` : code d'appareil, l'utilisateur se connecte
 * et CONSENT dans son navigateur, la CLI échange le code. Scope `openid` seul : pas de `offline_access`,
 * le jeton de rafraîchissement meurt avec la session Keycloak (30 min d'inactivité, 8 h au plus).
 */
export async function deviceLogin(
  ctx: Context,
  provider: Provider,
  clientId: string,
  options: { browser: boolean },
): Promise<Tokens> {
  const start = await http(ctx, provider.deviceEndpoint, {
    method: 'POST',
    headers: FORM,
    body: new URLSearchParams({ client_id: clientId, scope: 'openid' }).toString(),
  });
  if (start.status !== 200) {
    const code = clean(str(start.json, 'error') ?? '') || undefined;
    throw new CliError(
      start.status >= 500 ? EXIT.unavailable : EXIT.refused,
      `device authorization refused (HTTP ${start.status}${code ? `, ${code}` : ''}).`,
      code === 'unauthorized_client' || code === 'invalid_client'
        ? `The client ${clientId} is missing or not allowed the device flow in this realm.`
        : undefined,
    );
  }
  const deviceCode = str(start.json, 'device_code');
  const userCode = str(start.json, 'user_code');
  const rawVerification = str(start.json, 'verification_uri');
  if (!deviceCode || !userCode || !rawVerification) {
    throw new CliError(EXIT.error, 'device authorization: incomplete answer.');
  }
  if (!USER_CODE.test(userCode))
    throw new CliError(EXIT.error, 'device authorization: unexpected user code.');
  const origin = new URL(provider.issuer).origin;
  // Affichées et ouvertes sous leur forme NORMALISÉE (`href`) : jamais la chaîne brute du serveur.
  const normalised = (url: string | undefined) => {
    if (!url) return undefined;
    try {
      const parsed = new URL(url);
      return parsed.origin === origin ? parsed.href : null;
    } catch {
      return null;
    }
  };
  const verification = normalised(rawVerification);
  const complete = normalised(str(start.json, 'verification_uri_complete'));
  if (!verification || complete === null) {
    throw new CliError(
      EXIT.error,
      'device authorization: verification address outside the identity provider.',
    );
  }
  ctx.err(`To sign in, open ${verification}\nand enter the code: ${userCode}\n`);
  if (complete) ctx.err(`(or open directly: ${complete})\n`);
  ctx.err('Check that the code shown by the identity provider is this one before you approve.\n');
  const link = complete ?? verification;
  if (options.browser && (await ctx.openBrowser(link))) ctx.err('(a browser window was opened)\n');
  ctx.err('Waiting for the approval…\n');

  let interval = Math.max(num(start.json, 'interval') ?? 5, 1) * 1000;
  const deadline = ctx.now() + (num(start.json, 'expires_in') ?? 300) * 1000;
  while (ctx.now() < deadline) {
    await ctx.sleep(interval);
    const response = await http(ctx, provider.tokenEndpoint, {
      method: 'POST',
      headers: FORM,
      body: new URLSearchParams({
        grant_type: DEVICE_GRANT,
        client_id: clientId,
        device_code: deviceCode,
      }).toString(),
    });
    if (response.status === 200) return tokensFrom(response.json, ctx.now());
    const error = clean(str(response.json, 'error') ?? '') || undefined;
    if (error === 'authorization_pending') continue;
    if (error === 'slow_down') {
      interval += 5000;
      continue;
    }
    if (error === 'access_denied') throw new CliError(EXIT.refused, 'sign-in refused in the browser.');
    if (error === 'expired_token') break;
    throw new CliError(
      response.status >= 500 ? EXIT.unavailable : EXIT.refused,
      `token exchange refused (HTTP ${response.status}${error ? `, ${error}` : ''}).`,
    );
  }
  throw new CliError(EXIT.login, 'the code expired before it was approved.', 'Run `graal login` again.');
}

/** Un jeton d'accès valable au moins 30 s, renouvelé par le jeton de rafraîchissement si besoin. */
export async function freshSession(
  ctx: Context,
  session: Session,
): Promise<{ session: Session; changed: boolean }> {
  if (session.accessExpiresAt - 30_000 > ctx.now()) return { session, changed: false };
  if (
    !session.refreshToken ||
    (session.refreshExpiresAt !== undefined && session.refreshExpiresAt <= ctx.now())
  ) {
    throw new CliError(EXIT.login, 'the graal session expired.', 'Run `graal login`.');
  }
  const response = await http(ctx, session.tokenEndpoint, {
    method: 'POST',
    headers: FORM,
    body: new URLSearchParams({
      grant_type: 'refresh_token',
      client_id: session.clientId,
      refresh_token: session.refreshToken,
    }).toString(),
  });
  if (response.status !== 200) {
    if (response.status >= 500)
      throw new CliError(EXIT.unavailable, `token refresh: HTTP ${response.status}.`);
    throw new CliError(EXIT.login, 'the graal session expired or was revoked.', 'Run `graal login`.');
  }
  const tokens = tokensFrom(response.json, ctx.now());
  const next: Session = {
    ...session,
    accessToken: tokens.accessToken,
    accessExpiresAt: tokens.accessExpiresAt,
  };
  // Keycloak fait tourner le jeton de rafraîchissement : le nouveau remplace l'ancien.
  if (tokens.refreshToken) next.refreshToken = tokens.refreshToken;
  if (tokens.refreshExpiresAt) next.refreshExpiresAt = tokens.refreshExpiresAt;
  return { session: next, changed: true };
}

/** Révoque le jeton de rafraîchissement (RFC 7009) ; rend faux si le fournisseur n'a pas pu le faire. */
export async function revoke(ctx: Context, session: Session): Promise<boolean> {
  if (!session.refreshToken || !session.revocationEndpoint) return false;
  try {
    const response = await http(ctx, session.revocationEndpoint, {
      method: 'POST',
      headers: FORM,
      body: new URLSearchParams({
        client_id: session.clientId,
        token: session.refreshToken,
        token_type_hint: 'refresh_token',
      }).toString(),
      timeoutMs: 10_000,
    });
    return response.status === 200;
  } catch {
    return false;
  }
}
