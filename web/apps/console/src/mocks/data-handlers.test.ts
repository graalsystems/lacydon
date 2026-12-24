// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { resetDataDb } from './data-db';
import { acceptsMedia, dataHandlers } from './data-handlers';

/**
 * The mock reproduces two predicates of the backend router that decide which route is reached
 * (`RestApiConfig.java`, `/buckets/{bucket_id}/data`): if it did not reproduce them, a client
 * sending the wrong `Accept` would pass the smoke tests and break for real.
 */
const ORIGIN = 'http://localhost:3000';
const request = (path: string, init: RequestInit = {}) =>
  new Request(`${ORIGIN}/api/v1${path}`, {
    ...init,
    headers: { 'X-Tenant': 'energie-demo', ...init.headers },
  });

describe('Data mocks — backend router predicates', () => {
  beforeEach(() => resetDataDb());

  it('`MimeType.isCompatibleWith`: wildcards, +json suffix, empty Accept = */*', () => {
    const file = 'application/vnd.graal.systems.v1.file+json';
    expect(acceptsMedia('*/*', file)).toBe(true);
    expect(acceptsMedia(null, file)).toBe(true);
    expect(acceptsMedia('application/*+json', file)).toBe(true);
    expect(acceptsMedia('application/octet-stream', file)).toBe(false);
    expect(acceptsMedia('text/html, application/xml;q=0.9', 'multipart/form-data')).toBe(false);
    expect(acceptsMedia('multipart/*', 'multipart/form-data')).toBe(true);
  });

  it('`?download&path=` with an Accept compatible with file+json LISTS instead of downloading', async () => {
    const query = `/buckets/bkt_energie_demo/data?download&path=${encodeURIComponent('README.md')}`;
    const listing = await getResponse(dataHandlers(), request(query, { headers: { Accept: '*/*' } }));
    expect(listing?.headers.get('Content-Type')).toContain('file+json');
    const download = await getResponse(
      dataHandlers(),
      request(query, { headers: { Accept: 'application/octet-stream' } }),
    );
    expect(download?.headers.get('Content-Type')).toBe('application/octet-stream');
  });

  it('an Azure bucket: account key OR service principal, like `BucketManager#checkAzureDeclaration`', async () => {
    const declare = (uri: Record<string, string>) =>
      getResponse(
        dataHandlers(),
        request('/buckets', {
          method: 'POST',
          headers: { 'Content-Type': 'application/vnd.graal.systems.v1.bucket+json' },
          body: JSON.stringify({ name: 'measurements-azure', uri: { type: 'azure', ...uri } }),
        }),
      );
    const path = 'https://exampleaccount.blob.core.windows.net/graal-proof';
    const principal = { tenant_id: 't', client_id: 'c', client_secret: 's' };
    expect((await declare({ path, account_key: 'Y2xl' }))?.status).toBe(201);
    expect((await declare({ path, ...principal }))?.status).toBe(201);
    const both = await declare({ path, account_key: 'Y2xl', ...principal });
    expect(both?.status).toBe(400);
    expect(await both?.json()).toMatchObject({ code: 'BUCKET_INVALID' });
    expect((await declare({ path, client_secret: 's' }))?.status).toBe(400);
    expect((await declare({ path: 's3://graal-proof', account_key: 'Y2xl' }))?.status).toBe(400);
  });

  it('an upload without a multipart-compatible Accept does not find the route (404)', async () => {
    const body =
      '--b\r\nContent-Disposition: form-data; name="filename"; filename="x.txt"\r\n\r\nx\r\n--b--\r\n';
    const init = (accept: string): RequestInit => ({
      method: 'POST',
      headers: { Accept: accept, 'Content-Type': 'multipart/form-data; boundary=b' },
      body,
    });
    const refused = await getResponse(
      dataHandlers(),
      request('/buckets/bkt_energie_demo/data?path=raw%2F', init('application/*+json')),
    );
    expect(refused?.status).toBe(404);
    const accepted = await getResponse(
      dataHandlers(),
      request('/buckets/bkt_energie_demo/data?path=raw%2F', init('*/*')),
    );
    expect(accepted?.status).toBe(201);
    const listing = await getResponse(
      dataHandlers(),
      request('/buckets/bkt_energie_demo/data?path=raw%2F', { headers: { Accept: 'application/*+json' } }),
    );
    expect(((await listing?.json()) as { name: string }[]).map((entry) => entry.name)).toContain('x.txt');
  });

  it('a folder reads like `listObjectsV2` with a delimiter: objects, then common prefixes', async () => {
    const response = await getResponse(
      dataHandlers(),
      request('/buckets/bkt_energie_demo/data?path=%2F', { headers: { Accept: 'application/*+json' } }),
    );
    const entries = (await response?.json()) as { directory: boolean; name: string; path: string }[];
    expect(entries.map((entry) => `${entry.directory ? 'd' : 'f'}:${entry.name}`)).toEqual([
      'f:README.md',
      'd:raw/',
      'd:curated/',
      'd:reports/',
    ]);
  });
});
