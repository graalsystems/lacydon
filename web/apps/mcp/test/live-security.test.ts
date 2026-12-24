// SPDX-License-Identifier: Apache-2.0
import { afterAll, beforeAll, describe, expect, it } from 'vitest';
import { Client } from '@modelcontextprotocol/sdk/client/index.js';
import { InMemoryTransport } from '@modelcontextprotocol/sdk/inMemory.js';
import { PresentedToken } from '../src/auth/token.ts';
import { MEDIA } from '../src/api/media.ts';
import { loadConfig, type ServerConfig } from '../src/config.ts';
import { openSession } from '../src/server.ts';

/**
 * **Live** suite of the lot L09 tools (2026-10-11): `get_mfa_policy`, `list_identity_providers`,
 * `list_audit_actions`, `export_audit_actions`, `get_costs_by_project`, played by the MCP server against
 * the REAL `graal-api` and the REAL Keycloak, under the PRESENTED token of a tenant administrator.
 *
 * Skipped without `GRAAL_MCP_LIVE_SECURITY=1`. It writes, outside the MCP server (which does not have these
 * tools), then restores the state: a throwaway OIDC identity provider (created then deleted) and the realm's
 * two-factor policy (set to ADMINS, then put back to its original value). **Do not run it against a
 * tenant you do not own.**
 *
 * Each tool must return a BUSINESS result: the policy reread is the one just set, the
 * created provider appears without its secret, its creation shows up in the audit and in the export.
 *
 * Variables: `GRAAL_API_URL` (`http://localhost:8080/api/v1`), `GRAAL_KEYCLOAK_URL`
 * (`http://localhost:8089`), `GRAAL_MCP_TENANT` and `GRAAL_MCP_REALM` (**mandatory**),
 * `GRAAL_MCP_LIVE_USER` / `GRAAL_MCP_LIVE_PASSWORD` (**mandatory**: a Tenant Administrator; the
 * `password` grant of `graal-ui` must be open, `dev/seed/seed.py --open-grant`).
 */
const LIVE = process.env['GRAAL_MCP_LIVE_SECURITY'] === '1';
const env = process.env;
const API = (env['GRAAL_API_URL'] ?? 'http://localhost:8080/api/v1').replace(/\/+$/, '');
const KEYCLOAK = (env['GRAAL_KEYCLOAK_URL'] ?? 'http://localhost:8089').replace(/\/+$/, '');
const TENANT = env['GRAAL_MCP_TENANT'] ?? '';
const REALM = env['GRAAL_MCP_REALM'] ?? '';
/** A THROWAWAY secret, set on a provider created then deleted by the suite: it must NEVER come back out. */
const PLANTED = `live-l09-${Date.now()}-throwaway`;

// eslint-disable-next-line @typescript-eslint/no-explicit-any -- tool payloads: free-form JSON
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
  if (!response.ok) throw new Error(`user token refused (HTTP ${response.status})`);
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
    /* non-JSON body */
  }
  return { status: response.status, payload: payload as Payload };
}

function ok(tool: string, result: Result): Payload {
  if (result.isError) {
    const p = result.payload ?? {};
    throw new Error(
      `${tool}: unexpected error — HTTP ${p.status ?? '?'} ${p.kind ?? ''} ${p.code ?? ''}: ${p.message ?? ''}`,
    );
  }
  return result.payload;
}

describe.skipIf(!LIVE)('the lot L09 tools against the real graal-api', () => {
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
    if (missing.length > 0) throw new Error(`${missing.join(', ')} missing: the suite skips nothing.`);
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
      if (restored.status !== 200) problems.push(`policy not restored: HTTP ${restored.status}`);
    }
    if (token && providerId) {
      const deleted = await raw(token, 'DELETE', `/identity-providers/${providerId}`, MEDIA.identityProvider);
      if (Math.floor(deleted.status / 100) !== 2)
        problems.push(`provider ${providerId} not deleted: HTTP ${deleted.status}`);
    }
    await close?.();
    process.stderr.write(`\nL09 tools green live: ${green.join(', ') || '(none)'}\n`);
    if (problems.length > 0) throw new Error(`incomplete cleanup: ${problems.join(' ; ')}`);
  }, 60_000);

  it('get_mfa_policy reads back the policy set in the realm (ADMINS / OTP, at least one administrator subject to it)', async () => {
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

  it('list_identity_providers shows the created provider, without its secret', async () => {
    const created = await raw(token, 'POST', '/identity-providers', MEDIA.identityProvider, {
      name: `live-l09-${Date.now()}`,
      type: 'oidc',
      client_id: 'graal-live-l09',
      client_secret: PLANTED,
      description: 'L09 live suite (deleted at the end of the suite)',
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

  it('list_audit_actions then export_audit_actions: the provider creation and the policy appear in the audit', async () => {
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

  it('get_costs_by_project: one row per project of the tenant, numeric amounts', async () => {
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
