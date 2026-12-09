// SPDX-License-Identifier: Apache-2.0
import { getResponse } from 'msw';
import { beforeEach, describe, expect, it } from 'vitest';
import { resetDataDb } from './data-db';
import { acceptsMedia, dataHandlers } from './data-handlers';

/**
 * Le mock reproduit deux prédicats du routeur backend qui décident de la route atteinte
 * (`RestApiConfig.java`, `/buckets/{bucket_id}/data`) : s'il ne les reproduisait pas, un client
 * qui envoie le mauvais `Accept` passerait les smokes et casserait en vrai.

 */
const ORIGIN = 'http://localhost:3000';
const request = (path: string, init: RequestInit = {}) =>
  new Request(`${ORIGIN}/api/v1${path}`, {
    ...init,
    headers: { 'X-Tenant': 'energie-demo', ...init.headers },
  });

describe('mocks Données — prédicats du routeur backend', () => {
  beforeEach(() => resetDataDb());

  it('`MimeType.isCompatibleWith` : jokers, suffixe +json, Accept vide = */*', () => {
    const file = 'application/vnd.graal.systems.v1.file+json';
    expect(acceptsMedia('*/*', file)).toBe(true);
    expect(acceptsMedia(null, file)).toBe(true);
    expect(acceptsMedia('application/*+json', file)).toBe(true);
    expect(acceptsMedia('application/octet-stream', file)).toBe(false);
    expect(acceptsMedia('text/html, application/xml;q=0.9', 'multipart/form-data')).toBe(false);
    expect(acceptsMedia('multipart/*', 'multipart/form-data')).toBe(true);
  });

  it('`?download&path=` avec un Accept compatible file+json LISTE au lieu de télécharger', async () => {
    const query = `/buckets/bkt_energie_demo/data?download&path=${encodeURIComponent('LISEZMOI.md')}`;
    const listing = await getResponse(dataHandlers(), request(query, { headers: { Accept: '*/*' } }));
    expect(listing?.headers.get('Content-Type')).toContain('file+json');
    const download = await getResponse(
      dataHandlers(),
      request(query, { headers: { Accept: 'application/octet-stream' } }),
    );
    expect(download?.headers.get('Content-Type')).toBe('application/octet-stream');
  });

  it('un bucket Azure : clé du compte OU principal de service, comme `BucketManager#checkAzureDeclaration`', async () => {
    const declare = (uri: Record<string, string>) =>
      getResponse(
        dataHandlers(),
        request('/buckets', {
          method: 'POST',
          headers: { 'Content-Type': 'application/vnd.graal.systems.v1.bucket+json' },
          body: JSON.stringify({ name: 'mesures-azure', uri: { type: 'azure', ...uri } }),
        }),
      );
    const path = 'https://compteexemple.blob.core.windows.net/graal-preuve';
    const principal = { tenant_id: 't', client_id: 'c', client_secret: 's' };
    expect((await declare({ path, account_key: 'Y2xl' }))?.status).toBe(201);
    expect((await declare({ path, ...principal }))?.status).toBe(201);
    const both = await declare({ path, account_key: 'Y2xl', ...principal });
    expect(both?.status).toBe(400);
    expect(await both?.json()).toMatchObject({ code: 'BUCKET_INVALID' });
    expect((await declare({ path, client_secret: 's' }))?.status).toBe(400);
    expect((await declare({ path: 's3://graal-preuve', account_key: 'Y2xl' }))?.status).toBe(400);
  });

  it('un dépôt sans Accept compatible multipart ne trouve pas la route (404)', async () => {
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

  it('un dossier se lit comme `listObjectsV2` avec délimiteur : objets, puis préfixes communs', async () => {
    const response = await getResponse(
      dataHandlers(),
      request('/buckets/bkt_energie_demo/data?path=%2F', { headers: { Accept: 'application/*+json' } }),
    );
    const entries = (await response?.json()) as { directory: boolean; name: string; path: string }[];
    expect(entries.map((entry) => `${entry.directory ? 'd' : 'f'}:${entry.name}`)).toEqual([
      'f:LISEZMOI.md',
      'd:raw/',
      'd:curated/',
      'd:rapports/',
    ]);
  });
});
