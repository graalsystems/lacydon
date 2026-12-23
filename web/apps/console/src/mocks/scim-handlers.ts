// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { accessDb } from './access-db';
import { forbiddenFor, withoutAdmin } from './no-admin';

/**
 * The ADMINISTRATION of a tenant's SCIM provisioning (ADR 0121, §2 and §6): `GET|PUT|DELETE
 * /scim/configuration`, `POST /scim/configuration/token`, with the rules of `ScimAdminHandler` and of the
 * domain:
 *   - `/tenant/admin` BEFORE the body (`graal.mock.no-admin` → 403);
 *   - without a configuration, `armed: false`; the token is returned ONLY by `POST …/token` (never by
 *     `GET`), only its
 *     last four characters remain; a rotation replaces the old one at once;
 *   - linking IdP: a provider of the tenant, NOT an LDAP / Active Directory federation (400
 *     `SCIM_IDENTITY_PROVIDER_INVALID`); `null` = none;
 *   - `DELETE` disarms and forgets the linking IdP (204, even without a configuration).
 * The public SCIM server (`/scim/v2/{tenantId}/…`, Entra's) is not simulated: the console does not call it.
 *
 * `sessionStorage['graal.mock.scim']` (absent: `energie-demo` is ARMED, linked to `idp_entra` — that is what set
 * Inès Moreau and the group "Analystes Énergie" of `db.ts`): `disarmed` — no configuration; `off` — 501
 * `feature_disabled` (`graal.iam.scim.enabled=false`).
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const tenantOf = (request: Request) => request.headers.get('X-Tenant') ?? '';
const problem = (status: number, code: string, message: string) =>
  HttpResponse.json({ code, message }, { status, headers: ERROR_HEADERS });

type Configuration = {
  armed: boolean;
  identity_provider_id?: string;
  token_last4?: string;
  created: string;
  updated: string;
  token_rotated?: string;
  last_used?: string;
};

const NOW = '2026-11-16T08:00:00Z';
const ago = (minutes: number) => new Date(Date.parse(NOW) - minutes * 60_000).toISOString();

let state = new Map<string, Configuration>();
/** The scenario imposed by a contract test (without `sessionStorage`); reset with the state. */
let forced: 'disarmed' | 'off' | null = null;

export function resetScimDb(): void {
  state = new Map();
  forced = null;
}

export function forceScimMode(next: 'disarmed' | 'off'): void {
  forced = next;
}

const mode = () =>
  forced ?? (typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem('graal.mock.scim'));

/** The seed of `energie-demo`: armed for 3 days, last Entra call 40 minutes ago. */
function seedFor(tenant: string): Configuration | undefined {
  if (tenant !== 'energie-demo' || mode() === 'disarmed') return undefined;
  return {
    armed: true,
    identity_provider_id: 'idp_entra',
    token_last4: 'Q7xK',
    created: ago(3 * 24 * 60),
    updated: ago(3 * 24 * 60),
    token_rotated: ago(3 * 24 * 60),
    last_used: ago(40),
  };
}

function configurationOf(tenant: string): Configuration | undefined {
  if (!state.has(tenant)) {
    const seeded = seedFor(tenant);
    if (seeded) state.set(tenant, seeded);
  }
  return state.get(tenant);
}

/** The view of `ScimAdminHandler#view`: `url` absent (no public origin in mock), never the token. */
function view(tenant: string, configuration: Configuration | undefined) {
  const base = { tenant_id: tenant, path: `/api/v1/scim/v2/${tenant}` };
  if (!configuration) return { ...base, armed: false };
  return {
    ...base,
    armed: configuration.armed,
    ...(configuration.identity_provider_id
      ? { identity_provider_id: configuration.identity_provider_id }
      : {}),
    ...(configuration.armed && configuration.token_last4 ? { token_last4: configuration.token_last4 } : {}),
    created: configuration.created,
    updated: configuration.updated,
    ...(configuration.armed && configuration.token_rotated
      ? { token_rotated: configuration.token_rotated }
      : {}),
    ...(configuration.last_used ? { last_used: configuration.last_used } : {}),
  };
}

/** 256 random bits, prefix `graal_scim_` (base64url), like `ScimTokens`. */
function newToken(): string {
  const bytes = new Uint8Array(32);
  crypto.getRandomValues(bytes);
  const base64 = btoa(String.fromCharCode(...bytes));
  return `graal_scim_${base64.replace(/\+/gu, '-').replace(/\//gu, '_').replace(/=+$/u, '')}`;
}

/** The refusal common to the four routes: disabled (501), then the permission (403), before any body. */
function refusal(): Response | undefined {
  if (mode() === 'off')
    return problem(501, 'feature_disabled', 'SCIM provisioning is turned off on this platform');
  if (withoutAdmin()) return forbiddenFor('/tenant/admin');
  return undefined;
}

export function scimHandlers() {
  return [
    http.get(route('/scim/configuration'), ({ request }) => {
      const refused = refusal();
      if (refused) return refused;
      const tenant = tenantOf(request);
      return HttpResponse.json(view(tenant, configurationOf(tenant)), { headers: JSON_HEADERS });
    }),

    http.put(route('/scim/configuration'), async ({ request }) => {
      const refused = refusal();
      if (refused) return refused;
      const tenant = tenantOf(request);
      const body = (await request.json().catch(() => ({}))) as { identity_provider_id?: unknown };
      const id = typeof body.identity_provider_id === 'string' ? body.identity_provider_id : null;
      if (id !== null) {
        const provider = accessDb.identityProvider(id);
        if (!provider)
          return problem(
            400,
            'SCIM_IDENTITY_PROVIDER_INVALID',
            `Identity provider ${id} can not be the SCIM binding: unknown identity provider`,
          );
        if (provider.type === 'ldap' || provider.type === 'active-directory')
          return problem(
            400,
            'SCIM_IDENTITY_PROVIDER_INVALID',
            `Identity provider ${id} can not be the SCIM binding: an LDAP federation brokers no identity`,
          );
      }
      const now = new Date().toISOString();
      const current = configurationOf(tenant) ?? { armed: false, created: now, updated: now };
      const next: Configuration = { ...current, updated: now };
      if (id) next.identity_provider_id = id;
      else delete next.identity_provider_id;
      state.set(tenant, next);
      return HttpResponse.json(view(tenant, next), { headers: JSON_HEADERS });
    }),

    http.post(route('/scim/configuration/token'), ({ request }) => {
      const refused = refusal();
      if (refused) return refused;
      const tenant = tenantOf(request);
      const token = newToken();
      const now = new Date().toISOString();
      const current = configurationOf(tenant) ?? { armed: false, created: now, updated: now };
      const next: Configuration = {
        ...current,
        armed: true,
        token_last4: token.slice(-4),
        token_rotated: now,
        updated: now,
      };
      state.set(tenant, next);
      return HttpResponse.json({ token, configuration: view(tenant, next) }, { headers: JSON_HEADERS });
    }),

    http.delete(route('/scim/configuration'), ({ request }) => {
      const refused = refusal();
      if (refused) return refused;
      const tenant = tenantOf(request);
      const current = configurationOf(tenant);
      if (current) {
        const now = new Date().toISOString();
        state.set(tenant, {
          armed: false,
          created: current.created,
          updated: now,
          ...(current.last_used ? { last_used: current.last_used } : {}),
        });
      }
      return new HttpResponse(null, { status: 204 });
    }),
  ];
}
