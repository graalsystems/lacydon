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

/** `fetch` branché sur les VRAIS handlers MSW : ils rendent ce que rend le backend, secrets compris. */
function fetchThroughMocks() {
  vi.stubGlobal(
    'fetch',
    vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const request = new Request(new URL(String(input), 'http://localhost:3000'), init);
      return (await getResponse(handlers(), request)) ?? new Response('{}', { status: 404 });
    }),
  );
}

/** Toute trace d'une valeur secrète : clé caviardée, valeur factice, forme scellée, masque. */
function leaks(value: unknown): string[] {
  const found: string[] = [];
  const walk = (node: unknown, path: string) => {
    if (Array.isArray(node)) node.forEach((item, index) => walk(item, `${path}[${index}]`));
    else if (node && typeof node === 'object')
      for (const [key, child] of Object.entries(node)) {
        if ((SECRET_KEYS as readonly string[]).includes(key)) found.push(`${path}.${key}`);
        walk(child, `${path}.${key}`);
      }
    else if (typeof node === 'string' && /valeur-factice|enc:v1:|\*{6,}|s3cr3t/u.test(node)) found.push(path);
  };
  walk(value, '$');
  return found;
}

describe('aire Accès — aucune valeur secrète ne sort des lectures', () => {
  beforeEach(() => {
    resetDb();
    resetAccessDb();
    fetchThroughMocks();
  });
  afterEach(() => vi.unstubAllGlobals());

  // Premier test du fichier : il paie seul le démarrage à froid des mocks (6 routes). Sur la CI
  // Tekton chargée il a pris 8,7 s (PipelineRun graal-console-pbprq, 2026-09-29), au-delà des 5 s
  // par défaut : délai relevé à 20 s plutôt que d'accepter un rouge aléatoire.
  it('le mock rend bien les secrets du backend (sinon le test ne prouverait rien)', async () => {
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

  it('jetons : listes et détails sans `secret` ni `remote_application_secret`', async () => {
    expect(leaks(await listApplications())).toEqual([]);
    expect(leaks(await getApplication('app_poste_camille'))).toEqual([]);
    expect(leaks(await listIdentities())).toEqual([]);
    expect(leaks(await getIdentity('idn_agent_mcp'))).toEqual([]);
    expect((await listIdentities()).map((identity) => identity.name)).toContain('agent-mcp');
  });

  it('secrets : ni la valeur scellée de la liste, ni la valeur ouverte du détail, ni celle du PATCH', async () => {
    const secrets = await listSecrets();
    expect(secrets.map((secret) => secret.name)).toEqual([
      'PG_CONSO_PASSWORD',
      'MODELES_S3_SECRET_KEY',
      'EXPORT_S3_SECRET_KEY',
      // Lot L07 : les secrets des connexions pg-conso et sftp-meteo.
      'PG_CONSO_LECTEUR',
      'SFTP_METEO_PASSWORD',
      // ADR 0112 : le secret client OAuth d'une API (labels du point de jeton et de l'API).
      'API_ENTRA_SECRET',
    ]);
    expect(leaks(secrets)).toEqual([]);
    expect(leaks(await getSecret('sec_pg_conso'))).toEqual([]);
    const created = await createSecret({ name: 'API_METEO_KEY', data: 's3cr3t-meteo' });
    expect(created.name).toBe('API_METEO_KEY');
    expect(leaks(created)).toEqual([]);
    expect(
      leaks(await patchSecret('sec_pg_conso', toSecretRotatePatch({ value: 's3cr3t-nouveau' }))),
    ).toEqual([]);
  });

  it('fournisseurs d’identité : `client_secret` jamais rendu', async () => {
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

  it('utilisateurs : ni mot de passe masqué, ni mot de passe dans les affectations ou l’audit', async () => {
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

  it('création d’un jeton : le secret est rendu UNE fois, à part, jamais dans la ressource', async () => {
    const agent = await createIdentity({ name: 'agent-previsions' });
    expect(agent.clientId).toBe(agent.resource.id);
    expect(agent.secret).toMatch(/valeur-factice/u);
    expect(leaks(agent.resource)).toEqual([]);
    const api = await createApplication({ name: 'poste-yanis' });
    expect(api.clientId).toBe(api.resource.id);
    expect(api.secret).toMatch(/valeur-factice/u);
    expect(leaks(api.resource)).toEqual([]);
  });
});

describe('aire Accès — les en-têtes qui choisissent la route backend', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('créations : Content-Type exact (`user+json`, `secret+json`, `identity+json`, `application+json`)', async () => {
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
    // `POST /identities` : le type que le legacy fixait, et que le backend force de toute façon.
    expect(JSON.parse(String(calls()[2]?.[1]?.body))).toEqual({ name: 'n', type: 'internal' });
  });

  it('remplacer une valeur : un seul `replace /data`, en JSON Patch', async () => {
    stubFetch([{ match: /secrets/u, body: { id: 'sec_1' } }]);
    await patchSecret('sec_1', toSecretRotatePatch({ value: ' avec espaces ' }));
    expect(header(calls()[0], 'Content-Type')).toBe('application/json-patch+json');
    expect(JSON.parse(String(calls()[0]?.[1]?.body))).toEqual([
      { op: 'replace', path: '/data', value: ' avec espaces ' },
    ]);
  });

  it('librairies : dépôt multipart (une pièce `filename` par fichier), téléchargement du binaire', async () => {
    stubFetch([
      { match: /\/libraries$/u, status: 201, body: [] },
      { match: /\/libraries\//u, body: 'PK', contentType: 'application/octet-stream' },
    ]);
    await uploadLibraries([new File(['a'], 'a.whl'), new File(['b'], 'requirements.txt')]);
    const [, init] = calls()[0] ?? [];
    expect(init?.method).toBe('POST');
    // Le navigateur pose `multipart/form-data; boundary=…` ; l'`Accept` par défaut est compatible.
    expect(header(calls()[0], 'Content-Type')).toBeNull();
    expect(header(calls()[0], 'Accept')).toBe('application/*+json');
    expect((init?.body as FormData).getAll('filename').map((file) => (file as File).name)).toEqual([
      'a.whl',
      'requirements.txt',
    ]);
    await downloadLibrary('5b0c 7d2e');
    // Sans `?metadata` : sinon le routeur prend la route des métadonnées.
    expect(String(calls()[1]?.[0])).toMatch(/\/libraries\/5b0c%207d2e$/u);
    expect(header(calls()[1], 'Accept')).toBe('*/*');
    await listLibraries();
    expect(String(calls()[2]?.[0])).toMatch(/\/libraries$/u);
  });
});
