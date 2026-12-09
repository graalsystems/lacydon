// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { DEFAULT_TRACE_SAMPLE_RATIO } from './telemetry.ts';

/**
 * Configuration du serveur MCP graal.
 *
 * Règle non négociable : **le tenant n'est jamais un argument d'outil**. Il est porté par les
 * identifiants d'une *Application graal* (client credentials Keycloak, un couple par tenant) et
 * figé pour toute la session. Un agent ne peut donc pas sortir de son tenant en changeant un
 * paramètre d'appel — il faudrait qu'il possède le secret d'une autre Application.
 *
 * Aucun secret n'est journalisé : `redact()` est la seule forme imprimable d'une config.
 */

/** Port par défaut du transport HTTP. 5173 (console) et 4321 (site) sont déjà pris sur le poste. */
export const DEFAULT_HTTP_PORT = 7332;

/** Base de `graal-api`, préfixe `/api/v1` compris (voir `loadConfig`). */
export const DEFAULT_API_URL = 'http://localhost:8080/api/v1';

/**
 * Taille maximale d'un corps de requête sur `POST /mcp` : 1 Mio. Au-delà, 413. Un appel d'outil
 * légitime pèse quelques Kio ; le plus gros, `upload_code`, porte du code en base64 — un fichier
 * plus lourd qu'un Mio n'a rien à faire dans un message JSON-RPC (le SDK en accepterait 4).
 */
export const DEFAULT_MAX_BODY_BYTES = 1_048_576;

/** Noms sous lesquels la boucle locale se présente dans un en-tête `Host`. */
export const LOOPBACK_HOSTNAMES = ['localhost', '127.0.0.1', '[::1]'] as const;

/** Adresses d'écoute « toutes interfaces » : elles ne disent pas sous quel nom on nous joint. */
const WILDCARD_HOSTS = new Set(['0.0.0.0', '::', '[::]']);

/**
 * Nom d'hôte d'une valeur d'en-tête `Host` ou d'une entrée de `GRAAL_MCP_ALLOWED_HOSTS`, sans le
 * port et en minuscules (`[::1]` garde ses crochets, comme dans une URL). `undefined` si la valeur
 * n'est pas un hôte (un chemin, une URL complète…). Même lecture que le middleware
 * `hostHeaderValidation` du SDK MCP : le port ne compte pas, c'est le NOM que le DNS rebinding
 * falsifie.
 */
