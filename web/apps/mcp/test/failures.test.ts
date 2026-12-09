// SPDX-License-Identifier: Apache-2.0
import { afterAll, afterEach, beforeAll, beforeEach, describe, expect, it } from 'vitest';
import { UnknownTenantError } from '../src/config.ts';
import { assertIssuedForRealm, AuthError, TokenProvider } from '../src/auth/token.ts';
import { fake, fakeToken } from '../src/testing/fake-api.ts';
import { connect, FAKE_KEYCLOAK_URL, FAKE_PROJECT, msw, testConfig } from './harness.ts';

/**
 * Les cas d'échec. Ce sont eux qui décident de la crédibilité de l'acte 7 : un agent doit
 * comprendre pourquoi il vient d'être refusé, et le public doit voir la différence entre
 * « la plateforme a dit non » et « la plateforme est tombée ».
 */

beforeAll(() => msw.listen({ onUnhandledRequest: 'error' }));
afterEach(() => msw.resetHandlers());
afterAll(() => msw.close());
beforeEach(() => fake.reset());

describe('tenant', () => {
  it('un tenant inconnu ne peut pas ouvrir de session', async () => {
    await expect(connect(testConfig(), 'collectivite-nord')).rejects.toBeInstanceOf(UnknownTenantError);
  });

  it("le message d'un tenant inconnu nomme les tenants configurés, sans secret", async () => {
    const error = await connect(testConfig(), 'inexistant').then(
      () => undefined,
      (cause: unknown) => cause as UnknownTenantError,
    );
    expect(error?.message).toContain('energie-demo');
    expect(error?.message).not.toContain('secret');
  });

  it('avec plusieurs tenants configurés et aucun demandé, la session est refusée', async () => {
    const config = testConfig({
      GRAAL_MCP_TENANTS: JSON.stringify([
        { tenant: 'a', realm: 'a', clientId: 'x', clientSecret: 'y' },
        { tenant: 'b', realm: 'b', clientId: 'x', clientSecret: 'y' },
      ]),
    });
    await expect(connect(config)).rejects.toBeInstanceOf(UnknownTenantError);
  });
});

describe('jeton', () => {
  it('des identifiants faux rendent une erreur lisible, pas une pile d’appels', async () => {
    const harness = await connect(testConfig({ GRAAL_MCP_CLIENT_SECRET_OVERRIDE: '' }));
    await harness.close();

    const bad = testConfig({
      GRAAL_MCP_TENANTS: JSON.stringify([
        { tenant: 'energie-demo', realm: 'energie-demo', clientId: 'agent-mcp', clientSecret: 'mauvais' },
      ]),
    });
    const session = await connect(bad);
    const { payload, isError } = await session.call('list_projects');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('auth_error');
    expect(payload.status).toBe(401);
    expect(payload.message).toContain("n'a pas obtenu de jeton");
    expect(JSON.stringify(payload)).not.toContain('mauvais');
    await session.close();
  });

  it('Keycloak injoignable est signalé comme tel', async () => {
    fake.breakKeycloak();
    const session = await connect();
    const { payload, isError } = await session.call('list_projects');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('auth_error');
    expect(payload.status).toBe(503);
    await session.close();
  });

  it('un jeton émis par un autre realm est refusé avant tout appel API', () => {
    const token = fakeToken(FAKE_KEYCLOAK_URL, 'collectivite-nord', 'agent-mcp');
    expect(() =>
      assertIssuedForRealm(
        token,
        { tenant: 'energie-demo', realm: 'energie-demo', clientId: 'a', clientSecret: 'b' },
        FAKE_KEYCLOAK_URL,
      ),
    ).toThrowError(/ne doit jamais sortir de son tenant/);
  });

  it('le jeton est mis en cache : un second outil ne redemande pas de jeton', async () => {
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

  it('AuthError ne transporte jamais le secret client', () => {
    const error = new AuthError('energie-demo', 'refusé', 401, 'invalid_client');
    expect(JSON.stringify(error.message + String(error.detail))).not.toContain('secret-de-test');
  });
});

describe('501 feature_disabled', () => {
  it('est rendu comme une réponse légitime, pas comme une panne', async () => {
    fake.disable('getCosts');
    const session = await connect();
    const { payload, isError } = await session.call('get_costs');
    expect(isError).toBe(true);
    expect(payload.kind).toBe('feature_disabled');
    expect(payload.status).toBe(501);
    expect(payload.code).toBe('feature_disabled');
    // Le message et l'indice du contrat remontent tels quels — on ne les réécrit pas.
    expect(payload.message).toContain('désactivée sur cette installation');
    expect(payload.hint).toBe('Le contrat reste stable : 501, jamais 404.');
    await session.close();
  });

  it('se distingue d’un 404 : le contrat ne répond jamais 404 pour une fonction coupée', async () => {
    fake.disable('findJobByJobId');
    const session = await connect();
    const disabled = await session.call('get_job', { job_id: 'job_8f2c' });
    expect(disabled.payload.kind).toBe('feature_disabled');

    fake.enable('findJobByJobId');
    const missing = await session.call('get_job', { job_id: 'job_inconnu' });
    expect(missing.payload.kind).toBe('not_found');
    expect(missing.payload.status).toBe(404);
    await session.close();
  });

  it('coupe aussi une écriture : create_job répond 501 sans rien créer', async () => {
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

describe('révocation (acte 7b)', () => {
  it('après retrait du rôle, le dernier appel de l’agent échoue proprement', async () => {
    const session = await connect();
    const before = await session.call('list_projects');
    expect(before.isError).toBe(false);

    fake.revoke();
    const after = await session.call('run_job', { job_id: 'job_1a7e' });
    expect(after.isError).toBe(true);
    expect(after.payload.kind).toBe('forbidden');
    expect(after.payload.status).toBe(403);
    expect(after.payload.message).toContain("rôle de l'agent a été retiré");
    expect(after.payload.hint).toBe('Gouvernance : acte 7b.');
    await session.close();
  });
});

describe('portée de projet', () => {
  it('une Application limitée à un projet refuse les autres, sans appel réseau', async () => {
    const config = testConfig({
      GRAAL_MCP_TENANTS: JSON.stringify([
        {
          tenant: 'energie-demo',
          realm: 'energie-demo',
          clientId: 'agent-mcp',
          clientSecret: 'secret-de-test-non-reel',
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

    // list_projects ne montre que le projet accordé.
    const projects = await session.call('list_projects');
    expect(projects.payload.projects).toHaveLength(1);
    expect(projects.payload.restricted_to_project).toBe(FAKE_PROJECT);
    await session.close();
  });
});
