// SPDX-License-Identifier: Apache-2.0
/**
 * RFC 8414 metadata of a realm, as Keycloak publishes them, read through the INTERNAL path
 * (`GRAAL_KEYCLOAK_INTERNAL_URL`, the Keycloak Service: the pod has no outbound access to the public
 * IP). The `issuer` in them is Keycloak's (`KC_HOSTNAME`), it is what the client compares with the `iss` of
 * the authorization response (RFC 9207): we NEVER rewrite it.
 *
 * 60 s cache; an outage or an unexpected response is `KeycloakUnavailable` (503), never cached.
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

  /** The realm's document, or `undefined` if Keycloak does not know this realm (404). */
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
      this.log(`Keycloak metadata: unreachable (${realm})`);
      throw new KeycloakUnavailable('Keycloak unreachable');
    }
    if (response.status === 404) return undefined;
    if (response.status !== 200) {
      this.log(`Keycloak metadata: response ${response.status} (${realm})`);
      throw new KeycloakUnavailable(`Keycloak answered ${response.status}`);
    }
    let doc: unknown;
    try {
      doc = await response.json();
    } catch {
      throw new KeycloakUnavailable('unreadable Keycloak response');
    }
    if (
      typeof doc !== 'object' ||
      doc === null ||
      Array.isArray(doc) ||
      typeof (doc as { issuer?: unknown }).issuer !== 'string'
    ) {
      throw new KeycloakUnavailable('unexpected Keycloak response');
    }
    if (this.cache.size >= MAX_ENTRIES) this.cache.delete(this.cache.keys().next().value as string);
    this.cache.set(realm, { doc: doc as Record<string, unknown>, until: this.now() + KC_META_TTL_MS });
    return doc as Record<string, unknown>;
  }
}