export function hostnameOf(value: string): string | undefined {
  const trimmed = value.trim();
  if (!trimmed || /[/?#@\s]/.test(trimmed)) return undefined;
  try {
    return new URL(`http://${trimmed}`).hostname.toLowerCase() || undefined;
  } catch {
    return undefined;
  }
}

/**
 * Origine canonique (`schéma://hôte[:port]`) d'une entrée de `GRAAL_MCP_ALLOWED_ORIGINS` ou d'un
 * en-tête `Origin`. `undefined` pour `null` (document opaque : fichier local, iframe sandboxée)
 * et pour tout ce qui n'est pas une origine http(s).
 */
export function originOf(value: string): string | undefined {
  try {
    const url = new URL(value.trim());
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return undefined;
    // `URL.origin` supprime le port par défaut et met l'hôte en minuscules : deux écritures d'une
    // même origine se comparent donc à l'identique.
    return url.origin;
  } catch {
    return undefined;
  }
}

/**
 * Hôtes admis par défaut, déduits de l'adresse d'écoute : la boucle locale, plus l'adresse
 * d'écoute elle-même si c'en est une précise. Une adresse « toutes interfaces » (`0.0.0.0`, `::`)
 * n'en ajoute aucune : le nom public (`mcp.<domaine>`) doit alors être déclaré, et `startHttp`
 * refuse de démarrer sans lui.
 */
export function defaultAllowedHosts(httpHost: string): string[] {
  const hosts: string[] = [...LOOPBACK_HOSTNAMES];
  if (WILDCARD_HOSTS.has(httpHost)) return hosts;
  // Une adresse IPv6 nue (`::1`, `fd00::5`) s'écrit entre crochets dans un en-tête `Host`.
  const own = hostnameOf(httpHost.includes(':') && !httpHost.startsWith('[') ? `[${httpHost}]` : httpHost);
  if (own && !hosts.includes(own)) hosts.push(own);
  return hosts;
}

/** L'adresse d'écoute couvre-t-elle toutes les interfaces ? */
export function isWildcardHost(httpHost: string): boolean {
  return WILDCARD_HOSTS.has(httpHost);
}

/** `GRAAL_MCP_NOTIFY_TO` : identifiants séparés par des virgules. */
const splitList = (value: string | undefined): string[] | undefined => {
  const items = (value ?? '')
    .split(',')
    .map((item) => item.trim())
    .filter(Boolean);
  return items.length ? items : undefined;
};

export const tenantConfigSchema = z.object({
  /** Identifiant du tenant : c'est la valeur de l'en-tête `X-Tenant` de toutes les requêtes. */
  tenant: z.string().min(1),
  /** Realm Keycloak du tenant (un realm par tenant, cf. dev/keycloak/README.md §1). */
  realm: z.string().min(1),
  /** `remote_application_id` de l'Application graal (schéma `Application` du contrat). */
  clientId: z.string().min(1),
  /**
   * `remote_application_secret` de l'Application graal. Jamais journalisé, jamais rendu.
   * Facultatif : en mode « jeton présenté » (`GRAAL_MCP_REQUIRE_BEARER=1`) le serveur ne détient
   * aucun secret et se contente de relayer le jeton de l'appelant.
   */
  clientSecret: z.string().min(1).optional(),
  /**
   * Projet unique auquel l'agent est limité (démo : `previsions`).
   * Garde-fou **côté client**, en plus du RBAC du backend — jamais à sa place.
   */
  projectId: z.string().min(1).optional(),
  /**
   * Identité (schéma `Identity` du contrat) posée par défaut sur les jobs que `create_job` crée.
   * Mesuré le 2026-09-25 contre `graal-api` : `job.identity_id` est `NOT NULL` en base et le
   * backend répond **500** quand le champ manque (`R2dbcJobRepositoryAdapterImpl.createJob`,
   * « Value for parameter identity_id must not be null »). Vide : la première identité du tenant
   * (`GET /identities`), et une erreur lisible s'il n'y en a aucune.
   */
  identityId: z.string().min(1).optional(),
  /**
   * Type d'instance par défaut des jobs créés. Mesuré : sans `options.instance_type`, `graal-api`
   * répond 400 `MISSING_PARAMETER` « Parameter instanceType is mandatory ». Vide : le plus petit
   * de `GET /instance-types`.
   */
  instanceType: z.string().min(1).optional(),
  /**
   * Infrastructure sur laquelle les runs sont lancés et planifiés. Mesuré le 2026-09-25 : sans
   * elle, `POST /jobs/{id}/runs` répond **500** (« Need at least an infrastructure or a device »,
   * `JobManager.createRun`). Vide : la première de `GET /infrastructures` (le chantier 12 en a
   * livré une **globale**, `tenant_id` vide, visible par tous les locataires).
   */
  infrastructureId: z.string().min(1).optional(),
  /**
   * Identifiants d'utilisateur qui reçoivent les notifications « Agent », en plus du propriétaire
   * du projet touché. Mesuré : `POST /notifications` range chaque notification sous son champ `to`,
   * qui est l'identifiant **interne** d'un utilisateur, et `GET /notifications` ne rend que celles
   * de l'utilisateur connecté (`NotificationManager`, `NotificationHandler`). Un `to` qui ne
   * désigne personne est une lettre morte : personne ne verra le badge.
   */
  notifyTo: z.array(z.string().min(1)).optional(),
});

export type TenantConfig = z.infer<typeof tenantConfigSchema>;

export type ServerConfig = {
  apiBaseUrl: string;
  keycloakUrl: string;
  /** Keycloak par le Service interne (métadonnées RFC 8414 du connecteur) ; défaut : `keycloakUrl`. */
  keycloakInternalUrl: string;
  tenants: ReadonlyMap<string, TenantConfig>;
  defaultTenant: string | undefined;
  /** Pousser une notification dans la console à chaque action d'écriture (P9 : la démo en dépend). */
  notify: boolean;
  /**
   * Exiger que l'appelant présente son propre jeton (`Authorization: Bearer …`).
   *
   * À `false`, le serveur utilise les identifiants de l'Application graal qu'il détient : tout
   * ce qui atteint le port obtient les droits de l'agent. C'est acceptable sur la boucle locale
   * (stdio, ou HTTP sur 127.0.0.1), **jamais** sur une adresse exposée — d'où la garde de
   * `startHttp`, qui refuse d'écouter hors loopback sans ce réglage.
   */
  requireBearer: boolean;
  httpHost: string;
  httpPort: number;
  /**
   * Noms d'hôte (sans port) acceptés dans l'en-tête `Host` de `POST /mcp` — la garde contre le
   * DNS rebinding. Une page hostile qui fait résoudre `attaquant.example` vers 127.0.0.1 atteint
   * bien le port, mais son navigateur envoie `Host: attaquant.example` : refusé en 403.
   * `GRAAL_MCP_ALLOWED_HOSTS` (liste séparée par des virgules), sinon `defaultAllowedHosts`.
   * `allowedHostsDeclared` dit si la liste vient de l'environnement ou des défauts.
   */
  allowedHosts: string[];
  allowedHostsDeclared: boolean;
  /**
   * Origines (`https://console.exemple.fr`) admises dans l'en-tête `Origin`. Vide par défaut :
   * aucun navigateur n'a à parler à ce serveur. Les clients MCP (Claude Code, Claude Desktop, le
   * SDK) n'envoient pas d'`Origin` et ne sont donc pas concernés ; une requête qui en porte un
   * vient d'une page web, et la spécification MCP impose de la vérifier.
   */
  allowedOrigins: string[];
  /** Taille maximale d'un corps de requête, en octets (`GRAAL_MCP_MAX_BODY_BYTES`) ; au-delà, 413. */
  maxBodyBytes: number;
  /**
   * Enregistrer les outils destructifs (arrêt d'un run, suppression d'un espace de travail ou de
   * fichiers) — `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`, et rien d'autre. Faux par défaut : un agent ne
   * détruit rien tant que l'exploitant ne l'a pas décidé (ADR 0022).
   */
  allowDestructive: boolean;
  /**
   * Port du listener des métriques Prometheus (`GRAAL_MCP_METRICS_PORT`) ; `undefined` (variable
   * vide ou absente) = aucun listener. JAMAIS le port principal : l'ingress y route `/` en entier.
   */
  metricsPort: number | undefined;
  /** Part des appels d'outils dont le `traceparent` est marqué échantillonné (`GRAAL_MCP_TRACE_SAMPLE_RATIO`). */
  traceSampleRatio: number;
  /**
   * OAuth pour les connecteurs (claude.ai) — `GRAAL_MCP_PUBLIC_URL`. `undefined` = désactivé : aucune
   * route `/t/<tenant>/…` ni `/.well-known/…`, le serveur ne parle que le jeton en en-tête. Voir
   * `transport/oauth.ts`.
   */
  oauth: OAuthConfig | undefined;
};

export type OAuthConfig = {
  /** Origine publique du serveur (`https://mcp.dev.graal.systems`), sans chemin ni `/` final. */
  publicUrl: string;
  /** Client PUBLIC existant de chaque realm de tenant que l'« inscription » rend (jamais créé ici). */
  clientId: string;
  /** Redirect URIs exactes admises en plus des défauts (`GRAAL_MCP_OAUTH_REDIRECT_URIS`). */
  extraRedirectUris: string[];
};

export class ConfigError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'ConfigError';
  }
}

