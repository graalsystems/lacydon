// SPDX-License-Identifier: Apache-2.0
import { ApiError, setAccessToken, setCurrentTenant } from '@graal/api';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { makePdf, previewContent } from '@/mocks/file-preview-fixtures';
import { readCapped, downloadUrl, type DownloadSource } from './capped-read';
import { loadPreview } from './load-preview';
import { detectPreviewFormat, PREVIEW_LIMITS } from './preview-kind';

const SOURCE: DownloadSource = {
  url: '/buckets/bkt_1/data?download',
  params: { path: 'raw/a b.csv' },
  headers: { Accept: 'application/octet-stream' },
};

/**
 * A `fetch` that serves `content` in chunks of `chunk` bytes and COUNTS what it actually sent:
 * this counter is what proves that the read stops at the cap, instead of pulling everything.
 */
function streamingFetch(content: Uint8Array, chunk = 64 * 1024, status = 200) {
  const sent = { bytes: 0, cancelled: false };
  const calls: { url: string; init: RequestInit | undefined }[] = [];
  const impl = vi.fn(async (url: RequestInfo | URL, init?: RequestInit) => {
    calls.push({ url: String(url), init });
    let offset = 0;
    const body = new ReadableStream<Uint8Array>({
      pull(controller) {
        if (offset >= content.length) return controller.close();
        const part = content.slice(offset, offset + chunk);
        offset += part.length;
        sent.bytes += part.length;
        controller.enqueue(part);
      },
      cancel() {
        sent.cancelled = true;
      },
    });
    return new Response(status === 200 ? body : JSON.stringify({ code: 'FILE_NOT_FOUND' }), {
      status,
      headers: { 'Content-Type': status === 200 ? 'application/octet-stream' : 'application/json' },
    });
  });
  return { impl: impl as unknown as typeof fetch, sent, calls };
}

describe('capped read', () => {
  afterEach(() => {
    setAccessToken(null);
    setCurrentTenant('');
  });

  it('same request as Download: `?download&path=`, Accept octet-stream, X-Tenant and token from the mutator', async () => {
    setCurrentTenant('energie-demo');
    setAccessToken('test-token');
    const { impl, calls } = streamingFetch(new TextEncoder().encode('a;b\n'));
    await readCapped(SOURCE, 1024, { fetchImpl: impl });
    expect(calls[0]?.url).toMatch(/\/buckets\/bkt_1\/data\?download&path=raw%2Fa\+b\.csv$/u);
    const headers = new Headers(calls[0]?.init?.headers);
    expect(headers.get('Accept')).toBe('application/octet-stream');
    expect(headers.get('X-Tenant')).toBe('energie-demo');
    expect(headers.get('Authorization')).toBe('Bearer test-token');
    expect(downloadUrl({ url: '/libraries/abc' })).toMatch(/\/libraries\/abc$/u);
  });

  it('an 8 MiB object: only ~cap bytes are pulled, then the read is aborted', async () => {
    const big = new Uint8Array(8 * 1024 * 1024).fill(0x61);
    const { impl, sent } = streamingFetch(big);
    const read = await readCapped(SOURCE, 100_000, { fetchImpl: impl });
    expect(read.truncated).toBe(true);
    expect(read.bytes.length).toBe(100_000);
    expect(sent.cancelled).toBe(true);
    // At most one chunk ahead (64 KiB), never the whole object.
    expect(sent.bytes).toBeLessThanOrEqual(100_000 + 2 * 64 * 1024);
  });

  it('a server refusal becomes an ApiError (status and code read by the patterns)', async () => {
    const { impl } = streamingFetch(new Uint8Array(), 1, 404);
    const failure = await readCapped(SOURCE, 10, { fetchImpl: impl }).catch((error: unknown) => error);
    expect(failure).toBeInstanceOf(ApiError);
    expect((failure as ApiError).status).toBe(404);
  });
});

