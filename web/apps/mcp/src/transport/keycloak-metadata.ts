// SPDX-License-Identifier: Apache-2.0
/**
 * Métadonnées RFC 8414 d'un realm, telles que Keycloak les publie, lues par le chemin INTERNE
 * (`GRAAL_KEYCLOAK_INTERNAL_URL`, le Service du Keycloak : le pod n'a pas d'accès sortant vers l'IP
 * publique). L'`issuer` y est celui de Keycloak (`KC_HOSTNAME`), c'est ce que le client compare à l'`iss` de
 * la réponse d'autorisation (RFC 9207) : on ne le réécrit JAMAIS.
 *
 * Cache de 60 s ; une panne ou une réponse inattendue est `KeycloakUnavailable` (503), jamais mise en cache.
 */
export const KC_META_TTL_MS = 60_000;
const TIMEOUT_MS = 3_000;
const MAX_ENTRIES = 200;

export class KeycloakUnavailable extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'KeycloakUnavailable';
  }
}

export type KeycloakMetadataDeps = {
  fetch?: typeof fetch;
  now?: () => number;
  log?: (line: string) => void;
};

export class KeycloakMetadata {
  private readonly cache = new Map<string, { doc: Record<string, unknown>; until: number }>();
  private readonly fetchFn: typeof fetch;
  private readonly now: () => number;
  private readonly log: (line: string) => void;

  constructor(
    private readonly internalUrl: string,
    deps: KeycloakMetadataDeps = {},
  ) {
    this.fetchFn = deps.fetch ?? fetch;
    this.now = deps.now ?? Date.now;
    this.log = deps.log ?? (() => {});
  }

  /** Le document du realm, ou `undefined` si Keycloak ne connaît pas ce realm (404). */
  async get(realm: string): Promise<Record<string, unknown> | undefined> {
    const cached = this.cache.get(realm);
    if (cached && cached.until > this.now()) return cached.doc;

    const url = `${this.internalUrl}/.well-known/oauth-authorization-server/realms/${encodeURIComponent(realm)}`;
    let response: Response;
    try {
      response = await this.fetchFn(url, {
        headers: { Accept: 'application/json' },
        signal: AbortSignal.timeout(TIMEOUT_MS),
        redirect: 'error',
      });
    } catch {
      this.log(`métadonnées Keycloak : injoignable (${realm})`);
      throw new KeycloakUnavailable('Keycloak injoignable');
    }
    if (response.status === 404) return undefined;
    if (response.status !== 200) {
      this.log(`métadonnées Keycloak : réponse ${response.status} (${realm})`);
      throw new KeycloakUnavailable(`Keycloak a répondu ${response.status}`);
    }
    let doc: unknown;
    try {
      doc = await response.json();
    } catch {
      throw new KeycloakUnavailable('réponse de Keycloak illisible');
    }
    if (
      typeof doc !== 'object' ||
      doc === null ||
      Array.isArray(doc) ||
      typeof (doc as { issuer?: unknown }).issuer !== 'string'
    ) {
      throw new KeycloakUnavailable('réponse de Keycloak inattendue');
    }
    if (this.cache.size >= MAX_ENTRIES) this.cache.delete(this.cache.keys().next().value as string);
    this.cache.set(realm, { doc: doc as Record<string, unknown>, until: this.now() + KC_META_TTL_MS });
    return doc as Record<string, unknown>;
  }
}