export class UnknownTenantError extends Error {
  readonly tenant: string;
  readonly known: string[];
  constructor(tenant: string, known: string[]) {
    super(
      `Tenant « ${tenant} » inconnu de ce serveur MCP. Tenants configurés : ${
        known.length ? known.join(', ') : '(aucun)'
      }.`,
    );
    this.name = 'UnknownTenantError';
    this.tenant = tenant;
    this.known = known;
  }
}

const trimSlash = (url: string) => url.replace(/\/+$/, '');

/**
 * Lit la configuration depuis l'environnement.
 *
 * Deux formes, exclusives :
 * - multi-tenant : `GRAAL_MCP_TENANTS` = tableau JSON de `TenantConfig` ;
 * - mono-tenant : `GRAAL_MCP_TENANT` / `GRAAL_MCP_REALM` / `GRAAL_MCP_CLIENT_ID` /
 *   `GRAAL_MCP_CLIENT_SECRET` (+ `GRAAL_MCP_PROJECT_ID` facultatif).
 */
export function loadConfig(env: NodeJS.ProcessEnv = process.env): ServerConfig {
  // Le préfixe fait partie de la base : le contrat ne déclare pas de `servers:` et graal-api sert
  // ses routes sous `/api/v1` (mesuré le 2026-09-25 : `GET /projects` → 404, `GET /api/v1/projects`
  // → 200). Sans lui, tous les outils échouent, et le premier symptôme est un « not_found ».
  const apiBaseUrl = trimSlash(env['GRAAL_API_URL'] ?? DEFAULT_API_URL);
  const keycloakUrl = trimSlash(env['GRAAL_KEYCLOAK_URL'] ?? 'http://localhost:8089');
  const keycloakInternalUrl = trimSlash(env['GRAAL_KEYCLOAK_INTERNAL_URL'] || keycloakUrl);

  const tenants = new Map<string, TenantConfig>();
  const raw = env['GRAAL_MCP_TENANTS'];
  if (raw) {
    let parsed: unknown;
    try {
      parsed = JSON.parse(raw);
    } catch {
      throw new ConfigError('GRAAL_MCP_TENANTS doit être un tableau JSON de configurations de tenant.');
    }
    const list = z.array(tenantConfigSchema).safeParse(parsed);
    if (!list.success) {
      throw new ConfigError(
        `GRAAL_MCP_TENANTS invalide : ${list.error.issues.map((i) => i.message).join(' ; ')}`,
      );
    }
    for (const entry of list.data) tenants.set(entry.tenant, entry);
  } else if (env['GRAAL_MCP_TENANT']) {
    const single = tenantConfigSchema.safeParse({
      tenant: env['GRAAL_MCP_TENANT'],
      realm: env['GRAAL_MCP_REALM'] ?? env['GRAAL_MCP_TENANT'],
      clientId: env['GRAAL_MCP_CLIENT_ID'],
      clientSecret: env['GRAAL_MCP_CLIENT_SECRET'],
      ...(env['GRAAL_MCP_PROJECT_ID'] ? { projectId: env['GRAAL_MCP_PROJECT_ID'] } : {}),
      ...(env['GRAAL_MCP_IDENTITY_ID'] ? { identityId: env['GRAAL_MCP_IDENTITY_ID'] } : {}),
      ...(env['GRAAL_MCP_INSTANCE_TYPE'] ? { instanceType: env['GRAAL_MCP_INSTANCE_TYPE'] } : {}),
      ...(env['GRAAL_MCP_INFRASTRUCTURE_ID'] ? { infrastructureId: env['GRAAL_MCP_INFRASTRUCTURE_ID'] } : {}),
      ...(splitList(env['GRAAL_MCP_NOTIFY_TO']) ? { notifyTo: splitList(env['GRAAL_MCP_NOTIFY_TO']) } : {}),
    });
    if (!single.success) {
      throw new ConfigError(
        'Configuration mono-tenant incomplète : GRAAL_MCP_TENANT et GRAAL_MCP_CLIENT_ID sont requis (GRAAL_MCP_CLIENT_SECRET aussi, hors mode jeton présenté).',
      );
    }
    tenants.set(single.data.tenant, single.data);
  }

  if (tenants.size === 0) {
    throw new ConfigError(
      'Aucun tenant configuré : renseigner GRAAL_MCP_TENANTS (JSON) ou GRAAL_MCP_TENANT + GRAAL_MCP_CLIENT_ID + GRAAL_MCP_CLIENT_SECRET.',
    );
  }

  const requested = env['GRAAL_MCP_DEFAULT_TENANT'];
  if (requested && !tenants.has(requested)) {
    throw new UnknownTenantError(requested, [...tenants.keys()]);
  }
  const defaultTenant = requested ?? (tenants.size === 1 ? [...tenants.keys()][0] : undefined);

  // `0` est accepté : il demande au système un port libre (utilisé par les tests).
  const port = Number(env['GRAAL_MCP_PORT'] ?? DEFAULT_HTTP_PORT);
  if (!Number.isInteger(port) || port < 0 || port > 65_535) {
    throw new ConfigError(`GRAAL_MCP_PORT invalide : ${env['GRAAL_MCP_PORT']}`);
  }

  const httpHost = env['GRAAL_MCP_HOST'] ?? '127.0.0.1';

  // Une entrée illisible est une erreur de configuration, jamais un joker silencieux.
  const hostEntries = splitList(env['GRAAL_MCP_ALLOWED_HOSTS']);
  const allowedHosts = (hostEntries ?? defaultAllowedHosts(httpHost)).map((entry) => {
    if (entry === '*') {
      throw new ConfigError(
        'GRAAL_MCP_ALLOWED_HOSTS=* est refusé : la garde contre le DNS rebinding ne se désactive pas. Nommer les hôtes publics (ex. mcp.exemple.fr).',
      );
    }
    const hostname = hostnameOf(entry);
    if (!hostname) throw new ConfigError(`GRAAL_MCP_ALLOWED_HOSTS : « ${entry} » n'est pas un nom d'hôte.`);
    return hostname;
  });

  const allowedOrigins = (splitList(env['GRAAL_MCP_ALLOWED_ORIGINS']) ?? []).map((entry) => {
    const origin = originOf(entry);
    if (!origin) {
      throw new ConfigError(
        `GRAAL_MCP_ALLOWED_ORIGINS : « ${entry} » n'est pas une origine http(s) (forme attendue : https://console.exemple.fr).`,
      );
    }
    return origin;
  });

  const rawLimit = env['GRAAL_MCP_MAX_BODY_BYTES'];
  const maxBodyBytes = rawLimit === undefined || rawLimit === '' ? DEFAULT_MAX_BODY_BYTES : Number(rawLimit);
  if (!Number.isSafeInteger(maxBodyBytes) || maxBodyBytes < 1) {
    throw new ConfigError(
      `GRAAL_MCP_MAX_BODY_BYTES invalide : ${rawLimit} (entier d'octets strictement positif).`,
    );
  }

  // SEC-14 (2026-10-06) : les outils destructifs ne s'ouvrent que sur un serveur NON EXPOSÉ — écoute sur la
  // boucle locale et aucun nom public admis. Le serveur déployé (mcp.<domaine>, écoute 0.0.0.0) ne peut
  // donc jamais les annoncer, même si la variable arrivait dans son environnement.
  const allowDestructive = parseAllowDestructive(env['GRAAL_MCP_ALLOW_DESTRUCTIVE']);
  const loopback = new Set<string>(LOOPBACK_HOSTNAMES);
  const ownHost = hostnameOf(
    httpHost.includes(':') && !httpHost.startsWith('[') ? `[${httpHost}]` : httpHost,
  );
  const exposed =
    isWildcardHost(httpHost) ||
    !ownHost ||
    !loopback.has(ownHost) ||
    allowedHosts.some((host) => !loopback.has(host));
  if (allowDestructive && exposed) {
    throw new ConfigError(
      'GRAAL_MCP_ALLOW_DESTRUCTIVE=1 est refusé sur un serveur exposé (SEC-14) : écoute hors de la boucle locale ou nom public dans GRAAL_MCP_ALLOWED_HOSTS. Les outils destructifs ne s’ouvrent que sur un serveur local.',
    );
  }

  const rawMetricsPort = (env['GRAAL_MCP_METRICS_PORT'] ?? '').trim();
  const metricsPort = rawMetricsPort === '' ? undefined : Number(rawMetricsPort);
  if (
    metricsPort !== undefined &&
    (!Number.isInteger(metricsPort) || metricsPort < 0 || metricsPort > 65_535)
  ) {
    throw new ConfigError(
      `GRAAL_MCP_METRICS_PORT invalide : ${rawMetricsPort} (port TCP, vide = aucun listener).`,
    );
  }
  if (metricsPort !== undefined && metricsPort !== 0 && metricsPort === port) {
    throw new ConfigError(
      `GRAAL_MCP_METRICS_PORT (${metricsPort}) ne peut pas être GRAAL_MCP_PORT : l'ingress route ce port en entier, les métriques y seraient publiques.`,
    );
  }

  const rawRatio = (env['GRAAL_MCP_TRACE_SAMPLE_RATIO'] ?? '').trim();
  const traceSampleRatio = rawRatio === '' ? DEFAULT_TRACE_SAMPLE_RATIO : Number(rawRatio);
  if (!Number.isFinite(traceSampleRatio) || traceSampleRatio < 0 || traceSampleRatio > 1) {
    throw new ConfigError(`GRAAL_MCP_TRACE_SAMPLE_RATIO invalide : ${rawRatio} (nombre entre 0 et 1).`);
  }

  const oauth = loadOAuth(env, allowedHosts);

  return {
    apiBaseUrl,
    keycloakUrl,
    keycloakInternalUrl,
    tenants,
    defaultTenant,
    notify: env['GRAAL_MCP_NOTIFY'] !== '0',
    requireBearer: env['GRAAL_MCP_REQUIRE_BEARER'] === '1',
    httpHost,
    httpPort: port,
    allowedHosts: [...new Set(allowedHosts)],
    allowedHostsDeclared: hostEntries !== undefined,
    allowedOrigins: [...new Set(allowedOrigins)],
    maxBodyBytes,
    allowDestructive,
    metricsPort,
    traceSampleRatio,
    oauth,
  };
}

