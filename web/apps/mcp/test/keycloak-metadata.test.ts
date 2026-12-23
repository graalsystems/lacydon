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
  it('reads the internal path, returns the document as is and caches it', async () => {
    const t = make([reply(200, doc)]);
    expect(await t.meta.get('r')).toEqual(doc);
    expect(await t.meta.get('r')).toEqual(doc);
    expect(t.urls).toEqual(['http://kc/.well-known/oauth-authorization-server/realms/r']);
  });

  it('reads again after the cache expires', async () => {
    const t = make([reply(200, doc), reply(200, doc)]);
    await t.meta.get('r');
    t.tick(KC_META_TTL_MS + 1);
    await t.meta.get('r');
    expect(t.urls).toHaveLength(2);
  });

  it('404 : realm unknown (undefined)', async () => {
    expect(await make([reply(404)]).meta.get('x')).toBeUndefined();
  });

  it.each([
    ['5xx', reply(503)],
    ['network', new Error('ECONNREFUSED')],
    ['unreadable body', new Response('not json', { status: 200 })],
    ['without issuer', reply(200, { foo: 1 })],
  ])('%s: KeycloakUnavailable, never cached', async (_n, r) => {
    const t = make([r, reply(200, doc)]);
    await expect(t.meta.get('r')).rejects.toBeInstanceOf(KeycloakUnavailable);
    expect(await t.meta.get('r')).toEqual(doc);
  });
});
