// SPDX-License-Identifier: Apache-2.0
import type { ServerConfig, TenantConfig } from '../config.ts';

/**
 * Jetons d'agent : `client_credentials` sur l'Application graal du tenant.
 *
 * L'Application graal est le schéma `Application` du contrat (`remote_application_id` /
 * `remote_application_secret`) ; côté Keycloak c'est un client confidentiel du **realm du tenant**
 * (un realm par tenant, cf. `dev/keycloak/README.md` §1 et §5).
 *
 * Deux gardes tiennent la frontière de tenant :
 * 1. un cache de jeton **par tenant** — aucune structure partagée entre tenants ;
 * 2. une vérification de l'`iss` du jeton reçu : il doit désigner le realm du tenant, sinon le
 *    jeton est rejeté et rien n'est envoyé à l'API. C'est une ceinture en plus de la bretelle
 *    (le contrôle qui fait foi reste celui du backend).
 */

export class AuthError extends Error {
  readonly tenant: string;
  readonly status: number | undefined;
  readonly detail: string | undefined;
  constructor(tenant: string, message: string, status?: number, detail?: string) {
    super(message);
    this.name = 'AuthError';
    this.tenant = tenant;
    this.status = status;
    this.detail = detail;
  }
}

type CacheEntry = { token: string; expiresAt: number };

/** Marge de sécurité : un jeton est renouvelé 30 s avant son expiration annoncée. */
const SKEW_MS = 30_000;

export type Fetcher = typeof fetch;

/**
 * Source de jeton. Deux implémentations, et c'est tout le sujet de l'authentification :
 * - `TokenProvider` — le serveur détient les identifiants de l'Application graal (mode du plan) ;
 * - `PresentedToken` — l'appelant présente son propre jeton d'agent (`Authorization: Bearer …`),
 *   ce que propose déjà l'écran « Connecter un agent » de la console. Le serveur ne fait alors
 *   que relayer : il ne détient aucun secret et ne peut rien émettre.
 */
export interface TokenSource {
  accessToken(tenant: TenantConfig): Promise<string>;
  invalidate(tenant: string): void;
  /**
   * Identité sous laquelle la session **écrit** quand le jeton est un jeton machine.
   *
   * C'est le champ `owner` que `graal-api` exige d'un jeton CLIENT à la création d'un job ou
   * d'un run : `JobManager.createJob` / `createRun` répondent 400 `MISSING_OWNER` s'il est vide
   * (mesuré le 2026-09-25 avec `graal-seed`), et l'affectation `job-owner` est posée sur le
   * couple `('client', owner)` — donc `owner` doit être l'`azp` du jeton, l'identifiant sous
   * lequel le RBAC connaît ce client (`backend/SECURITY.md` §1).
   *
   * `undefined` pour un jeton d'utilisateur : le backend prend l'utilisateur lui-même.
   */
  principal(tenant: TenantConfig): Promise<string | undefined>;
}

/** Client OIDC de la console : un jeton dont l'`azp` est celui-ci est un jeton d'UTILISATEUR. */
export const UI_CLIENT_ID = 'graal-ui';

/**
 * Identité d'écriture portée par un jeton présenté, selon la règle exacte du résolveur de
 * `graal-api` (`TenantBasedReactiveAuthenticationManagerResolver`) : `azp == graal-ui` ⇒ USER,
 * sinon CLIENT identifié par son `azp` (à défaut `sub`). Depuis R2.1 (revue du 2026-09-28), la
 * revendication `user` d'une Application ne compte plus : elle n'hérite plus de son créateur.
 */
export function principalOf(token: string, uiClientId: string = UI_CLIENT_ID): string | undefined {
  const payload = token.split('.')[1];
  if (!payload) return undefined;
  let claims: { azp?: unknown; sub?: unknown };
  try {
    claims = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8')) as typeof claims;
  } catch {
    return undefined;
  }
  const azp = typeof claims.azp === 'string' ? claims.azp : undefined;
  // Comparaison exacte, comme graal-api (revue du 2026-09-29) : un clientId Keycloak est sensible à la casse.
  if (azp !== undefined && azp === uiClientId) return undefined;
  return azp ?? (typeof claims.sub === 'string' ? claims.sub : undefined);
}

export class TokenProvider implements TokenSource {
  readonly #config: ServerConfig;
  readonly #fetch: Fetcher;
  readonly #cache = new Map<string, CacheEntry>();
  readonly #inflight = new Map<string, Promise<string>>();

  constructor(config: ServerConfig, fetcher: Fetcher = fetch) {
    this.#config = config;
    this.#fetch = fetcher;
  }

  tokenEndpoint(tenant: TenantConfig): string {
    return `${this.#config.keycloakUrl}/realms/${encodeURIComponent(tenant.realm)}/protocol/openid-connect/token`;
  }

  /** Vide le cache : utilisé par les tests et par un jeton refusé en 401 (pas en 403 : voir `api/client.ts`). */
  invalidate(tenant: string): void {
    this.#cache.delete(tenant);
  }

  /**
   * Même règle que pour un jeton présenté, appliquée au jeton que le serveur vient d'obtenir.
   * Depuis R2.1 (revue du 2026-09-28), une Application graal est un jeton CLIENT même si son
   * client Keycloak porte encore la revendication `user` : elle écrit sous son `azp`, comme
   * `graal-seed` ou un client créé à la main.
   */
  async principal(tenant: TenantConfig): Promise<string | undefined> {
    return principalOf(await this.accessToken(tenant));
  }

