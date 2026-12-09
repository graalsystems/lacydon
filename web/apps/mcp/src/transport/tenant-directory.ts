// SPDX-License-Identifier: Apache-2.0
import type { TenantConfig } from '../config.ts';

/**
 * Annuaire des tenants des routes `/t/<tenant>/…` : le realm vient de graal-api, par la recherche
 * publique que la console utilise déjà, `GET <api>/tenants/<tenant>?attribute=realm` (200 sans jeton,
 * mesuré le 2026-10-27 en dev et en prod : `{"id":"graal-admin",…,"realm":"admin"}`).
 *
 * `GRAAL_MCP_TENANTS` reste une surcharge facultative, consultée AVANT (elle porte aussi l'identité
 * d'exécution des outils) ; l'annuaire ne sert que ce qu'elle ne dit pas. Il ne rend jamais un
 * secret : un tenant de l'annuaire n'a ni `clientSecret` ni identité, il ne peut servir que le
 * jeton présenté par l'appelant.
 *
 * - nom validé AVANT tout appel : rien d'autre qu'un nom de tenant ne part vers l'API ;
 * - cache positif (5 min) et négatif court (30 s) : un tenant créé apparaît vite, un nom au hasard
 *   ne martèle pas l'API ;
 * - API injoignable ou en erreur : `TenantDirectoryUnavailable` (503), JAMAIS un faux « inconnu » ;
 *   l'échec n'est pas mis en cache ;
 * - aucun jeton n'est lu, envoyé ni journalisé.
 */

/** Même grammaire que graal-api pour un identifiant de tenant (minuscules, chiffres, tirets). */
export const TENANT_ID = /^[a-z0-9][a-z0-9-]{0,62}$/;

export const POSITIVE_TTL_MS = 5 * 60_000;
export const NEGATIVE_TTL_MS = 30_000;
const LOOKUP_TIMEOUT_MS = 3_000;
/** Le cache est borné : un balayage de noms ne le fait pas grossir sans fin. */
const MAX_ENTRIES = 1_000;

export class TenantDirectoryUnavailable extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'TenantDirectoryUnavailable';
  }
}

export type TenantDirectoryDeps = {
  fetch?: typeof fetch;
  now?: () => number;
  log?: (line: string) => void;
};

type Entry = { realm: string | null; until: number };

export class TenantDirectory {
  private readonly cache = new Map<string, Entry>();
  private readonly fetchFn: typeof fetch;
  private readonly now: () => number;
  private readonly log: (line: string) => void;

  constructor(
    private readonly apiBaseUrl: string,
    private readonly clientId: string,
    deps: TenantDirectoryDeps = {},
  ) {
    this.fetchFn = deps.fetch ?? fetch;
    this.now = deps.now ?? Date.now;
    this.log = deps.log ?? (() => {});
  }

  /** Le tenant, ou `undefined` s'il est inconnu (ou si son nom n'est pas un nom de tenant). */
  async find(name: string): Promise<TenantConfig | undefined> {
    if (!TENANT_ID.test(name)) return undefined;
    const realm = await this.realmOf(name);
    return realm ? { tenant: name, realm, clientId: this.clientId } : undefined;
  }

  /**
   * Le tenant d'un REALM, pour les routes d'identité : les realms de tenant se nomment `<tenant>` ou
   * `<tenant>-<uuid>`. On cherche ces candidats et on ne retient que celui dont le realm est exactement
   * celui demandé — jamais une déduction du seul nom.
   */
  async findByRealm(realm: string): Promise<TenantConfig | undefined> {
    const stripped = /^(.+)-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.exec(realm)?.[1];
    for (const name of new Set([realm, ...(stripped ? [stripped] : [])])) {
      const tenant = await this.find(name);
      if (tenant?.realm === realm) return tenant;
    }
    return undefined;
  }

  private async realmOf(name: string): Promise<string | null> {
    const cached = this.cache.get(name);
    if (cached && cached.until > this.now()) return cached.realm;

    const realm = await this.fetchRealm(name);
    if (this.cache.size >= MAX_ENTRIES) this.cache.delete(this.cache.keys().next().value as string);
    this.cache.set(name, { realm, until: this.now() + (realm ? POSITIVE_TTL_MS : NEGATIVE_TTL_MS) });
    return realm;
  }

  private async fetchRealm(name: string): Promise<string | null> {
    const url = `${this.apiBaseUrl}/tenants/${encodeURIComponent(name)}?attribute=realm`;
    let response: Response;
    try {
      response = await this.fetchFn(url, {
        headers: { Accept: 'application/*+json' },
        signal: AbortSignal.timeout(LOOKUP_TIMEOUT_MS),
        redirect: 'error',
      });
    } catch {
      // Ni l'URL ni le message : ils peuvent porter une adresse interne.
      this.log(`annuaire des tenants : graal-api injoignable (${name})`);
      throw new TenantDirectoryUnavailable('graal-api injoignable');
    }
    if (response.status === 404) return null;
    if (response.status !== 200) {
      this.log(`annuaire des tenants : graal-api a répondu ${response.status} (${name})`);
      throw new TenantDirectoryUnavailable(`graal-api a répondu ${response.status}`);
    }
    let body: unknown;
    try {
      body = await response.json();
    } catch {
      throw new TenantDirectoryUnavailable('réponse de graal-api illisible');
    }
    const { id, realm } = (typeof body === 'object' && body !== null ? body : {}) as Record<string, unknown>;
    // Le tenant rendu doit être celui demandé, avec un realm non vide : sinon c'est la réponse qui est
    // fausse (un 200 d'une autre route, une page d'erreur), pas le tenant qui est absent.
    if (id !== name || typeof realm !== 'string' || realm.trim() === '') {
      this.log(`annuaire des tenants : réponse inattendue de graal-api (${name})`);
      throw new TenantDirectoryUnavailable('réponse de graal-api inattendue');
    }
    return realm;
  }
}
