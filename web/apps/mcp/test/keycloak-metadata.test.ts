// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { KC_META_TTL_MS, KeycloakMetadata, KeycloakUnavailable } from '../src/transport/keycloak-metadata.js';

const doc = { issuer: 'https://id.example/realms/r', registration_endpoint: 'https://id.example/reg' };
const reply = (status: number, body?: unknown) =>
  new Response(body === undefined ? null : JSON.stringify(body), { status });

function make(responses: Array<Response | Error>) {
  let clock = 0;
  const urls: string[] = [];
  const f = (async (url: string) => {
    urls.push(url);
    const next = responses.shift();
    if (next instanceof Error) throw next;
    return next ?? reply(500);
  }) as unknown as typeof fetch;
  const meta = new KeycloakMetadata('http://kc', { fetch: f, now: () => clock });
  return { meta, urls, tick: (ms: number) => (clock += ms) };
}

describe('KeycloakMetadata', () => {
  it('lit le chemin interne, rend le document tel quel et le met en cache', async () => {
    const t = make([reply(200, doc)]);
    expect(await t.meta.get('r')).toEqual(doc);
    expect(await t.meta.get('r')).toEqual(doc);
    expect(t.urls).toEqual(['http://kc/.well-known/oauth-authorization-server/realms/r']);
  });

  it('relit après expiration du cache', async () => {
    const t = make([reply(200, doc), reply(200, doc)]);
    await t.meta.get('r');
    t.tick(KC_META_TTL_MS + 1);
    await t.meta.get('r');
    expect(t.urls).toHaveLength(2);
  });

  it('404 : realm inconnu (undefined)', async () => {
    expect(await make([reply(404)]).meta.get('x')).toBeUndefined();
  });

  it.each([
    ['5xx', reply(503)],
    ['réseau', new Error('ECONNREFUSED')],
    ['corps illisible', new Response('pas du json', { status: 200 })],
    ['sans issuer', reply(200, { foo: 1 })],
  ])('%s : KeycloakUnavailable, jamais mis en cache', async (_n, r) => {
    const t = make([r, reply(200, doc)]);
    await expect(t.meta.get('r')).rejects.toBeInstanceOf(KeycloakUnavailable);
    expect(await t.meta.get('r')).toEqual(doc);
  });
});
