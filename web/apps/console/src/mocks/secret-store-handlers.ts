// SPDX-License-Identifier: Apache-2.0
import { http, HttpResponse } from 'msw';
import { runtimeEnv } from '@/lib/env';
import { accessDb } from './access-db';
import { forbiddenFor, withoutAdmin } from './no-admin';

/**
 * The tenant's secret vault (ADR 0095): `GET|PUT|DELETE /secret-store`, `POST …/check`,
 * `POST …/migrate`, with the backend's rules — `/tenant/admin` everywhere (`graal.mock.no-admin` → 403),
 * connection check BEFORE saving (an address containing "unreachable" returns 502
 * `SECRET_STORE_UNAVAILABLE`, "refuse" returns 502 `SECRET_STORE_DENIED`), 409 `SECRET_STORE_IN_USE` when one
 * removes or changes vault while values live in it, ambient identity closed (501). The credentials
 * are never returned: only their names (`credentials_set`).
 *
 * `sessionStorage['graal.mock.secret-store'] = 'ambient'` opens the ambient identity;
 * `= 'azure'` starts from a tenant already backed by Azure Key Vault, two values in the external vault.
 */
const JSON_HEADERS = { 'Content-Type': 'application/json' };
const ERROR_HEADERS = { 'Content-Type': 'application/vnd.graal.systems.v1.error+json' };
const route = (path: string) => `${runtimeEnv().apiUrl.replace(/\/+$/u, '')}${path}`;
const tenantOf = (request: Request) => request.headers.get('X-Tenant') ?? '';
const problem = (status: number, code: string, message: string) =>
  HttpResponse.json({ code, message }, { status, headers: ERROR_HEADERS });

const PROVIDERS = ['azure-key-vault', 'hashicorp-vault', 'aws-secrets-manager'] as const;
type Provider = (typeof PROVIDERS)[number];

/** What each provider requires (same rules as the backend), and what designates THE vault. */
const RULES: Record<
  Provider,
  { params: Record<string, string[]>; creds: Record<string, string[]>; identity: string[]; ambient: string }
> = {
  'azure-key-vault': {
    params: { 'client-secret': ['vault_url', 'tenant_id'], 'managed-identity': ['vault_url'] },
    creds: { 'client-secret': ['client_secret'], 'managed-identity': [] },
    identity: ['vault_url'],
    ambient: 'managed-identity',
  },
  'hashicorp-vault': {
    params: { token: ['address'], approle: ['address', 'role_id'] },
    creds: { token: ['token'], approle: ['secret_id'] },
    identity: ['address', 'mount', 'namespace'],
    ambient: '',
  },
  'aws-secrets-manager': {
    params: { 'access-key': ['region'], 'default-chain': ['region'] },
    creds: { 'access-key': ['access_key_id', 'secret_access_key'], 'default-chain': [] },
    identity: ['region'],
    ambient: 'default-chain',
  },
};

type External = {
  provider: Provider;
  writes: 'database' | 'external';
  parameters: Record<string, string>;
  credentials: string[];
  created: string;
  updated: string;
};
type TenantStore = { external?: External; database: number; externalValues: number };

let stores = new Map<string, TenantStore>();

export function resetSecretStoreDb(): void {
  stores = new Map();
}

const mode = () =>
  typeof sessionStorage === 'undefined' ? null : sessionStorage.getItem('graal.mock.secret-store');

function storeOf(tenant: string): TenantStore {
  let store = stores.get(tenant);
  if (!store) {
    const count = accessDb.secrets().length;
    store =
      mode() === 'azure'
        ? {
            database: Math.max(count - 2, 0),
            externalValues: 2,
            external: {
              provider: 'azure-key-vault',
              writes: 'external',
              parameters: {
                auth: 'client-secret',
                vault_url: 'https://graal-energie.vault.azure.net',
                tenant_id: '00000000-0000-0000-0000-000000000000',
                client_id: '11111111-1111-1111-1111-111111111111',
              },
              credentials: ['client_secret'],
              created: '2026-10-27T08:00:00Z',
              updated: '2026-10-27T08:00:00Z',
            },
          }
        : { database: count, externalValues: 0 };
    stores.set(tenant, store);
  }
  return store;
}

/** Tests: set the state of a tenant. */
export function seedSecretStore(tenant: string, store: TenantStore): void {
  stores.set(tenant, structuredClone(store));
}

const view = (store: TenantStore) => ({
  provider: store.external?.provider ?? 'database',
  writes: store.external?.writes ?? 'database',
  ...(store.external
    ? {
        parameters: store.external.parameters,
        credentials_set: store.external.credentials,
        created: store.external.created,
        updated: store.external.updated,
      }
    : {}),
  values: { database: store.database, external: store.externalValues },
  providers: [...PROVIDERS],
  ambient_identity: mode() === 'ambient',
});

const isProvider = (value: unknown): value is Provider => PROVIDERS.some((provider) => provider === value);
const strings = (value: unknown): Record<string, string> =>
  typeof value === 'object' && value !== null
    ? Object.fromEntries(
        Object.entries(value).filter((entry): entry is [string, string] => typeof entry[1] === 'string'),
      )
    : {};

