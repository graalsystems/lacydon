// SPDX-License-Identifier: Apache-2.0
import { z } from 'zod';
import { DEFAULT_TRACE_SAMPLE_RATIO } from './telemetry.ts';

/**
 * Configuration of the graal MCP server.
 *
 * Non-negotiable rule: **the tenant is never a tool argument**. It is carried by the
 * credentials of a *graal Application* (Keycloak client credentials, one pair per tenant) and
 * fixed for the whole session. An agent therefore cannot leave its tenant by changing a
 * call parameter — it would have to possess the secret of another Application.
 *
 * No secret is logged: `redact()` is the only printable form of a config.
 */

/** Default port of the HTTP transport. 5173 (console) and 4321 (site) are already taken on the workstation. */
export const DEFAULT_HTTP_PORT = 7332;

/** Base of `graal-api`, `/api/v1` prefix included (see `loadConfig`). */
export const DEFAULT_API_URL = 'http://localhost:8080/api/v1';

/**
 * Maximum size of a request body on `POST /mcp`: 1 MiB. Beyond it, 413. A legitimate tool call
 * weighs a few KiB; the biggest one, `upload_code`, carries code as base64 — a file heavier
 * than one MiB has no business in a JSON-RPC message (the SDK would accept 4).
 */
export const DEFAULT_MAX_BODY_BYTES = 1_048_576;

/** Names under which local loopback shows up in a `Host` header. */
export const LOOPBACK_HOSTNAMES = ['localhost', '127.0.0.1', '[::1]'] as const;

/** "All interfaces" listen addresses: they do not say under which name we are reached. */
const WILDCARD_HOSTS = new Set(['0.0.0.0', '::', '[::]']);

/**
 * Host name of a `Host` header value or of a `GRAAL_MCP_ALLOWED_HOSTS` entry, without the
 * port and in lowercase (`[::1]` keeps its brackets, as in a URL). `undefined` if the value
 * is not a host (a path, a full URL…). Same reading as the MCP SDK's
 * `hostHeaderValidation` middleware: the port does not count, it is the NAME that DNS rebinding
 * forges.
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
 * Canonical origin (`scheme://host[:port]`) of a `GRAAL_MCP_ALLOWED_ORIGINS` entry or of an
 * `Origin` header. `undefined` for `null` (opaque document: local file, sandboxed iframe)
 * and for anything that is not an http(s) origin.
 */
export function originOf(value: string): string | undefined {
  try {
    const url = new URL(value.trim());
    if (url.protocol !== 'http:' && url.protocol !== 'https:') return undefined;
    // `URL.origin` removes the default port and lowercases the host: two spellings of the
    // same origin therefore compare as identical.
    return url.origin;
  } catch {
    return undefined;
  }
}

/**
 * Hosts allowed by default, deduced from the listen address: local loopback, plus the listen
 * address itself if it is a specific one. An "all interfaces" address (`0.0.0.0`, `::`)
 * adds none: the public name (`mcp.<domain>`) must then be declared, and `startHttp`
 * refuses to start without it.
 */
export function defaultAllowedHosts(httpHost: string): string[] {
  const hosts: string[] = [...LOOPBACK_HOSTNAMES];
  if (WILDCARD_HOSTS.has(httpHost)) return hosts;
  // A bare IPv6 address (`::1`, `fd00::5`) is written in brackets in a `Host` header.
  const own = hostnameOf(httpHost.includes(':') && !httpHost.startsWith('[') ? `[${httpHost}]` : httpHost);
  if (own && !hosts.includes(own)) hosts.push(own);
  return hosts;
}

/** Does the listen address cover all interfaces? */
export function isWildcardHost(httpHost: string): boolean {
  return WILDCARD_HOSTS.has(httpHost);
}

/** `GRAAL_MCP_NOTIFY_TO`: comma-separated identifiers. */
const splitList = (value: string | undefined): string[] | undefined => {
  const items = (value ?? '')
    .split(',')
    .map((item) => item.trim())
    .filter(Boolean);
  return items.length ? items : undefined;
};

