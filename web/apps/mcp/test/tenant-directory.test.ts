// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import {
  NEGATIVE_TTL_MS,
  POSITIVE_TTL_MS,
  TenantDirectory,
  TenantDirectoryUnavailable,
} from '../src/transport/tenant-directory.ts';

const reply = (status: number, body: unknown = {}) =>
  new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });

function directory(handler: (url: string) => Response | Promise<Response>) {
  const calls: string[] = [];
  let now = 1_000_000;
  const dir = new TenantDirectory('http://api.test/api/v1', 'graal-ui', {
    fetch: ((url: string) => {
      calls.push(url);
      return Promise.resolve(handler(url));
    }) as unknown as typeof fetch,
    now: () => now,
  });
  return { dir, calls, advance: (ms: number) => (now += ms) };
}

describe('TenantDirectory', () => {
  it('cherche le realm par attribute=realm et rend un tenant sans secret', async () => {
    const { dir, calls } = directory(() => reply(200, { id: 'graal-admin', realm: 'admin' }));
    const tenant = await dir.find('graal-admin');
    expect(tenant).toEqual({ tenant: 'graal-admin', realm: 'admin', clientId: 'graal-ui' });
    expect(calls).toEqual(['http://api.test/api/v1/tenants/graal-admin?attribute=realm']);
  });

  it('le cache positif dure 5 minutes, puis la recherche est refaite', async () => {
    const { dir, calls, advance } = directory(() => reply(200, { id: 't1', realm: 'r1' }));
    await dir.find('t1');
    advance(POSITIVE_TTL_MS - 1);
    await dir.find('t1');
    expect(calls).toHaveLength(1);
    advance(2);
    await dir.find('t1');
    expect(calls).toHaveLength(2);
  });

  it('le cache négatif est court', async () => {
    const { dir, calls, advance } = directory(() => reply(404));
    expect(await dir.find('t1')).toBeUndefined();
    expect(await dir.find('t1')).toBeUndefined();
    expect(calls).toHaveLength(1);
    advance(NEGATIVE_TTL_MS + 1);
    await dir.find('t1');
    expect(calls).toHaveLength(2);
  });

  it('un nom invalide ne part jamais vers l’API', async () => {
    const { dir, calls } = directory(() => reply(200, { id: 'x', realm: 'r' }));
    for (const name of ['', 'A', '-a', 'a/b', 'a?b', '../x', 'a b', 'x'.repeat(64)]) {
      expect(await dir.find(name)).toBeUndefined();
    }
    expect(calls).toHaveLength(0);
  });

  it('une panne ou une réponse inattendue est TenantDirectoryUnavailable, jamais mise en cache', async () => {
    let mode: 'down' | 'html' | 'other' | 'ok' = 'down';
    const { dir, calls } = directory(() => {
      if (mode === 'down') return reply(502);
      if (mode === 'html') return new Response('<html>', { status: 200 });
      if (mode === 'other') return reply(200, { id: 'autre', realm: 'r' });
      return reply(200, { id: 't1', realm: 'r1' });
    });
    for (const m of ['down', 'html', 'other'] as const) {
      mode = m;
      await expect(dir.find('t1')).rejects.toBeInstanceOf(TenantDirectoryUnavailable);
    }
    mode = 'ok';
    expect((await dir.find('t1'))?.realm).toBe('r1');
    expect(calls).toHaveLength(4);
  });

  it('une API injoignable (fetch qui échoue) est TenantDirectoryUnavailable', async () => {
    const dir = new TenantDirectory('http://api.test', 'graal-ui', {
      fetch: (() => Promise.reject(new Error('ECONNREFUSED 10.0.0.1'))) as unknown as typeof fetch,
    });
    await expect(dir.find('t1')).rejects.toThrow('graal-api injoignable');
  });

  it('findByRealm retrouve le tenant d’un realm <tenant>-<uuid>, et refuse un realm qui n’est pas le sien', async () => {
    const uuid = '11111111-2222-3333-4444-555555555555';
    const { dir } = directory((url) =>
      url.includes('/tenants/acme?') ? reply(200, { id: 'acme', realm: `acme-${uuid}` }) : reply(404),
    );
    expect(await dir.findByRealm(`acme-${uuid}`)).toEqual({
      tenant: 'acme',
      realm: `acme-${uuid}`,
      clientId: 'graal-ui',
    });
    expect(await dir.findByRealm(`acme-99999999-2222-3333-4444-555555555555`)).toBeUndefined();
    expect(await dir.findByRealm('master')).toBeUndefined();
  });
});
