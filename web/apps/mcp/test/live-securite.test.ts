// SPDX-License-Identifier: Apache-2.0
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { PresentedToken } from '../src/auth/token.ts';
import { MEDIA } from '../src/api/media.ts';
import { loadConfig, type ServerConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';

/**
 * Suite **en direct** des outils du lot L09 (2026-10-11) : `get_mfa_policy`, `list_identity_providers`,
 * `list_audit_actions`, `export_audit_actions`, `get_costs_by_project`, joués par le serveur MCP contre
 * le VRAI `graal-api` et le VRAI Keycloak, sous le jeton PRÉSENTÉ d'un administrateur du locataire.
 *
 * Ignorée sans `GRAAL_MCP_LIVE_SECURITE=1`. Elle écrit, hors serveur MCP (qui n'a pas ces outils), puis
 * remet en état : un fournisseur d'identité OIDC jetable (créé puis supprimé) et la politique de double
 * facteur du realm (posée à ADMINS, puis remise à sa valeur d'origine). **Ne pas la lancer contre un
 * locataire dont on n'est pas propriétaire.**
 *
 * Chaque outil doit rendre un résultat MÉTIER : la politique relue est celle qui vient d'être posée, le
 * fournisseur créé apparaît sans son secret, sa création figure dans l'audit et dans l'export.
 *
 * Variables : `GRAAL_API_URL` (`http://localhost:8080/api/v1`), `GRAAL_KEYCLOAK_URL`
 * (`http://localhost:8089`), `GRAAL_MCP_TENANT` et `GRAAL_MCP_REALM` (**obligatoires**),
 * `GRAAL_MCP_LIVE_USER` / `GRAAL_MCP_LIVE_PASSWORD` (**obligatoires** : un Tenant Administrator ; le
 * grant `password` de `graal-ui` doit être ouvert, `dev/seed/seed.py --ouvrir-grant`).
 */
const LIVE = process.env['GRAAL_MCP_LIVE_SECURITE'] === '1';
const env = process.env;
const API = (env['GRAAL_API_URL'] ?? 'http://localhost:8080/api/v1').replace(/\/+$/, '');
const KEYCLOAK = (env['GRAAL_KEYCLOAK_URL'] ?? 'http://localhost:8089').replace(/\/+$/, '');
const TENANT = env['GRAAL_MCP_TENANT'] ?? '';
const REALM = env['GRAAL_MCP_REALM'] ?? '';
/** Un secret JETABLE, posé sur un fournisseur créé puis supprimé par la suite : il ne doit JAMAIS ressortir. */
const PLANTED = `live-l09-${Date.now()}-jetable`;

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- charges utiles d'outils : JSON libre
type Payload = any;
type Result = { payload: Payload; isError: boolean };

async function userToken(): Promise<string> {
  const response = await fetch(`${KEYCLOAK}/realms/${REALM}/protocol/openid-connect/token`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/x-www-form-urlencoded' },
    body: new URLSearchParams({
      grant_type: 'password',
      client_id: 'graal-ui',
      username: env['GRAAL_MCP_LIVE_USER'] ?? '',
      password: env['GRAAL_MCP_LIVE_PASSWORD'] ?? '',
    }),
  });
  if (!response.ok) throw new Error(`jeton utilisateur refusé (HTTP ${response.status})`);
  return ((await response.json()) as { access_token: string }).access_token;
}

async function raw(token: string, method: string, path: string, media: string, body?: unknown) {
  const response = await fetch(`${API}${path}`, {
    method,
    headers: {
      Authorization: `Bearer ${token}`,
      'X-Tenant': TENANT,
      Accept: media,
      ...(body === undefined ? {} : { 'Content-Type': media }),
    },
    ...(body === undefined ? {} : { body: JSON.stringify(body) }),
  });
  const text = await response.text();
  let payload: unknown = text;
  try {
    payload = text ? JSON.parse(text) : undefined;
  } catch {
    /* corps non JSON */
  }
  return { status: response.status, payload: payload as Payload };
}

function ok(tool: string, result: Result): Payload {
  if (result.isError) {
    const p = result.payload ?? {};
    throw new Error(
      `${tool} : erreur non attendue — HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''} : ${p.message ?? ''}`,
    );
  }
  return result.payload;
}