  async accessToken(tenant: TenantConfig): Promise<string> {
    const cached = this.#cache.get(tenant.tenant);
    if (cached && cached.expiresAt > Date.now()) return cached.token;

    const pending = this.#inflight.get(tenant.tenant);
    if (pending) return pending;

    const request = this.#request(tenant).finally(() => this.#inflight.delete(tenant.tenant));
    this.#inflight.set(tenant.tenant, request);
    return request;
  }

  async #request(tenant: TenantConfig): Promise<string> {
    if (!tenant.clientSecret) {
      throw new AuthError(
        tenant.tenant,
        `Aucun secret d'Application graal configuré pour « ${tenant.tenant} » : ce serveur ne peut pas émettre de jeton. ` +
          "L'appelant doit présenter le sien (en-tête Authorization: Bearer …).",
      );
    }
    const body = new URLSearchParams({
      grant_type: 'client_credentials',
      client_id: tenant.clientId,
      client_secret: tenant.clientSecret,
    });

    let response: Response;
    try {
      response = await this.#fetch(this.tokenEndpoint(tenant), {
        method: 'POST',
        headers: { 'Content-Type': 'application/x-www-form-urlencoded', Accept: 'application/json' },
        body,
      });
    } catch (cause) {
      throw new AuthError(
        tenant.tenant,
        `Keycloak injoignable sur ${this.#config.keycloakUrl} (realm ${tenant.realm}).`,
        undefined,
        cause instanceof Error ? cause.message : String(cause),
      );
    }

    const text = await response.text();
    if (!response.ok) {
      // Le corps d'erreur Keycloak ne contient pas le secret : on peut le remonter tel quel.
      throw new AuthError(
        tenant.tenant,
        `L'Application graal du tenant « ${tenant.tenant} » n'a pas obtenu de jeton (HTTP ${response.status}).`,
        response.status,
        text.slice(0, 500),
      );
    }

    let payload: { access_token?: unknown; expires_in?: unknown };
    try {
      payload = JSON.parse(text) as typeof payload;
    } catch {
      throw new AuthError(tenant.tenant, 'Réponse du point de jeton illisible (JSON attendu).');
    }

    const token = payload.access_token;
    if (typeof token !== 'string' || token.length === 0) {
      throw new AuthError(tenant.tenant, 'Réponse du point de jeton sans `access_token`.');
    }

    assertIssuedForRealm(token, tenant, this.#config.keycloakUrl);

    const expiresIn = typeof payload.expires_in === 'number' ? payload.expires_in : 60;
    this.#cache.set(tenant.tenant, {
      token,
      expiresAt: Date.now() + Math.max(0, expiresIn * 1000 - SKEW_MS),
    });
    return token;
  }
}

/**
 * Le jeton doit avoir été émis par le realm du tenant : `iss = <origine>/realms/<realm>`
 * (`dev/keycloak/README.md` §6). Un jeton d'un autre realm est refusé ici, avant tout appel API.
 *
 * La signature n'est **pas** vérifiée : ce n'est pas le rôle du client, c'est celui de `graal-api`.
 * On ne lit que la revendication `iss`, pour empêcher une erreur de configuration de faire sortir
 * un agent de son tenant.
 */
export function assertIssuedForRealm(token: string, tenant: TenantConfig, keycloakUrl: string): void {
  const parts = token.split('.');
  if (parts.length !== 3 || !parts[1]) {
    throw new AuthError(tenant.tenant, "Le jeton reçu n'est pas un JWT (3 segments attendus).");
  }
  let claims: { iss?: unknown };
  try {
    claims = JSON.parse(Buffer.from(parts[1], 'base64url').toString('utf8')) as { iss?: unknown };
  } catch {
    throw new AuthError(tenant.tenant, 'Charge utile du jeton illisible.');
  }
  const expected = `${keycloakUrl.replace(/\/+$/, '')}/realms/${tenant.realm}`;
  if (claims.iss !== expected) {
    throw new AuthError(
      tenant.tenant,
      `Jeton refusé : il a été émis par « ${String(claims.iss)} » et non par le realm du tenant (« ${expected} »). ` +
        "Un jeton d'agent ne doit jamais sortir de son tenant.",
    );
  }
}

/**
 * Jeton fourni par l'appelant. Le realm du jeton est vérifié contre celui du tenant de la session :
 * un jeton d'un autre realm ne peut donc pas servir à lire le tenant d'à côté.
 */
export class PresentedToken implements TokenSource {
  readonly #token: string;
  readonly #keycloakUrl: string;

  constructor(token: string, keycloakUrl: string) {
    this.#token = token;
    this.#keycloakUrl = keycloakUrl;
  }

  invalidate(): void {
    // Rien à invalider : le jeton appartient à l'appelant, le serveur n'en garde pas de copie.
  }

  accessToken(tenant: TenantConfig): Promise<string> {
    assertIssuedForRealm(this.#token, tenant, this.#keycloakUrl);
    return Promise.resolve(this.#token);
  }

  /** Jeton d'utilisateur (console) ⇒ `undefined` ; jeton machine ⇒ son `azp`. */
  principal(): Promise<string | undefined> {
    return Promise.resolve(principalOf(this.#token));
  }
}

/** Realm porté par un jeton, sans vérifier sa signature (le backend s'en charge). */
export function realmOf(token: string, keycloakUrl: string): string | undefined {
  const payload = token.split('.')[1];
  if (!payload) return undefined;
  try {
    const claims = JSON.parse(Buffer.from(payload, 'base64url').toString('utf8')) as { iss?: unknown };
    const prefix = `${keycloakUrl.replace(/\/+$/, '')}/realms/`;
    if (typeof claims.iss !== 'string' || !claims.iss.startsWith(prefix)) return undefined;
    return claims.iss.slice(prefix.length);
  } catch {
    return undefined;
  }
}
