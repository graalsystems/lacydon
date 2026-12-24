// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it, vi } from 'vitest';
import { paddedParquet, previewContent, previewFile } from '@/mocks/file-preview-fixtures';
import { fromBytes, requestedRange, type VirtualFile } from '@/mocks/ranged-response';
import { readHead, type DownloadSource } from './capped-read';
import { loadPreview } from './load-preview';
import { readParquetPreview } from './parquet-preview';
import { detectPreviewFormat, PREVIEW_LIMITS } from './preview-kind';

const SOURCE: DownloadSource = {
  url: '/buckets/bkt_1/data?download',
  params: { path: 'reports/large.parquet' },
  headers: { Accept: 'application/octet-stream' },
};

/**
 * A server that serves `Range` like the backend since 2026-10-30 (206 / 416), and COUNTS the bytes
 * actually sent and the `Range` headers received: the proof that a preview only pulls what it asks for.
 * `ranges: false`: an OLDER backend, which ignores `Range` and serves the whole object as a stream.
 */
function rangeServer(file: VirtualFile, { ranges = true, chunk = 64 * 1024 } = {}) {
  const sent = { bytes: 0, cancelled: 0 };
  const asked: (string | null)[] = [];
  const impl = vi.fn(async (_url: RequestInfo | URL, init?: RequestInit) => {
    const header = new Headers(init?.headers).get('Range');
    asked.push(header);
    const range = ranges ? requestedRange(header, file.size) : undefined;
    if (range === 'unsatisfiable')
      return new Response(null, { status: 416, headers: { 'Content-Range': `bytes */${file.size}` } });
    const [start, end] = range ? [range.first, range.last + 1] : [0, file.size];
    let offset = start;
    const body = new ReadableStream<Uint8Array>({
      pull(controller) {
        if (offset >= end) return controller.close();
        const part = file.slice(offset, Math.min(end, offset + chunk));
        offset += part.length;
        sent.bytes += part.length;
        controller.enqueue(part);
      },
      cancel() {
        sent.cancelled += 1;
      },
    });
    return new Response(body, {
      status: range ? 206 : 200,
      headers: {
        'Content-Type': 'application/octet-stream',
        ...(range ? { 'Content-Range': `bytes ${range.first}-${range.last}/${file.size}` } : {}),
      },
    });
  });
  return { impl: impl as unknown as typeof fetch, sent, asked };
}

describe('byte ranges — the server rule (mock, mirror of the backend ByteRange)', () => {
  it('a simple range, a suffix, a clamped end; 416 outside the object; the rest ignored', () => {
    expect(requestedRange('bytes=0-99', 1000)).toEqual({ first: 0, last: 99 });
    expect(requestedRange('bytes=-8', 1000)).toEqual({ first: 992, last: 999 });
    expect(requestedRange('bytes=-5000', 1000)).toEqual({ first: 0, last: 999 });
    expect(requestedRange('bytes=990-5000', 1000)).toEqual({ first: 990, last: 999 });
    expect(requestedRange('bytes=1000-', 1000)).toBe('unsatisfiable');
    expect(requestedRange('bytes=-0', 1000)).toBe('unsatisfiable');
    expect(requestedRange('bytes=0-9', 0)).toBe('unsatisfiable');
    for (const ignored of [null, 'bytes=0-1,4-5', 'items=0-9', 'bytes=9-5', 'bytes=-'])
      expect(requestedRange(ignored, 1000)).toBeUndefined();
  });
});