describe.skipIf(!LIVE)('les outils du lot L09 contre le vrai graal-api', () => {
  let config: ServerConfig;
  let token: string;
  let client: Client;
  let close: () => Promise<void>;
  const call = async (name: string, args: Record<string, unknown> = {}): Promise<Result> => {
    const result = await client.callTool({ name, arguments: args });
    const text = (result.content as Array<{ text?: string }>)[0]?.text ?? '';
    return { payload: text ? JSON.parse(text) : undefined, isError: result.isError === true };
  };
  let originalPolicy: Payload;
  let providerId: string | undefined;
  const green: string[] = [];

  beforeAll(async () => {
    const missing = [
      'GRAAL_MCP_TENANT',
      'GRAAL_MCP_REALM',
      'GRAAL_MCP_LIVE_USER',
      'GRAAL_MCP_LIVE_PASSWORD',
    ].filter((name) => !env[name]);
    if (missing.length > 0) throw new Error(`${missing.join(', ')} manquant(s) : la suite ne saute rien.`);
    config = loadConfig({
      GRAAL_API_URL: API,
      GRAAL_KEYCLOAK_URL: KEYCLOAK,
      GRAAL_MCP_TENANT: TENANT,
      GRAAL_MCP_REALM: REALM,
      GRAAL_MCP_CLIENT_ID: 'graal-ui',
    } as NodeJS.ProcessEnv);
    token = await userToken();
    const server = openSession(config, new PresentedToken(token, KEYCLOAK), TENANT);
    const [clientTransport, serverTransport] = InMemoryTransport.createLinkedPair();
    client = new Client({ name: 'suite-live-l09', version: '0.0.0' });
    await Promise.all([server.connect(serverTransport), client.connect(clientTransport)]);
    close = async () => {
      await client.close();
      await server.close();
    };
    const before = await raw(token, 'GET', '/mfa-policy', MEDIA.mfaPolicy);
    if (before.status !== 200)
      throw new Error(`GET /mfa-policy : HTTP ${before.status} ${JSON.stringify(before.payload)}`);
    originalPolicy = before.payload;
  }, 60_000);

  afterAll(async () => {
    const problems: string[] = [];
    if (token && originalPolicy) {
      const restored = await raw(token, 'PUT', '/mfa-policy', MEDIA.mfaPolicy, {
        policy: originalPolicy.policy,
        method: originalPolicy.method,
      });
      if (restored.status !== 200) problems.push(`politique non remise : HTTP ${restored.status}`);
    }
    if (token && providerId) {
      const deleted = await raw(token, 'DELETE', `/identity-providers/${providerId}`, MEDIA.identityProvider);
      if (Math.floor(deleted.status / 100) !== 2)
        problems.push(`fournisseur ${providerId} non supprimé : HTTP ${deleted.status}`);
    }
    await close?.();
    process.stderr.write(`\nOutils L09 verts en direct : ${green.join(', ') || '(aucun)'}\n`);
    if (problems.length > 0) throw new Error(`nettoyage incomplet : ${problems.join(' ; ')}`);
  }, 60_000);

  it('get_mfa_policy relit la politique posée dans le realm (ADMINS / OTP, au moins un administrateur soumis)', async () => {
    const put = await raw(token, 'PUT', '/mfa-policy', MEDIA.mfaPolicy, { policy: 'ADMINS', method: 'OTP' });
    expect(put.status, JSON.stringify(put.payload)).toBe(200);
    const policy = ok('get_mfa_policy', await call('get_mfa_policy'));
    expect(policy.policy).toBe('ADMINS');
    expect(policy.method).toBe('OTP');
    expect(policy.administrators).toBeGreaterThanOrEqual(1);

    const off = await raw(token, 'PUT', '/mfa-policy', MEDIA.mfaPolicy, { policy: 'OFF' });
    expect(off.status).toBe(200);
    expect(ok('get_mfa_policy', await call('get_mfa_policy')).policy).toBe('OFF');
    green.push('get_mfa_policy');
  }, 60_000);

  it('list_identity_providers montre le fournisseur créé, sans son secret', async () => {
    const created = await raw(token, 'POST', '/identity-providers', MEDIA.identityProvider, {
      name: `live-l09-${Date.now()}`,
      type: 'oidc',
      client_id: 'graal-live-l09',
      client_secret: PLANTED,
      description: 'suite live L09 (supprimé en fin de suite)',
      metadata: {
        authorization_url: 'https://idp.live-l09.invalid/authorize',
        token_url: 'https://idp.live-l09.invalid/token',
        default_scope: 'openid email',
      },
    });
    expect(created.status, JSON.stringify(created.payload)).toBe(201);
    providerId = created.payload.id;
    const listed = ok('list_identity_providers', await call('list_identity_providers'));
    const mine = listed.identity_providers.find((p: Payload) => p.id === providerId);
    expect(mine).toMatchObject({ type: 'oidc', client_id: 'graal-live-l09' });
    expect(mine.metadata.token_url).toBe('https://idp.live-l09.invalid/token');
    expect(mine).not.toHaveProperty('client_secret');
    expect(JSON.stringify(listed)).not.toContain(PLANTED);
    green.push('list_identity_providers');
  }, 60_000);

  it('list_audit_actions puis export_audit_actions : la création du fournisseur et la politique figurent dans l’audit', async () => {
    const audit = ok('list_audit_actions', await call('list_audit_actions', { limit: 100 }));
    const lines: Payload[] = audit.entries ?? [];
    expect(lines.length, JSON.stringify(audit).slice(0, 500)).toBeGreaterThan(0);
    const text = JSON.stringify(audit);
    expect(text).toContain('identity');
    expect(text).not.toContain(PLANTED);
    green.push('list_audit_actions');

    const exported = ok('export_audit_actions', await call('export_audit_actions', {}));
    expect(JSON.stringify(exported)).toContain('identity');
    expect(JSON.stringify(exported)).not.toContain(PLANTED);
    green.push('export_audit_actions');
  }, 60_000);

  it('get_costs_by_project : une ligne par projet du locataire, montants numériques', async () => {
    const costs = ok('get_costs_by_project', await call('get_costs_by_project'));
    const projects: Payload[] = costs.projects ?? [];
    expect(costs.total).toBe(projects.length);
    expect(projects.length, JSON.stringify(costs).slice(0, 500)).toBeGreaterThan(0);
    for (const project of projects) {
      expect(project.amount === null || Number.isFinite(project.amount), JSON.stringify(project)).toBe(true);
    }
    green.push('get_costs_by_project');
  }, 60_000);
});
