// SPDX-License-Identifier: Apache-2.0
import { HttpResponse } from 'msw';

/**
 * A file served by the mocks, without necessarily being materialized: `slice` returns `[start, end)`. The
 * "big Parquet" of the preview announces ~40 MiB and occupies only a few KiB of memory.
 */
export type VirtualFile = { size: number; slice: (start: number, end: number) => Uint8Array };

export const fromBytes = (bytes: Uint8Array): VirtualFile => ({
  size: bytes.length,
  slice: (start, end) => bytes.slice(start, end),
});

/**
 * `Range: bytes=…` as the backend has served it since 2026-10-30 (`BlobDownloadResponses`, `ByteRange`):
 * ONE range (`a-b`, `a-`, `-n`) → 206 + `Content-Range`; outside the object (or `-0`, or empty object) → 416
 * `bytes *∕size`; several ranges, another unit, invalid syntax → ignored, 200 whole.
 */
export function requestedRange(
  header: string | null,
  size: number,
): { first: number; last: number } | 'unsatisfiable' | undefined {
  const match = /^\s*bytes\s*=\s*(\d*)\s*-\s*(\d*)\s*$/iu.exec(header ?? '');
  if (!match) return undefined;
  const [a, b] = [match[1] ?? '', match[2] ?? ''];
  if (a === '' && b === '') return undefined;
  if (a === '') {
    const length = Number(b);
    if (length === 0 || size === 0) return 'unsatisfiable';
    return { first: Math.max(0, size - length), last: size - 1 };
  }
  const first = Number(a);
  if (b !== '' && Number(b) < first) return undefined;
  if (first >= size) return 'unsatisfiable';
  return { first, last: b === '' ? size - 1 : Math.min(Number(b), size - 1) };
}

/** The body of the whole object, in 1 MiB chunks: a big file is never copied in one block. */
function stream(file: VirtualFile, start: number, end: number): ReadableStream<Uint8Array> {
  let offset = start;
  return new ReadableStream<Uint8Array>({
    pull(controller) {
      if (offset >= end) return controller.close();
      const next = Math.min(end, offset + 1024 * 1024);
      controller.enqueue(file.slice(offset, next));
      offset = next;
    },
  });
}

/**
 * Backend from BEFORE 2026-10-30, which ignores `Range` (e2e, mocks only:
 * `sessionStorage['graal.mock.without-range'] = '1'`): the whole object, as 200 — the preview's fallback.
 */
export const withoutRange = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.without-range') === '1';

export function rangedResponse(
  request: Request,
  file: VirtualFile,
  headers: Record<string, string>,
): HttpResponse<BodyInit> {
  if (withoutRange())
    return new HttpResponse(stream(file, 0, file.size), {
      headers: { ...headers, 'Content-Length': String(file.size) },
    });
  const range = requestedRange(request.headers.get('Range'), file.size);
  if (range === 'unsatisfiable')
    return new HttpResponse(null, {
      status: 416,
      headers: { 'Content-Range': `bytes */${file.size}`, 'Accept-Ranges': 'bytes' },
    });
  if (range) {
    const body = file.slice(range.first, range.last + 1);
    return new HttpResponse(body as Uint8Array<ArrayBuffer>, {
      status: 206,
      headers: {
        ...headers,
        'Content-Range': `bytes ${range.first}-${range.last}/${file.size}`,
        'Content-Length': String(body.length),
        'Accept-Ranges': 'bytes',
      },
    });
  }
  return new HttpResponse(stream(file, 0, file.size), {
    headers: { ...headers, 'Content-Length': String(file.size), 'Accept-Ranges': 'bytes' },
  });
}