describe('preview — from file to rendering', () => {
  const load = (name: string, content: Uint8Array, size?: number) => {
    const fetched = streamingFetch(content);
    return {
      fetched,
      result: loadPreview({ name, size: size ?? content.length }, detectPreviewFormat(name), SOURCE, {
        fetchImpl: fetched.impl,
      }),
    };
  };

  it('PDF too large: refused BEFORE any download', async () => {
    const { result, fetched } = load('archive.pdf', makePdf(['x']), 48_000_000);
    expect(await result).toEqual({ kind: 'unavailable', reason: 'tooLarge', limit: PREVIEW_LIMITS.pdf });
    expect(fetched.impl).not.toHaveBeenCalled();
  });

  it('unknown size but file too large: the read stops at the cap and refuses', async () => {
    const big = new Uint8Array(PREVIEW_LIMITS.image + 10).fill(1);
    const fetched = streamingFetch(big, 1024 * 1024);
    const result = await loadPreview({ name: 'x.png' }, detectPreviewFormat('x.png'), SOURCE, {
      fetchImpl: fetched.impl,
    });
    expect(result).toMatchObject({ kind: 'unavailable', reason: 'tooLarge' });
    expect(fetched.sent.bytes).toBeLessThan(PREVIEW_LIMITS.image + 2 * 1024 * 1024);
  });

  it('type without preview: no request', async () => {
    const { result, fetched } = load('tools.whl', new Uint8Array([0x50, 0x4b]));
    expect(await result).toEqual({ kind: 'unavailable', reason: 'type' });
    expect(fetched.impl).not.toHaveBeenCalled();
  });

  it('PDF: blob of type application/pdf SET by the console; without the %PDF- signature, refused', async () => {
    const pdf = await load('report.pdf', makePdf(['Bonjour'])).result;
    expect(pdf.kind).toBe('pdf');
    expect(pdf.kind === 'pdf' && pdf.blob.type).toBe('application/pdf');
    const html = await load('trap.pdf', new TextEncoder().encode('<html><script>x()</script>')).result;
    expect(html).toEqual({ kind: 'unavailable', reason: 'invalid' });
  });

  it('image: type taken from the bytes; an SVG renamed to .png is refused', async () => {
    const png = await load('curve.png', previewContent('curve.png')).result;
    expect(png.kind === 'image' && png.blob.type).toBe('image/png');
    const svg = await load('trap.png', new TextEncoder().encode('<svg onload="x()"/>')).result;
    expect(svg).toEqual({ kind: 'unavailable', reason: 'invalid' });
  });

  it('SNAPPY and ZSTD Parquet: schema + first rows, values turned into text', async () => {
    for (const name of ['sample.snappy.parquet', 'sample.zstd.parquet']) {
      const result = await load(name, previewContent(name)).result;
      expect(result.kind).toBe('parquet');
      if (result.kind !== 'parquet') continue;
      expect(result.parquet.totalRows).toBe(240);
      expect(result.parquet.unreadableCodecs).toEqual([]);
      expect(result.parquet.columns.slice(0, 3)).toEqual([
        { name: 'id', type: 'INT64', nullable: true },
        { name: 'date_heure', type: 'TIMESTAMP_MILLIS', nullable: true },
        { name: 'region', type: 'STRING', nullable: true },
      ]);
      expect(result.parquet.rows).toHaveLength(100);
      expect(result.parquet.rows[0]?.slice(0, 3)).toEqual([
        '1000000',
        '2025-01-06T00:00:00.000Z',
        'Auvergne-Rhône-Alpes',
      ]);
    }
  });

  it('corrupted Parquet: “contenu invalide”, not an exception', async () => {
    const broken = new TextEncoder().encode('PAR1 not a parquet at all PAR1');
    expect(await load('broken.parquet', broken).result).toEqual({ kind: 'unavailable', reason: 'invalid' });
  });

  it('indented JSON; CSV as rows; binary disguised as .py refused', async () => {
    const json = await load('stats.json', previewContent('stats.json')).result;
    expect(json).toMatchObject({ kind: 'json', pretty: true, truncated: false });
    expect(json.kind === 'json' && json.text.split('\n').length).toBeGreaterThan(5);
    const csv = await load('regions.csv', previewContent('regions.csv')).result;
    expect(csv).toMatchObject({ kind: 'csv', delimiter: ';', truncated: false, more: false });
    expect(csv.kind === 'csv' && csv.header[1]).toBe('Région');
    expect(csv.kind === 'csv' && csv.rows).toHaveLength(24);
    const binary = await load('fake.py', new Uint8Array([0x50, 0x4b, 0x03, 0x04, 0x00, 0x00])).result;
    expect(binary).toEqual({ kind: 'unavailable', reason: 'binary' });
  });

  it('large CSV: truncated at 512 KiB, 100 rows displayed, the read did not pull everything', async () => {
    const content = previewContent('raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv');
    expect(content.length).toBeGreaterThan(PREVIEW_LIMITS.text);
    const { result, fetched } = load('eco2mix-regional-cons-def-2025.csv', content, 40_265_318);
    const csv = await result;
    expect(csv).toMatchObject({ kind: 'csv', truncated: true, more: true });
    expect(csv.kind === 'csv' && csv.rows).toHaveLength(100);
    expect(fetched.sent.bytes).toBeLessThan(content.length);
  });
});
