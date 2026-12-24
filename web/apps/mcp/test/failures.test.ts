// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { UnknownTenantError } from '../src/config.ts';
import { assertIssuedForRealm, AuthError, TokenProvider } from '../src/auth/token.ts';
import { fake, fakeToken } from '../src/testing/fake-api.ts';
import { connect, FAKE_KEYCLOAK_URL, FAKE_PROJECT, msw, testConfig } from './harness.ts';

/**
 * The failure cases. They are what decides the credibility of act 7: an agent must
 * understand why it has just been refused, and the audience must see the difference between
 * "the platform said no" and "the platform went down".
 */

beforeAll(() => msw.listen({ onUnhandledRequest: 'error' }));
afterEach(() => msw.resetHandlers());
afterAll(() => msw.close());
beforeEach(() => fake.reset());

describe('tenant', () => {
  it('an unknown tenant cannot open a session', async () => {
    await expect(connect(testConfig(), 'northern-council')).rejects.toBeInstanceOf(UnknownTenantError);
  });

  it('an unknown tenant’s message names the configured tenants, without a secret', async () => {
    const error = await connect(testConfig(), 'missing').then(
      () => undefined,
      (cause: unknown) => cause as UnknownTenantError,
    );
    expect(error?.message).toContain('energie-demo');
    expect(error?.message).not.toContain('secret');
  });

  it('with several tenants configured and none requested, the session is refused', async () => {
    const config = testConfig({
      GRAAL_MCP_TENANTS: JSON.stringify([
        { tenant: 'a', realm: 'a', clientId: 'x', clientSecret: 'y' },
        { tenant: 'b', realm: 'b', clientId: 'x', clientSecret: 'y' },
      ]),
    });
    await expect(connect(config)).rejects.toBeInstanceOf(UnknownTenantError);
  });
});

describe('token', () => {
  it('wrong credentials give a readable error, not a stack trace', async () => {
    const harness = await connect(testConfig({ GRAAL_MCP_CLIENT_SECRET_OVERRIDE: '' }));
    await harness.close();

    const bad = testConfig({
      GRAAL_MCP_TENANTS: JSON.stringify([
        { tenant: 'energie-demo', realm: 'energie-demo', clientId: 'agent-mcp', clientSecret: 'bad' },
      ]),
    });
    const session = await connect(bad);
    const { payload, isError } = await session.call('list_projects');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('auth_error');
    expect(payload.status).toBe(401);
    expect(payload.message).toContain('did not obtain a token');
    expect(JSON.stringify(payload)).not.toContain('bad');
    await session.close();
  });

  it('unreachable Keycloak is reported as such', async () => {
    fake.breakKeycloak();
    const session = await connect();
    const { payload, isError } = await session.call('list_projects');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('auth_error');
    expect(payload.status).toBe(503);
    await session.close();
  });

  it('a token issued by another realm is refused before any API call', () => {
    const token = fakeToken(FAKE_KEYCLOAK_URL, 'northern-council', 'agent-mcp');
    expect(() =>
      assertIssuedForRealm(
        token,
        { tenant: 'energie-demo', realm: 'energie-demo', clientId: 'a', clientSecret: 'b' },
        FAKE_KEYCLOAK_URL,
      ),
    ).toThrowError(/must never leave its tenant/);
  });

  it('the token is cached: a second tool does not ask for a token again', async () => {
    let calls = 0;
    const config = testConfig();
    const tokens = new TokenProvider(config, async (input, init) => {
      calls += 1;
      return fetch(input as string, init);
    });
    const tenant = config.tenants.get('energie-demo')!;
    await tokens.accessToken(tenant);
    await tokens.accessToken(tenant);
    expect(calls).toBe(1);
    tokens.invalidate('energie-demo');
    await tokens.accessToken(tenant);
    expect(calls).toBe(2);
  });

  it('AuthError never carries the client secret', () => {
    const error = new AuthError('energie-demo', 'refused', 401, 'invalid_client');
    expect(JSON.stringify(error.message + String(error.detail))).not.toContain('test-secret');
  });
});

describe('501 feature_disabled', () => {
  it('is returned as a legitimate answer, not as an outage', async () => {
    fake.disable('getCosts');
    const session = await connect();
    const { payload, isError } = await session.call('get_costs');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('feature_disabled');
    expect(payload.status).toBe(501);
    expect(payload.code).toBe('feature_disabled');
    // The contract's message and hint are passed up as is — we do not rewrite them.
    expect(payload.message).toContain('disabled on this installation');
    expect(payload.hint).toBe('The contract remains stable: 501, never 404.');
    await session.close();
  });

  it('differs from a 404: the contract never answers 404 for a disabled feature', async () => {
    fake.disable('findJobByJobId');
    const session = await connect();
    const disabled = await session.call('get_job', { job_id: 'job_8f2c' });
    expect(disabled.payload.kind).toBe('feature_disabled');

    fake.enable('findJobByJobId');
    const missing = await session.call('get_job', { job_id: 'job_unknown' });
    expect(missing.payload.kind).toBe('not_found');
    expect(missing.payload.status).toBe(404);
    await session.close();
  });

  it('also disables a write: create_job answers 501 without creating anything', async () => {
    fake.disable('createJobForProject');
    const session = await connect();
    const { payload, isError } = await session.call('create_job', {
      project_id: FAKE_PROJECT,
      name: 'agregat',
      type: 'bash',
      lines: ['echo ok'],
    });
    expect(isError).toBe(true);
    expect(payload.kind).toBe('feature_disabled');
    expect(fake.notifications()).toHaveLength(0);
    await session.close();
  });
});

describe('revocation (act 7b)', () => {
  it('after the role is removed, the agent’s last call fails cleanly', async () => {
    const session = await connect();
    const before = await session.call('list_projects');
    expect(before.isError).toBe(false);

    fake.revoke();
    const after = await session.call('run_job', { job_id: 'job_1a7e' });
    expect(after.isError).toBe(true);
    expect(after.payload.kind).toBe('forbidden');
    expect(after.payload.status).toBe(403);
    expect(after.payload.message).toContain('agent’s role was removed');
    expect(after.payload.hint).toBe('Governance: act 7b.');
    await session.close();
  });
});

describe('project scope', () => {
  it('an Application limited to one project refuses the others, without a network call', async () => {
    const config = testConfig({
      GRAAL_MCP_TENANTS: JSON.stringify([
        {
          tenant: 'energie-demo',
          realm: 'energie-demo',
          clientId: 'agent-mcp',
          clientSecret: 'not-a-real-test-secret',
          projectId: FAKE_PROJECT,
        },
      ]),
    });
    const session = await connect(config);

    const allowed = await session.call('list_jobs', { project_id: FAKE_PROJECT });
    expect(allowed.isError).toBe(false);

    const refused = await session.call('list_jobs', { project_id: 'prj_meteo' });
    expect(refused.isError).toBe(true);
    expect(refused.payload.kind).toBe('out_of_scope');

    // list_projects shows only the granted project.
    const projects = await session.call('list_projects');
    expect(projects.payload.projects).toHaveLength(1);
    expect(projects.payload.restricted_to_project).toBe(FAKE_PROJECT);
    await session.close();
  });
});
