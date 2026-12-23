// SPDX-License-Identifier: Apache-2.0
import { afterEach, describe, expect, it, vi } from 'vitest';
import { stubFetch } from '@/test/render';
import { deleteBucketFiles, downloadBucketFile, listBucketFiles, uploadBucketFiles } from './bucket-api';

type Call = [RequestInfo | URL, RequestInit | undefined];
const calls = () => (fetch as unknown as { mock: { calls: Call[] } }).mock.calls;
const header = (call: Call | undefined, name: string) => new Headers(call?.[1]?.headers).get(name);

/**
 * The explorer's headers are not cosmetic: they decide which route the backend router
 * picks (`RestApiConfig.java`, `/buckets/{bucket_id}/data`). See `bucket-api.ts`.
 */
describe('buckets — explorer requests', () => {
  afterEach(() => vi.unstubAllGlobals());

  it('list: `path` always sent (required by the contract), the root is written “/”', async () => {
    stubFetch([{ match: /\/data\?/u, body: [] }]);
    await listBucketFiles('bkt_1', '');
    await listBucketFiles('bkt_1', 'raw/eco2mix/');
    expect(String(calls()[0]?.[0])).toMatch(/\/buckets\/bkt_1\/data\?path=%2F$/u);
    expect(String(calls()[1]?.[0])).toMatch(/\/buckets\/bkt_1\/data\?path=raw%2Feco2mix%2F$/u);
  });

  it('download: `Accept: application/octet-stream`, otherwise the listing route answers', async () => {
    stubFetch([{ match: /download/u, body: 'PAR1', contentType: 'application/octet-stream' }]);
    await downloadBucketFile('bkt_1', 'raw/a.csv');
    expect(String(calls()[0]?.[0])).toMatch(/\/buckets\/bkt_1\/data\?download=?&path=raw%2Fa\.csv$/u);
    expect(header(calls()[0], 'Accept')).toBe('application/octet-stream');
  });

  it('upload: multipart, one `filename` part per file, `Accept: */*` (accept(multipart) predicate)', async () => {
    stubFetch([{ match: /\/data\?/u, status: 201, body: '' }]);
    await uploadBucketFiles('bkt_1', 'raw/', [
      new File(['a'], 'a.csv', { type: 'text/csv' }),
      new File(['b'], 'b.csv', { type: 'text/csv' }),
    ]);
    const [url, init] = calls()[0] ?? [];
    expect(String(url)).toMatch(/\?path=raw%2F$/u);
    expect(init?.method).toBe('POST');
    expect(header(calls()[0], 'Accept')).toBe('*/*');
    // The browser sets `multipart/form-data; boundary=…` itself: no forced Content-Type.
    expect(header(calls()[0], 'Content-Type')).toBeNull();
    const body = init?.body as FormData;
    expect(body.getAll('filename').map((file) => (file as File).name)).toEqual(['a.csv', 'b.csv']);
  });

  it('delete: one `path` per object', async () => {
    stubFetch([{ match: /\/data\?/u, status: 202, body: '' }]);
    await deleteBucketFiles('bkt_1', ['raw/a.csv', 'raw/b.csv']);
    expect(String(calls()[0]?.[0])).toMatch(/\?path=raw%2Fa\.csv&path=raw%2Fb\.csv$/u);
    expect(calls()[0]?.[1]?.method).toBe('DELETE');
  });
});