/**
 * `GRAAL_MCP_PUBLIC_URL` : l'origine sous laquelle les clients joignent ce serveur. Elle sert à écrire les
 * URL des métadonnées OAuth (`resource`, `issuer`, `registration_endpoint`) : on ne la déduit JAMAIS de
 * l'en-tête `Host`, que l'appelant choisit. Son nom d'hôte doit être admis par la garde Host.
 */
function loadOAuth(env: NodeJS.ProcessEnv, allowedHosts: string[]): OAuthConfig | undefined {
  const raw = (env['GRAAL_MCP_PUBLIC_URL'] ?? '').trim();
  if (raw === '') return undefined;
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    throw new ConfigError(
      `GRAAL_MCP_PUBLIC_URL invalide : « ${raw} » (forme attendue : https://mcp.exemple.fr).`,
    );
  }
  const loopback = new Set<string>(LOOPBACK_HOSTNAMES);
  if (url.protocol !== 'https:' && !(url.protocol === 'http:' && loopback.has(url.hostname))) {
    throw new ConfigError(
      'GRAAL_MCP_PUBLIC_URL doit être en https (http n’est admis que sur la boucle locale).',
    );
  }
  if ((url.pathname !== '/' && url.pathname !== '') || url.search || url.hash || url.username) {
    throw new ConfigError('GRAAL_MCP_PUBLIC_URL est une origine : ni chemin, ni requête, ni identifiants.');
  }
  if (!allowedHosts.includes(url.hostname.toLowerCase())) {
    throw new ConfigError(
      `GRAAL_MCP_PUBLIC_URL (${url.hostname}) n’est pas dans GRAAL_MCP_ALLOWED_HOSTS : les clients seraient refusés en 403.`,
    );
  }
  const extraRedirectUris = (splitList(env['GRAAL_MCP_OAUTH_REDIRECT_URIS']) ?? []).map((entry) => {
    let uri: URL;
    try {
      uri = new URL(entry);
    } catch {
      throw new ConfigError(`GRAAL_MCP_OAUTH_REDIRECT_URIS : « ${entry} » n'est pas une URL.`);
    }
    const ok =
      (uri.protocol === 'https:' || (uri.protocol === 'http:' && loopback.has(uri.hostname))) &&
      !uri.hash &&
      !entry.includes('*');
    if (!ok) {
      throw new ConfigError(
        `GRAAL_MCP_OAUTH_REDIRECT_URIS : « ${entry} » refusée (https ou boucle locale, sans fragment ni joker).`,
      );
    }
    return entry;
  });
  return {
    publicUrl: url.origin,
    clientId: (env['GRAAL_MCP_OAUTH_CLIENT_ID'] ?? '').trim() || 'graal-ui',
    extraRedirectUris,
  };
}