export const tenantConfigSchema = z.object({
  /** Tenant identifier: it is the value of the `X-Tenant` header of all requests. */
  tenant: z.string().min(1),
  /** Keycloak realm of the tenant (one realm per tenant, see dev/keycloak/README.md §1). */
  realm: z.string().min(1),
  /** `remote_application_id` of the graal Application (`Application` schema of the contract). */
  clientId: z.string().min(1),
  /**
   * `remote_application_secret` of the graal Application. Never logged, never returned.
   * Optional: in "presented token" mode (`GRAAL_MCP_REQUIRE_BEARER=1`) the server holds
   * no secret and only relays the caller's token.
   */
  clientSecret: z.string().min(1).optional(),
  /**
   * Single project the agent is limited to (demo: `previsions`).
   * **Client-side** guardrail, in addition to the backend's RBAC — never in its place.
   */
  projectId: z.string().min(1).optional(),
  /**
   * Identity (`Identity` schema of the contract) set by default on the jobs `create_job` creates.
   * Measured on 2026-09-25 against `graal-api`: `job.identity_id` is `NOT NULL` in the database and the
   * backend answers **500** when the field is missing (`R2dbcJobRepositoryAdapterImpl.createJob`,
   * "Value for parameter identity_id must not be null"). Empty: the first identity of the tenant
   * (`GET /identities`), and a readable error if there is none.
   */
  identityId: z.string().min(1).optional(),
  /**
   * Default instance type of the jobs created. Measured: without `options.instance_type`, `graal-api`
   * answers 400 `MISSING_PARAMETER` "Parameter instanceType is mandatory". Empty: the smallest
   * from `GET /instance-types`.
   */
  instanceType: z.string().min(1).optional(),
  /**
   * Infrastructure on which runs are launched and scheduled. Measured on 2026-09-25: without
   * it, `POST /jobs/{id}/runs` answers **500** ("Need at least an infrastructure or a device",
   * `JobManager.createRun`). Empty: the first from `GET /infrastructures` (workstream 12
   * delivered a **global** one, empty `tenant_id`, visible to all tenants).
   */
  infrastructureId: z.string().min(1).optional(),
  /**
   * User identifiers that receive the "Agent" notifications, in addition to the owner of the
   * project concerned. Measured: `POST /notifications` files each notification under its `to` field,
   * which is the **internal** identifier of a user, and `GET /notifications` returns only those
   * of the signed-in user (`NotificationManager`, `NotificationHandler`). A `to` that designates
   * nobody is a dead letter: nobody will see the badge.
   */
  notifyTo: z.array(z.string().min(1)).optional(),
});

export type TenantConfig = z.infer<typeof tenantConfigSchema>;

