// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { listAssignments, listIdentities } from '@/api/contract';
import { SECRET_KEYS } from '@/api/redact';
import { resetAccessDb } from '@/mocks/access-db';
import { resetDb } from '@/mocks/db';
import { handlers } from '@/mocks/handlers';
import { stubFetch } from '@/test/render';
import {
  createApplication,
  createIdentity,
  createIdentityProvider,
  createMember,
  createSecret,
  downloadLibrary,
  getApplication,
  getIdentity,
  getIdentityProvider,
  getMember,
  getSecret,
  listApplications,
  listIdentityProviders,
  listLibraries,
  listMemberAuditLogs,
  listMembers,
  listSecrets,
  patchSecret,
  uploadLibraries,
} from './access-api';
import { toSecretRotatePatch } from './access-forms';

type Call = [RequestInfo | URL, RequestInit | undefined];
const calls = () => (fetch as unknown as { mock: { calls: Call[] } }).mock.calls;
const header = (call: Call | undefined, name: string) => new Headers(call?.[1]?.headers).get(name);
const vnd = (resource: string) => `application/vnd.graal.systems.v1.${resource}+json`;

/** `fetch` wired to the REAL MSW handlers: they return what the backend returns, secrets included. */
function fetchThroughMocks() {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const request = new Request(new URL(String(input), 'http://localhost:3000'), init);
      return (await getResponse(handlers(), request)) ?? new Response('{}', { status: 404 });
    }),
  );
}

/** Any trace of a secret value: redacted key, fake value, sealed form, mask. */
function leaks(value: unknown): string[] {
  const found: string[] = [];
  const walk = (node: unknown, path: string) => {
    if (Array.isArray(node)) node.forEach((item, index) => walk(item, `${path}[${index}]`));
    else if (node && typeof node === 'object')
      for (const [key, child] of Object.entries(node)) {
        if ((SECRET_KEYS as readonly string[]).includes(key)) found.push(`${path}.${key}`);
        walk(child, `${path}.${key}`);
      }
    else if (typeof node === 'string' && /dummy-value|enc:v1:|\*{6,}|s3cr3t/u.test(node)) found.push(path);
  };
  walk(value, '$');
  return found;
}

describe('Access area — no secret value leaves the reads', () => {
  beforeEach(() => {
    resetDb();
    resetAccessDb();
    fetchThroughMocks();
  });
  afterEach(() => vi.unstubAllGlobals());

  // First test of the file: it alone pays the cold start of the mocks (6 routes). On the loaded Tekton
  // CI it took 8.7 s (PipelineRun graal-console-pbprq, 2026-09-29), beyond the default
  // 5 s: timeout raised to 20 s rather than accepting a random failure.
  it('the mock does return the backend secrets (otherwise the test would prove nothing)', async () => {
    const raw = async (path: string) =>
      (await (
        await fetch(`/api/v1${path}`, { headers: { Accept: 'application/*+json' } })
      ).json()) as unknown;
    expect(leaks(await raw('/applications'))).not.toEqual([]);
    expect(leaks(await raw('/secrets'))).not.toEqual([]);
    expect(leaks(await raw('/secrets/sec_pg_conso'))).not.toEqual([]);
    expect(leaks(await raw('/identities'))).not.toEqual([]);
    expect(leaks(await raw('/identity-providers'))).not.toEqual([]);
    expect(leaks(await raw('/users'))).not.toEqual([]);
  }, 20_000);

  it('tokens: lists and details without `secret` or `remote_application_secret`', async () => {
    expect(leaks(await listApplications())).toEqual([]);
    expect(leaks(await getApplication('app_desk_camille'))).toEqual([]);
    expect(leaks(await listIdentities())).toEqual([]);
    expect(leaks(await getIdentity('idn_agent_mcp'))).toEqual([]);
    expect((await listIdentities()).map((identity) => identity.name)).toContain('agent-mcp');
  });

  it('secrets: neither the sealed value of the list, nor the opened value of the detail, nor that of the PATCH', async () => {
    const secrets = await listSecrets();
    expect(secrets.map((secret) => secret.name)).toEqual([
      'PG_CONSO_PASSWORD',
      'MODELS_S3_SECRET_KEY',
      'EXPORT_S3_SECRET_KEY',
      // Lot L07: the secrets of the pg-conso and sftp-meteo connections.
      'PG_CONSO_READER',
      'SFTP_METEO_PASSWORD',
      // ADR 0112: the OAuth client secret of an API (labels of the token endpoint and of the API).
      'API_ENTRA_SECRET',
    ]);
    expect(leaks(secrets)).toEqual([]);
    expect(leaks(await getSecret('sec_pg_conso'))).toEqual([]);
    const created = await createSecret({ name: 'API_METEO_KEY', data: 's3cr3t-meteo' });
    expect(created.name).toBe('API_METEO_KEY');
    expect(leaks(created)).toEqual([]);
    expect(
      leaks(await patchSecret('sec_pg_conso', toSecretRotatePatch({ value: 's3cr3t-new' }, undefined))),
    ).toEqual([]);
  });

  it('identity providers: `client_secret` never returned', async () => {
    expect(leaks(await listIdentityProviders())).toEqual([]);
    expect(leaks(await getIdentityProvider('idp_entra'))).toEqual([]);
    const created = await createIdentityProvider({
      name: 'Google — energie-demo',
      type: 'google',
      client_id: 'client-google',
      client_secret: 's3cr3t-google',
    });
    expect(created.client_id).toBe('client-google');
    expect(leaks(created)).toEqual([]);
  });

  it('users: no masked password, no password in assignments or audit', async () => {
    expect(leaks(await listMembers())).toEqual([]);
    expect(leaks(await getMember('usr_yanis'))).toEqual([]);
    expect(leaks(await listMemberAuditLogs('usr_camille'))).toEqual([]);
    expect(leaks(await listAssignments())).toEqual([]);
    const created = await createMember({
      username: 'lea.martin',
      firstname: 'Léa',
      lastname: 'Martin',
      email: 'lea.martin@energie-demo.fr',
      password: 's3cr3t-initial-lea',
    });
    expect(created.username).toBe('lea.martin');
    expect(leaks(created)).toEqual([]);
  });

  it('token creation: the secret is returned ONCE, separately, never in the resource', async () => {
    const agent = await createIdentity({ name: 'agent-previsions' });
    expect(agent.clientId).toBe(agent.resource.id);
    expect(agent.secret).toMatch(/dummy-value/u);
    expect(leaks(agent.resource)).toEqual([]);
    const api = await createApplication({ name: 'yanis-workstation' });
    expect(api.clientId).toBe(api.resource.id);
    expect(api.secret).toMatch(/dummy-value/u);
    expect(leaks(api.resource)).toEqual([]);
  });
});

