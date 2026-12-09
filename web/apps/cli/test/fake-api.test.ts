// SPDX-License-Identifier: Apache-2.0
import { generateKeyPairSync } from 'node:crypto';
import { afterEach, describe, expect, it } from 'vitest';
import { type FakeApi, normalise, startFakeApi } from './support/fake-api.ts';

/**
 * Le faux graal-api sert de banc RÉEL (`scripts/live-proof.sh`, `dev/smoke/sso-spnego.sh --kinit`) : le principal qu'il
 * rend doit être celui de graal-api, `KerberosUserSso.normalise(preferred_username)` de l'utilisateur AUTHENTIFIÉ
 * (`ManagedKdcManager#candidateName`). Mêmes cas que `ManagedKdcSsoUsersTest#names` (backend).
 */
describe('normalise (port de KerberosUserSso.normalise)', () => {
  it('rend le nom de ManagedKdcSsoUsersTest#names', () => {
    expect(normalise('Alice')).toBe('alice');
    expect(normalise('  Élodie.Müller ')).toBe('elodie.muller');
    expect(normalise('alice@acme.fr')).toBe('alice-acme.fr');
    expect(normalise('éloïse.roux')).toBe('eloise.roux');
    expect(normalise('bob.martin')).toBe('bob.martin');
  });

  it('refuse ce que refuse la règle Java', () => {
    for (const refused of [
      '',
      '   ',
      '1alice',
      '-alice',
      'a'.repeat(65),
      'krbtgt',
      'kadmin',
      '日本',
      'jean pierre',
      'a@b@c',
      'alice+x',
      'alice/admin',
    ]) {
      expect(normalise(refused), refused).toBeUndefined();
    }
    expect(normalise(undefined)).toBeUndefined();
  });

  it('ne retire que ce que retire String#trim de Java (≤ U+0020)', () => {
    expect(normalise('\talice\n')).toBe('alice');
    expect(normalise(' alice')).toBeUndefined();
  });
});

describe('principal rendu par le faux graal-api', () => {
  const servers: FakeApi[] = [];
  afterEach(async () => {
    await Promise.all(servers.splice(0).map((s) => s.close()));
  });

  /** Un jeton du faux fournisseur pour `username`, par le device flow (deux sondages : le premier est « pending »). */
  async function token(api: FakeApi): Promise<string> {
    const base = `${api.oidcBaseUrl}/realms/${api.options.realm}/protocol/openid-connect`;
    const device = (await (
      await fetch(`${base}/auth/device`, {
        method: 'POST',
        body: new URLSearchParams({ client_id: 'graal-cli' }),
      })
    ).json()) as { device_code: string };
    const poll = () =>
      fetch(`${base}/token`, {
        method: 'POST',
        body: new URLSearchParams({
          grant_type: 'urn:ietf:params:oauth:grant-type:device_code',
          client_id: 'graal-cli',
          device_code: device.device_code,
        }),
      });
    await poll();
    return ((await (await poll()).json()) as { access_token: string }).access_token;
  }

  const get = (api: FakeApi, access: string) =>
    fetch(`${api.url}/api/v1/kerberos/kdc/me/client-config`, {
      headers: { Authorization: `Bearer ${access}`, 'X-Tenant': api.options.tenant },
    });

  it('dérive le principal du preferred_username du jeton (accents retirés), et le certificat porte ce nom', async () => {
    const api = await startFakeApi({ username: 'Éloïse.Roux', kerberosRealm: 'GERE.GRAAL.TEST' });
    servers.push(api);
    const access = await token(api);
    const config = (await (await get(api, access)).json()) as { principal: string };
    expect(config.principal).toBe('eloise.roux@GERE.GRAAL.TEST');
    const { publicKey } = generateKeyPairSync('ec', { namedCurve: 'prime256v1' });
    const issued = await fetch(`${api.url}/api/v1/kerberos/kdc/me/certificate`, {
      method: 'POST',
      headers: {
        Authorization: `Bearer ${access}`,
        'X-Tenant': api.options.tenant,
        'Content-Type': 'application/json',
      },
      body: JSON.stringify({ public_key: publicKey.export({ type: 'spki', format: 'pem' }) }),
    });
    expect(((await issued.json()) as { principal: string }).principal).toBe('eloise.roux@GERE.GRAAL.TEST');
  });

  it('un preferred_username sans principal possible : 400 KERBEROS_USER_NAME_INVALID, comme graal-api', async () => {
    const api = await startFakeApi({ username: 'jean pierre' });
    servers.push(api);
    const response = await get(api, await token(api));
    expect(response.status).toBe(400);
    expect(((await response.json()) as { code: string }).code).toBe('KERBEROS_USER_NAME_INVALID');
  });
});