export type ServerConfig = {
  apiBaseUrl: string;
  keycloakUrl: string;
  /** Keycloak through the internal Service (RFC 8414 metadata of the connector); default: `keycloakUrl`. */
  keycloakInternalUrl: string;
  tenants: ReadonlyMap<string, TenantConfig>;
  defaultTenant: string | undefined;
  /** Push a notification to the console on each write action (P9: the demo depends on it). */
  notify: boolean;
  /**
   * Require the caller to present its own token (`Authorization: Bearer …`).
   *
   * When `false`, the server uses the graal Application credentials it holds: anything that
   * reaches the port gets the agent's permissions. This is acceptable on local loopback
   * (stdio, or HTTP on 127.0.0.1), **never** on an exposed address — hence the guard in
   * `startHttp`, which refuses to listen outside loopback without this setting.
   */
  requireBearer: boolean;
  httpHost: string;
  httpPort: number;
  /**
   * Host names (without port) accepted in the `Host` header of `POST /mcp` — the guard against
   * DNS rebinding. A hostile page that makes `attacker.example` resolve to 127.0.0.1 does reach
   * the port, but its browser sends `Host: attacker.example`: refused with 403.
   * `GRAAL_MCP_ALLOWED_HOSTS` (comma-separated list), otherwise `defaultAllowedHosts`.
   * `allowedHostsDeclared` says whether the list comes from the environment or from the defaults.
   */
  allowedHosts: string[];
  allowedHostsDeclared: boolean;
  /**
   * Origins (`https://console.example.com`) allowed in the `Origin` header. Empty by default:
   * no browser has to talk to this server. MCP clients (Claude Code, Claude Desktop, the
   * SDK) send no `Origin` and are therefore not concerned; a request that carries one
   * comes from a web page, and the MCP specification requires checking it.
   */
  allowedOrigins: string[];
  /** Maximum size of a request body, in bytes (`GRAAL_MCP_MAX_BODY_BYTES`); beyond it, 413. */
  maxBodyBytes: number;
  /**
   * Register the destructive tools (stopping a run, deleting a workspace or files)
   * — `GRAAL_MCP_ALLOW_DESTRUCTIVE=1`, and nothing else. False by default: an agent
   * destroys nothing until the operator has decided so (ADR 0022).
   */
  allowDestructive: boolean;
  /**
   * Port of the Prometheus metrics listener (`GRAAL_MCP_METRICS_PORT`); `undefined` (empty
   * or absent variable) = no listener. NEVER the main port: the ingress routes the whole of `/` there.
   */
  metricsPort: number | undefined;
  /** Share of tool calls whose `traceparent` is marked as sampled (`GRAAL_MCP_TRACE_SAMPLE_RATIO`). */
  traceSampleRatio: number;
  /**
   * OAuth for the connectors (claude.ai) — `GRAAL_MCP_PUBLIC_URL`. `undefined` = disabled: no
   * `/t/<tenant>/…` or `/.well-known/…` route, the server only speaks the header token. See
   * `transport/oauth.ts`.
   */
  oauth: OAuthConfig | undefined;
};

export type OAuthConfig = {
  /** Public origin of the server (`https://mcp.dev.graal.systems`), without path or trailing `/`. */
  publicUrl: string;
  /** Existing PUBLIC client of each tenant realm that "registration" returns (never created here). */
  clientId: string;
  /** Exact redirect URIs allowed in addition to the defaults (`GRAAL_MCP_OAUTH_REDIRECT_URIS`). */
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
      `Tenant "${tenant}" unknown to this MCP server. Configured tenants: ${
        known.length ? known.join(', ') : '(none)'
      }.`,
    );
    this.name = 'UnknownTenantError';
    this.tenant = tenant;
    this.known = known;
  }
}

const trimSlash = (url: string) => url.replace(/\/+$/, '');

/**
 * Reads the configuration from the environment.
 *
 * Two forms, mutually exclusive:
 * - multi-tenant: `GRAAL_MCP_TENANTS` = JSON array of `TenantConfig`;
 * - single-tenant: `GRAAL_MCP_TENANT` / `GRAAL_MCP_REALM` / `GRAAL_MCP_CLIENT_ID` /
 *   `GRAAL_MCP_CLIENT_SECRET` (+ optional `GRAAL_MCP_PROJECT_ID`).
 */