describe('Access area — the headers that choose the backend route', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('creations: exact Content-Type (`user+json`, `secret+json`, `identity+json`, `application+json`)', async () => {
    stubFetch([{ match: /./u, status: 201, body: { id: 'x' } }]);
    await createMember({ username: 'a.b', firstname: 'A', lastname: 'B', email: 'a@b.fr', password: 'p' });
    await createSecret({ name: 'K', data: 'v' });
    await createIdentity({ name: 'n' });
    await createApplication({ name: 'n' });
    expect(calls().map((call) => header(call, 'Content-Type'))).toEqual([
      vnd('user'),
      vnd('secret'),
      vnd('identity'),
      vnd('application'),
    ]);
    // `POST /identities`: the type the legacy set, and that the backend forces anyway.
    expect(JSON.parse(String(calls()[2]?.[1]?.body))).toEqual({ name: 'n', type: 'internal' });
  });

  it('replace a value: a single `replace /data`, as JSON Patch', async () => {
    stubFetch([{ match: /secrets/u, body: { id: 'sec_1' } }]);
    await patchSecret('sec_1', toSecretRotatePatch({ value: ' avec espaces ' }, undefined));
    expect(header(calls()[0], 'Content-Type')).toBe('application/json-patch+json');
    expect(JSON.parse(String(calls()[0]?.[1]?.body))).toEqual([
      { op: 'replace', path: '/data', value: ' avec espaces ' },
    ]);
  });

  it('libraries: multipart upload (one `filename` part per file), binary download', async () => {
    stubFetch([
      { match: /\/libraries$/u, status: 201, body: [] },
      { match: /\/libraries\//u, body: 'PK', contentType: 'application/octet-stream' },
    ]);
    await uploadLibraries([new File(['a'], 'a.whl'), new File(['b'], 'requirements.txt')]);
    const [, init] = calls()[0] ?? [];
    expect(init?.method).toBe('POST');
    // The browser sets `multipart/form-data; boundary=…`; the default `Accept` is compatible.
    expect(header(calls()[0], 'Content-Type')).toBeNull();
    expect(header(calls()[0], 'Accept')).toBe('application/*+json');
    expect((init?.body as FormData).getAll('filename').map((file) => (file as File).name)).toEqual([
      'a.whl',
      'requirements.txt',
    ]);
    await downloadLibrary('5b0c 7d2e');
    // Without `?metadata`: otherwise the router takes the metadata route.
    expect(String(calls()[1]?.[0])).toMatch(/\/libraries\/5b0c%207d2e$/u);
    expect(header(calls()[1], 'Accept')).toBe('*/*');
    await listLibraries();
    expect(String(calls()[2]?.[0])).toMatch(/\/libraries$/u);
  });
});