/** `1` ou `true` ouvrent ; vide ou `0`/`false` ferment ; toute autre valeur est une erreur, pas un repli. */
function parseAllowDestructive(raw: string | undefined): boolean {
  const value = (raw ?? '').trim().toLowerCase();
  if (value === '' || value === '0' || value === 'false') return false;
  if (value === '1' || value === 'true') return true;
  throw new ConfigError(
    `GRAAL_MCP_ALLOW_DESTRUCTIVE invalide : « ${raw} » (1 pour ouvrir, 0 ou vide pour fermer).`,
  );
}

/** Retrouve le tenant à partir du realm porté par un jeton. Sert au mode « jeton présenté ». */
export function tenantByRealm(config: ServerConfig, realm: string | undefined): TenantConfig {
  const match = realm ? [...config.tenants.values()].find((tenant) => tenant.realm === realm) : undefined;
  if (!match) throw new UnknownTenantError(`realm ${realm ?? '(illisible)'}`, [...config.tenants.keys()]);
  return match;
}

/** Résout le tenant d'une session. Un tenant inconnu est une erreur explicite, jamais un repli. */
export function resolveTenant(config: ServerConfig, requested: string | undefined): TenantConfig {
  const name = requested ?? config.defaultTenant;
  if (!name) {
    throw new UnknownTenantError('(non précisé)', [...config.tenants.keys()]);
  }
  const tenant = config.tenants.get(name);
  if (!tenant) throw new UnknownTenantError(name, [...config.tenants.keys()]);
  return tenant;
}