describe('preview by ranges', () => {
  it('text: `Range: bytes=0-(512 KiB - 1)`, 206, truncated — the server sends only the range', async () => {
    const content = previewContent('raw/eco2mix-brut/eco2mix-regional-cons-def-2025.csv');
    const server = rangeServer(fromBytes(content));
    const read = await readHead(SOURCE, PREVIEW_LIMITS.text, { fetchImpl: server.impl });
    expect(server.asked).toEqual([`bytes=0-${PREVIEW_LIMITS.text - 1}`]);
    expect(read.truncated).toBe(true);
    expect(read.bytes.length).toBe(PREVIEW_LIMITS.text);
    expect(server.sent.bytes).toBe(PREVIEW_LIMITS.text);
  });

  it('whole text smaller than the cap: 206 not truncated; empty object: 416 → empty preview', async () => {
    const small = await readHead(SOURCE, 1024, {
      fetchImpl: rangeServer(fromBytes(new Uint8Array([0x61, 0x0a]))).impl,
    });
    expect(small).toEqual({ bytes: new Uint8Array([0x61, 0x0a]), truncated: false });
    const empty = await loadPreview(
      { name: 'empty.txt', size: 0 },
      detectPreviewFormat('empty.txt'),
      SOURCE,
      {
        fetchImpl: rangeServer(fromBytes(new Uint8Array())).impl,
      },
    );
    expect(empty).toMatchObject({ kind: 'text', empty: true, truncated: false });
  });

  it('~40 MiB Parquet: schema + 100 rows in TWO requests (footer, first groups), < 1 MiB pulled', async () => {
    const big = previewFile('measurements-2019-2025.zstd.parquet');
    expect(big.size).toBeGreaterThan(PREVIEW_LIMITS.parquet);
    const server = rangeServer(big);
    const result = await loadPreview(
      { name: 'measurements-2019-2025.zstd.parquet', size: big.size },
      detectPreviewFormat('measurements-2019-2025.zstd.parquet'),
      SOURCE,
      { fetchImpl: server.impl },
    );
    expect(result.kind).toBe('parquet');
    if (result.kind !== 'parquet') return;
    expect(result.parquet.totalRows).toBe(240);
    expect(result.parquet.rows).toHaveLength(100);
    expect(result.parquet.rows[0]?.slice(0, 3)).toEqual([
      '1000000',
      '2025-01-06T00:00:00.000Z',
      'Auvergne-Rhône-Alpes',
    ]);
    expect(server.asked[0]).toBe(`bytes=-${PREVIEW_LIMITS.parquetTail}`);
    expect(server.asked).toHaveLength(2);
    expect(server.asked[1]).toMatch(/^bytes=\d+-\d+$/u);
    expect(result.transfer).toEqual({ read: server.sent.bytes, size: big.size, requests: 2 });
    expect(server.sent.bytes).toBeLessThan(1024 * 1024);
  });

  it('small Parquet (< 512 KiB): the suffix range returns it whole, no second request', async () => {
    const server = rangeServer(fromBytes(previewContent('sample.snappy.parquet')));
    const result = await loadPreview(
      { name: 'sample.snappy.parquet' },
      detectPreviewFormat('sample.snappy.parquet'),
      SOURCE,
      { fetchImpl: server.impl },
    );
    expect(result.kind === 'parquet' && result.parquet.rows).toHaveLength(100);
    expect(server.asked).toHaveLength(1);
  });

  it('backend WITHOUT Range (200): Parquet of known size > 32 MiB refused, connection cut at once', async () => {
    const big = previewFile('measurements-2019-2025.zstd.parquet');
    const server = rangeServer(big, { ranges: false });
    const result = await loadPreview(
      { name: 'measurements-2019-2025.zstd.parquet', size: big.size },
      detectPreviewFormat('measurements-2019-2025.zstd.parquet'),
      SOURCE,
      { fetchImpl: server.impl },
    );
    expect(result).toEqual({ kind: 'unavailable', reason: 'tooLarge', limit: PREVIEW_LIMITS.parquet });
    expect(server.sent.bytes).toBeLessThan(2 * 64 * 1024);
  });

  it('backend WITHOUT Range (200): small Parquet read whole, as before (without transfer measurement)', async () => {
    const server = rangeServer(fromBytes(previewContent('sample.zstd.parquet')), { ranges: false });
    const result = await loadPreview(
      { name: 'sample.zstd.parquet' },
      detectPreviewFormat('sample.zstd.parquet'),
      SOURCE,
      { fetchImpl: server.impl },
    );
    expect(result.kind === 'parquet' && result.parquet.rows).toHaveLength(100);
    expect(result.kind === 'parquet' && result.transfer).toBeUndefined();
  });

  it('first row groups beyond the budget: schema only, rows not pulled', async () => {
    const big = paddedParquet(previewContent('sample.zstd.parquet'), 1024);
    const tail = big.slice(0, big.size).buffer as ArrayBuffer;
    const preview = await readParquetPreview(tail, 100, { rowBudget: 16 });
    expect(preview.columns.length).toBeGreaterThan(3);
    expect(preview.rows).toEqual([]);
    expect(preview.rowsTooLarge).toBeGreaterThan(16);
  });

  it('not a Parquet (footer without PAR1): “contenu invalide”, without a second request', async () => {
    const server = rangeServer(fromBytes(new TextEncoder().encode('PAR1 not a parquet at all')));
    const result = await loadPreview(
      { name: 'broken.parquet' },
      detectPreviewFormat('broken.parquet'),
      SOURCE,
      {
        fetchImpl: server.impl,
      },
    );
    expect(result).toEqual({ kind: 'unavailable', reason: 'invalid' });
    expect(server.asked).toHaveLength(1);
  });
});
