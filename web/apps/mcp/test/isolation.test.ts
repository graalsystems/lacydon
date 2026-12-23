// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { getAccessToken, getCurrentTenant } from '@graal/api';
import { mutatorGlobalsAreUnset } from '../src/api/client.ts';
import { loadConfig, redact } from '../src/config.ts';
import { fake } from '../src/testing/fake-api.ts';
import { connect, msw, testConfig } from './harness.ts';

/**
 * Isolation invariants. The `@graal/api` mutator keeps the tenant and the token in
 * module variables: perfect for a SPA, dangerous for a multi-tenant server. These tests
 * state that the MCP server never uses them — if `@graal/api` changes policy, they break.
 */

beforeAll(() => msw.listen({ onUnhandledRequest: 'error' }));
afterEach(() => msw.resetHandlers());
afterAll(() => msw.close());
beforeEach(() => fake.reset());

describe('isolation de tenant', () => {
  it('the global variables of the mutator stay empty, even after calls', async () => {
    const session = await connect();
    await session.call('list_projects');
    await session.call('run_job', { job_id: 'job_1a7e' });
    expect(getCurrentTenant()).toBe('');
    expect(getAccessToken()).toBeNull();
    expect(mutatorGlobalsAreUnset()).toBe(true);
    await session.close();
  });

  it('the X-Tenant header sent is that of the session, on every request', async () => {
    const seen: string[] = [];
    msw.events.on('request:start', ({ request }) => {
      const tenant = request.headers.get('X-Tenant');
      if (tenant) seen.push(tenant);
    });
    const session = await connect();
    await session.call('list_projects');
    await session.call('list_catalog');
    await session.close();
    msw.events.removeAllListeners();
    expect(seen.length).toBeGreaterThanOrEqual(2);
    expect(new Set(seen)).toEqual(new Set(['energie-demo']));
  });
});

describe('configuration', () => {
  it('refuses to start without a tenant', () => {
    expect(() => loadConfig({} as NodeJS.ProcessEnv)).toThrowError(/No tenant configured/);
  });

  it('accepts the single-tenant form', () => {
    const config = loadConfig({
      GRAAL_MCP_TENANT: 'energie-demo',
      GRAAL_MCP_CLIENT_ID: 'agent-mcp',
      GRAAL_MCP_CLIENT_SECRET: 'x',
    } as NodeJS.ProcessEnv);
    expect(config.defaultTenant).toBe('energie-demo');
    // Without GRAAL_MCP_REALM, the realm is the tenant name (one realm per tenant).
    expect(config.tenants.get('energie-demo')?.realm).toBe('energie-demo');
  });

  it('refuses a GRAAL_MCP_TENANTS that is not JSON', () => {
    expect(() => loadConfig({ GRAAL_MCP_TENANTS: 'not json' } as NodeJS.ProcessEnv)).toThrowError(
      /JSON array/,
    );
  });

  it('the printable form of the configuration contains no secret', () => {
    const printed = JSON.stringify(redact(testConfig()));
    expect(printed).not.toContain('not-a-real-test-secret');
    expect(printed).toContain('"clientSecret":"***"');
  });

  it('the default port of the HTTP transport is neither 5173 nor 4321', () => {
    const config = testConfig();
    expect(config.httpPort).toBe(7332);
  });
});