/** Seule représentation imprimable d'une configuration : les secrets n'en sortent jamais. */
export function redact(config: ServerConfig): Record<string, unknown> {
  return {
    apiBaseUrl: config.apiBaseUrl,
    keycloakUrl: config.keycloakUrl,
    notify: config.notify,
    requireBearer: config.requireBearer,
    httpHost: config.httpHost,
    httpPort: config.httpPort,
    allowedHosts: config.allowedHosts,
    allowedOrigins: config.allowedOrigins,
    maxBodyBytes: config.maxBodyBytes,
    allowDestructive: config.allowDestructive,
    metricsPort: config.metricsPort ?? null,
    traceSampleRatio: config.traceSampleRatio,
    oauth: config.oauth ?? null,
    defaultTenant: config.defaultTenant ?? null,
    tenants: [...config.tenants.values()].map((tenant) => ({
      tenant: tenant.tenant,
      realm: tenant.realm,
      clientId: tenant.clientId,
      clientSecret: tenant.clientSecret ? '***' : null,
      projectId: tenant.projectId ?? null,
      identityId: tenant.identityId ?? null,
      instanceType: tenant.instanceType ?? null,
      infrastructureId: tenant.infrastructureId ?? null,
      notifyTo: tenant.notifyTo ?? [],
    })),
  };
}