/** The simulated check: the vault address says whether it answers. */
function probe(parameters: Record<string, string>): Response | undefined {
  const where = `${parameters['vault_url'] ?? ''} ${parameters['address'] ?? ''}`;
  if (where.includes('unreachable'))
    return problem(
      502,
      'SECRET_STORE_UNAVAILABLE',
      'The external secret store cannot be reached (connect timed out)',
    );
  if (where.includes('refuse'))
    return problem(502, 'SECRET_STORE_DENIED', 'The external secret store denied access (403)');
  return undefined;
}

export function secretStoreHandlers() {
  return [
    http.get(route('/secret-store'), ({ request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      return HttpResponse.json(view(storeOf(tenantOf(request))), { headers: JSON_HEADERS });
    }),

    http.put(route('/secret-store'), async ({ request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      const store = storeOf(tenantOf(request));
      const body = (await request.json()) as Record<string, unknown>;
      const provider = body['provider'];
      if (!isProvider(provider))
        return problem(
          400,
          'SECRET_STORE_INVALID',
          'Secret store invalid: provider must be one of ' + PROVIDERS.join(', '),
        );
      const rules = RULES[provider];
      const parameters = strings(body['parameters']);
      const auth = parameters['auth'] ?? Object.keys(rules.params)[0]!;
      if (!(auth in rules.params))
        return problem(
          400,
          'SECRET_STORE_INVALID',
          `Secret store invalid: auth ${auth} is not known for ${provider}`,
        );
      if (auth === rules.ambient && mode() !== 'ambient')
        return problem(501, 'feature_disabled', 'Feature secret-store/ambient-identity is disabled');
      const missing = rules.params[auth]!.find((key) => !parameters[key]);
      if (missing)
        return problem(400, 'SECRET_STORE_INVALID', `Secret store invalid: ${missing} is required`);
      if (provider === 'azure-key-vault' && !parameters['vault_url']!.startsWith('https://'))
        return problem(
          400,
          'SECRET_STORE_INVALID',
          'Secret store invalid: vault_url must be an https URL of Azure Key Vault',
        );
      if (provider === 'hashicorp-vault' && !parameters['address']!.startsWith('https://'))
        return problem(400, 'SECRET_STORE_INVALID', 'Secret store invalid: address must be an https URL');
      const current = store.external;
      const sameStore =
        current?.provider === provider &&
        rules.identity.every((key) => (current.parameters[key] ?? '') === (parameters[key] ?? ''));
      if (current && !sameStore && store.externalValues > 0)
        return problem(
          409,
          'SECRET_STORE_IN_USE',
          `${store.externalValues} secret value(s) still live in the current external store`,
        );
      const given = Object.keys(strings(body['credentials']));
      const kept = sameStore || current?.provider === provider ? (current?.credentials ?? []) : [];
      const credentials = [...new Set([...kept, ...given])].filter((key) => rules.creds[auth]!.includes(key));
      const absent = rules.creds[auth]!.find((key) => !credentials.includes(key));
      if (absent)
        return problem(400, 'SECRET_STORE_INVALID', `Secret store invalid: credential ${absent} is required`);
      const failure = probe(parameters);
      if (failure) return failure;
      const now = new Date().toISOString();
      store.external = {
        provider,
        writes: body['writes'] === 'database' ? 'database' : 'external',
        parameters,
        credentials,
        created: current?.created ?? now,
        updated: now,
      };
      return HttpResponse.json(view(store), { headers: JSON_HEADERS });
    }),

    http.delete(route('/secret-store'), ({ request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      const store = storeOf(tenantOf(request));
      if (!store.external) return problem(404, 'SECRET_STORE_NOT_FOUND', 'No external secret store');
      if (store.externalValues > 0)
        return problem(
          409,
          'SECRET_STORE_IN_USE',
          `${store.externalValues} secret value(s) still live in the external store`,
        );
      delete store.external;
      return new HttpResponse(null, { status: 204 });
    }),

    http.post(route('/secret-store/check'), ({ request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      const store = storeOf(tenantOf(request));
      if (!store.external)
        return HttpResponse.json(
          { ok: true, provider: 'database', duration_ms: 0 },
          { headers: JSON_HEADERS },
        );
      const failure = probe(store.external.parameters);
      return HttpResponse.json(
        failure
          ? {
              ok: false,
              provider: store.external.provider,
              duration_ms: 20_000,
              code: 'SECRET_STORE_UNAVAILABLE',
              message: 'The external secret store cannot be reached',
            }
          : { ok: true, provider: store.external.provider, duration_ms: 84 },
        { headers: JSON_HEADERS },
      );
    }),

    http.post(route('/secret-store/migrate'), async ({ request }) => {
      if (withoutAdmin()) return forbiddenFor('/tenant/admin');
      const store = storeOf(tenantOf(request));
      const to = ((await request.json()) as Record<string, unknown>)['to'];
      if (to !== 'external' && to !== 'database')
        return problem(400, 'SECRET_STORE_INVALID', 'Secret store invalid: to must be external or database');
      if (!store.external)
        return problem(409, 'SECRET_STORE_NOT_CONFIGURED', 'No external secret store to migrate to or from');
      const moved = to === 'external' ? store.database : store.externalValues;
      if (to === 'external') {
        store.externalValues += moved;
        store.database = 0;
      } else {
        store.database += moved;
        store.externalValues = 0;
      }
      return HttpResponse.json(
        {
          to,
          moved,
          skipped: 0,
          failed: 0,
          failures: [],
          values: { database: store.database, external: store.externalValues },
        },
        { headers: JSON_HEADERS },
      );
    }),
  ];
}