export function loadConfig(env: NodeJS.ProcessEnv = process.env): ServerConfig {
  // The prefix is part of the base: the contract declares no `servers:` and graal-api serves
  // its routes under `/api/v1` (measured on 2026-09-25: `GET /projects` → 404, `GET /api/v1/projects`
  // → 200). Without it, all the tools fail, and the first symptom is a "not_found".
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
      throw new ConfigError('GRAAL_MCP_TENANTS must be a JSON array of tenant configurations.');
    }
    const list = z.array(tenantConfigSchema).safeParse(parsed);
    if (!list.success) {
      throw new ConfigError(
        `Invalid GRAAL_MCP_TENANTS: ${list.error.issues.map((i) => i.message).join(' ; ')}`,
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
        'Incomplete single-tenant configuration: GRAAL_MCP_TENANT and GRAAL_MCP_CLIENT_ID are required (GRAAL_MCP_CLIENT_SECRET too, except in presented-token mode).',
      );
    }
    tenants.set(single.data.tenant, single.data);
  }

  if (tenants.size === 0) {
    throw new ConfigError(
      'No tenant configured: set GRAAL_MCP_TENANTS (JSON) or GRAAL_MCP_TENANT + GRAAL_MCP_CLIENT_ID + GRAAL_MCP_CLIENT_SECRET.',
    );
  }

  const requested = env['GRAAL_MCP_DEFAULT_TENANT'];
  if (requested && !tenants.has(requested)) {
    throw new UnknownTenantError(requested, [...tenants.keys()]);
  }
  const defaultTenant = requested ?? (tenants.size === 1 ? [...tenants.keys()][0] : undefined);

  // `0` is accepted: it asks the system for a free port (used by the tests).
  const port = Number(env['GRAAL_MCP_PORT'] ?? DEFAULT_HTTP_PORT);
  if (!Number.isInteger(port) || port < 0 || port > 65_535) {
    throw new ConfigError(`Invalid GRAAL_MCP_PORT: ${env['GRAAL_MCP_PORT']}`);
  }

  const httpHost = env['GRAAL_MCP_HOST'] ?? '127.0.0.1';

  // An unreadable entry is a configuration error, never a silent wildcard.
  const hostEntries = splitList(env['GRAAL_MCP_ALLOWED_HOSTS']);
  const allowedHosts = (hostEntries ?? defaultAllowedHosts(httpHost)).map((entry) => {
    if (entry === '*') {
      throw new ConfigError(
        'GRAAL_MCP_ALLOWED_HOSTS=* is refused: the DNS rebinding guard cannot be disabled. Name the public hosts (e.g. mcp.example.com).',
      );
    }
    const hostname = hostnameOf(entry);
    if (!hostname) throw new ConfigError(`GRAAL_MCP_ALLOWED_HOSTS: "${entry}" is not a host name.`);
    return hostname;
  });

  const allowedOrigins = (splitList(env['GRAAL_MCP_ALLOWED_ORIGINS']) ?? []).map((entry) => {
    const origin = originOf(entry);
    if (!origin) {
      throw new ConfigError(
        `GRAAL_MCP_ALLOWED_ORIGINS: "${entry}" is not an http(s) origin (expected form: https://console.example.com).`,
      );
    }
    return origin;
  });

  const rawLimit = env['GRAAL_MCP_MAX_BODY_BYTES'];
  const maxBodyBytes = rawLimit === undefined || rawLimit === '' ? DEFAULT_MAX_BODY_BYTES : Number(rawLimit);
  if (!Number.isSafeInteger(maxBodyBytes) || maxBodyBytes < 1) {
    throw new ConfigError(
      `Invalid GRAAL_MCP_MAX_BODY_BYTES: ${rawLimit} (strictly positive integer number of bytes).`,
    );
  }

  // SEC-14 (2026-10-06): the destructive tools only open on a NON-EXPOSED server — listening on
  // local loopback and no public name allowed. The deployed server (mcp.<domain>, listening on 0.0.0.0)
  // can therefore never announce them, even if the variable got into its environment.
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
      'GRAAL_MCP_ALLOW_DESTRUCTIVE=1 is refused on an exposed server (SEC-14): listening outside the loopback or public name in GRAAL_MCP_ALLOWED_HOSTS. Destructive tools only open on a local server.',
    );
  }

  const rawMetricsPort = (env['GRAAL_MCP_METRICS_PORT'] ?? '').trim();
  const metricsPort = rawMetricsPort === '' ? undefined : Number(rawMetricsPort);
  if (
    metricsPort !== undefined &&
    (!Number.isInteger(metricsPort) || metricsPort < 0 || metricsPort > 65_535)
  ) {
    throw new ConfigError(
      `Invalid GRAAL_MCP_METRICS_PORT: ${rawMetricsPort} (TCP port, empty = no listener).`,
    );
  }
  if (metricsPort !== undefined && metricsPort !== 0 && metricsPort === port) {
    throw new ConfigError(
      `GRAAL_MCP_METRICS_PORT (${metricsPort}) cannot be GRAAL_MCP_PORT: the ingress routes this whole port, the metrics would be public there.`,
    );
  }

  const rawRatio = (env['GRAAL_MCP_TRACE_SAMPLE_RATIO'] ?? '').trim();
  const traceSampleRatio = rawRatio === '' ? DEFAULT_TRACE_SAMPLE_RATIO : Number(rawRatio);
  if (!Number.isFinite(traceSampleRatio) || traceSampleRatio < 0 || traceSampleRatio > 1) {
    throw new ConfigError(`Invalid GRAAL_MCP_TRACE_SAMPLE_RATIO: ${rawRatio} (number between 0 and 1).`);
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
 * `GRAAL_MCP_PUBLIC_URL`: the origin under which clients reach this server. It is used to write the
 * URLs of the OAuth metadata (`resource`, `issuer`, `registration_endpoint`): it is NEVER deduced from
 * the `Host` header, which the caller chooses. Its host name must be allowed by the Host guard.
 */
function loadOAuth(env: NodeJS.ProcessEnv, allowedHosts: string[]): OAuthConfig | undefined {
  const raw = (env['GRAAL_MCP_PUBLIC_URL'] ?? '').trim();
  if (raw === '') return undefined;
  let url: URL;
  try {
    url = new URL(raw);
  } catch {
    throw new ConfigError(`Invalid GRAAL_MCP_PUBLIC_URL: "${raw}" (expected form: https://mcp.example.com).`);
  }
  const loopback = new Set<string>(LOOPBACK_HOSTNAMES);
  if (url.protocol !== 'https:' && !(url.protocol === 'http:' && loopback.has(url.hostname))) {
    throw new ConfigError('GRAAL_MCP_PUBLIC_URL must be https (http is only allowed on the loopback).');
  }
  if ((url.pathname !== '/' && url.pathname !== '') || url.search || url.hash || url.username) {
    throw new ConfigError('GRAAL_MCP_PUBLIC_URL is an origin: no path, no query, no credentials.');
  }
  if (!allowedHosts.includes(url.hostname.toLowerCase())) {
    throw new ConfigError(
      `GRAAL_MCP_PUBLIC_URL (${url.hostname}) is not in GRAAL_MCP_ALLOWED_HOSTS: clients would be refused with 403.`,
    );
  }
  const extraRedirectUris = (splitList(env['GRAAL_MCP_OAUTH_REDIRECT_URIS']) ?? []).map((entry) => {
    let uri: URL;
    try {
      uri = new URL(entry);
    } catch {
      throw new ConfigError(`GRAAL_MCP_OAUTH_REDIRECT_URIS: "${entry}" is not a URL.`);
    }
    const ok =
      (uri.protocol === 'https:' || (uri.protocol === 'http:' && loopback.has(uri.hostname))) &&
      !uri.hash &&
      !entry.includes('*');
    if (!ok) {
      throw new ConfigError(
        `GRAAL_MCP_OAUTH_REDIRECT_URIS: "${entry}" refused (https or loopback, without fragment or wildcard).`,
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

/** `1` or `true` open; empty or `0`/`false` close; any other value is an error, not a fallback. */
function parseAllowDestructive(raw: string | undefined): boolean {
  const value = (raw ?? '').trim().toLowerCase();
  if (value === '' || value === '0' || value === 'false') return false;
  if (value === '1' || value === 'true') return true;
  throw new ConfigError(`Invalid GRAAL_MCP_ALLOW_DESTRUCTIVE: "${raw}" (1 to open, 0 or empty to close).`);
}

/** Finds the tenant from the realm carried by a token. Used by "presented token" mode. */
export function tenantByRealm(config: ServerConfig, realm: string | undefined): TenantConfig {
  const match = realm ? [...config.tenants.values()].find((tenant) => tenant.realm === realm) : undefined;
  if (!match) throw new UnknownTenantError(`realm ${realm ?? '(unreadable)'}`, [...config.tenants.keys()]);
  return match;
}

/** Resolves a session's tenant. An unknown tenant is an explicit error, never a fallback. */
export function resolveTenant(config: ServerConfig, requested: string | undefined): TenantConfig {
  const name = requested ?? config.defaultTenant;
  if (!name) {
    throw new UnknownTenantError('(not specified)', [...config.tenants.keys()]);
  }
  const tenant = config.tenants.get(name);
  if (!tenant) throw new UnknownTenantError(name, [...config.tenants.keys()]);
  return tenant;
}

/** Only printable representation of a configuration: secrets never come out of it. */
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
