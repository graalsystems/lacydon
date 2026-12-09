// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { getAccessToken, getCurrentTenant } from '@graal/api';
import { mutatorGlobalsAreUnset } from '../src/api/client.ts';
import { loadConfig, redact } from '../src/config.ts';
import { fake } from '../src/testing/fake-api.ts';
import { connect, msw, testConfig } from './harness.ts';

/**
 * Invariants d'isolation. Le mutator de `@graal/api` garde le tenant et le jeton dans des
 * variables de module : parfait pour une SPA, dangereux pour un serveur multi-tenant. Ces tests
 * disent que le serveur MCP ne s'en sert jamais — si `@graal/api` change de politique, ils cassent.
 */

beforeAll(() => msw.listen({ onUnhandledRequest: 'error' }));
afterEach(() => msw.resetHandlers());
afterAll(() => msw.close());
beforeEach(() => fake.reset());

describe('isolation de tenant', () => {
  it('les variables globales du mutator restent vides, même après des appels', async () => {
    const session = await connect();
    await session.call('list_projects');
    await session.call('run_job', { job_id: 'job_1a7e' });
    expect(getCurrentTenant()).toBe('');
    expect(getAccessToken()).toBeNull();
    expect(mutatorGlobalsAreUnset()).toBe(true);
    await session.close();
  });

  it('l’en-tête X-Tenant envoyé est celui de la session, sur chaque requête', async () => {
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
  it('refuse de démarrer sans tenant', () => {
    expect(() => loadConfig({} as NodeJS.ProcessEnv)).toThrowError(/Aucun tenant configuré/);
  });

  it('accepte la forme mono-tenant', () => {
    const config = loadConfig({
      GRAAL_MCP_TENANT: 'energie-demo',
      GRAAL_MCP_CLIENT_ID: 'agent-mcp',
      GRAAL_MCP_CLIENT_SECRET: 'x',
    } as NodeJS.ProcessEnv);
    expect(config.defaultTenant).toBe('energie-demo');
    // Sans GRAAL_MCP_REALM, le realm vaut le nom du tenant (un realm par tenant).
    expect(config.tenants.get('energie-demo')?.realm).toBe('energie-demo');
  });

  it('refuse un GRAAL_MCP_TENANTS qui n’est pas du JSON', () => {
    expect(() => loadConfig({ GRAAL_MCP_TENANTS: 'pas du json' } as NodeJS.ProcessEnv)).toThrowError(
      /tableau JSON/,
    );
  });

  it('la forme imprimable de la configuration ne contient aucun secret', () => {
    const printed = JSON.stringify(redact(testConfig()));
    expect(printed).not.toContain('secret-de-test-non-reel');
    expect(printed).toContain('"clientSecret":"***"');
  });

  it('le port par défaut du transport HTTP n’est ni 5173 ni 4321', () => {
    const config = testConfig();
    expect(config.httpPort).toBe(7332);
  });
});
