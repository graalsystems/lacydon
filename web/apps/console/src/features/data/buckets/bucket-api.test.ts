// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import { stubFetch } from '@/test/render';
import { deleteBucketFiles, downloadBucketFile, listBucketFiles, uploadBucketFiles } from './bucket-api';

type Call = [RequestInfo | URL, RequestInit | undefined];
const calls = () => (fetch as unknown as { mock: { calls: Call[] } }).mock.calls;
const header = (call: Call | undefined, name: string) => new Headers(call?.[1]?.headers).get(name);

/**
 * Les en-têtes de l'explorateur ne sont pas cosmétiques : ils décident de la route que le routeur
 * backend choisit (`RestApiConfig.java`, `/buckets/{bucket_id}/data`). Voir `bucket-api.ts`.
 */
describe('buckets — requêtes de l’explorateur', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('lister : `path` toujours envoyé (requis au contrat), la racine s’écrit « / »', async () => {
    stubFetch([{ match: /\/data\?/u, body: [] }]);
    await listBucketFiles('bkt_1', '');
    await listBucketFiles('bkt_1', 'raw/eco2mix/');
    expect(String(calls()[0]?.[0])).toMatch(/\/buckets\/bkt_1\/data\?path=%2F$/u);
    expect(String(calls()[1]?.[0])).toMatch(/\/buckets\/bkt_1\/data\?path=raw%2Feco2mix%2F$/u);
  });

  it('télécharger : `Accept: application/octet-stream`, sinon la route de listing répond', async () => {
    stubFetch([{ match: /download/u, body: 'PAR1', contentType: 'application/octet-stream' }]);
    await downloadBucketFile('bkt_1', 'raw/a.csv');
    expect(String(calls()[0]?.[0])).toMatch(/\/buckets\/bkt_1\/data\?download=?&path=raw%2Fa\.csv$/u);
    expect(header(calls()[0], 'Accept')).toBe('application/octet-stream');
  });

  it('déposer : multipart, une pièce `filename` par fichier, `Accept: */*` (prédicat accept(multipart))', async () => {
    stubFetch([{ match: /\/data\?/u, status: 201, body: '' }]);
    await uploadBucketFiles('bkt_1', 'raw/', [
      new File(['a'], 'a.csv', { type: 'text/csv' }),
      new File(['b'], 'b.csv', { type: 'text/csv' }),
    ]);
    const [url, init] = calls()[0] ?? [];
    expect(String(url)).toMatch(/\?path=raw%2F$/u);
    expect(init?.method).toBe('POST');
    expect(header(calls()[0], 'Accept')).toBe('*/*');
    // Le navigateur pose lui-même `multipart/form-data; boundary=…` : aucun Content-Type forcé.
    expect(header(calls()[0], 'Content-Type')).toBeNull();
    const body = init?.body as FormData;
    expect(body.getAll('filename').map((file) => (file as File).name)).toEqual(['a.csv', 'b.csv']);
  });

  it('supprimer : un `path` par objet', async () => {
    stubFetch([{ match: /\/data\?/u, status: 202, body: '' }]);
    await deleteBucketFiles('bkt_1', ['raw/a.csv', 'raw/b.csv']);
    expect(String(calls()[0]?.[0])).toMatch(/\?path=raw%2Fa\.csv&path=raw%2Fb\.csv$/u);
    expect(calls()[0]?.[1]?.method).toBe('DELETE');
  });
});
