// SPDX-License-Identifier: Apache-2.0
import {
  openDownload,
  parseContentRange,
  readBodyCapped,
  type CappedRead,
  type DownloadSource,
  type ReadOptions,
} from './capped-read';

/**
 * A remote file read BY RANGES (`Range: bytes=…`, 2026-10-30): it is the `AsyncBuffer` hyparquet knows how to
 * read (`byteLength` + `slice(start, end)`). A multi-GB Parquet thus opens in two requests: the
 * footer (the last bytes, `bytes=-N`, which also give the size), then the range of the first row
 * groups (`prefetch`) — never the whole file.
 *
 * Each range read is kept; a `slice` that falls in an already-read range costs no request. A
 * BUDGET bounds the total pulled from the server: beyond it, `slice` refuses (`RangeBudgetExceeded`) instead of
 * reading.
 */
export class RangeBudgetExceeded extends Error {
  constructor(readonly needed: number) {
    super(`range budget exceeded (${needed} bytes)`);
    this.name = 'RangeBudgetExceeded';
  }
}

type Chunk = { start: number; bytes: Uint8Array };

export class RangedFile {
  readonly byteLength: number;
  private readonly chunks: Chunk[] = [];
  /** Bytes received from the server (206 bodies), all requests combined. */
  fetched = 0;
  /** Requests sent, the first included. */
  requests = 1;

  constructor(
    private readonly source: DownloadSource,
    first: Chunk,
    byteLength: number,
    private readonly budget: number,
    private readonly options: ReadOptions,
  ) {
    this.byteLength = byteLength;
    this.chunks.push(first);
    this.fetched = first.bytes.length;
  }

  /** The last bytes read at opening (the footer). */
  get tail(): Uint8Array {
    return (this.chunks[0] as Chunk).bytes;
  }

  private cached(start: number, end: number): ArrayBuffer | undefined {
    const chunk = this.chunks.find((item) => item.start <= start && end <= item.start + item.bytes.length);
    if (!chunk) return undefined;
    const view = chunk.bytes.subarray(start - chunk.start, end - chunk.start);
    return view.slice().buffer;
  }

  /** Reads `[start, end)` in a single request and keeps it (returning nothing). */
  async prefetch(start: number, end: number): Promise<void> {
    const from = Math.max(0, start);
    const to = Math.min(this.byteLength, end);
    if (to <= from || this.cached(from, to)) return;
    if (this.fetched + (to - from) > this.budget) throw new RangeBudgetExceeded(to - from);
    this.requests += 1;
    const opened = await openDownload(this.source, { Range: `bytes=${from}-${to - 1}` }, this.options);
    const range = parseContentRange(opened.response.headers.get('Content-Range'));
    if (opened.response.status !== 206 || !range || range.first !== from || range.total !== this.byteLength) {
      opened.abort();
      opened.release();
      // The server served a range on the first call and no longer does (object replaced in the meantime…).
      throw new Error(`unexpected answer to a byte range (${opened.response.status})`);
    }
    const { bytes } = await readBodyCapped(opened, to - from);
    this.fetched += bytes.length;
    this.chunks.push({ start: from, bytes });
  }

  async slice(start: number, end?: number): Promise<ArrayBuffer> {
    const to = Math.min(this.byteLength, end ?? this.byteLength);
    const hit = this.cached(start, to);
    if (hit) return hit;
    await this.prefetch(start, to);
    return this.cached(start, to) ?? new ArrayBuffer(0);
  }
}

export type RangedOpen =
  /** The server serves ranges: the file is read in pieces. */
  | { kind: 'ranged'; file: RangedFile }
  /** The server ignored `Range` (older backend, Azure bucket): the response is the WHOLE object, as a stream. */
  | { kind: 'whole'; read: (cap: number) => Promise<CappedRead>; cancel: () => void }
  /** 416 on a suffix range: the object is empty. */
  | { kind: 'empty' };

/**
 * Opens `source` by its last `tail` bytes (`Range: bytes=-tail`). Nothing is read beyond that; the file
 * size comes from the response's `Content-Range`.
 */
export async function openRanged(
  source: DownloadSource,
  { tail, budget, ...options }: ReadOptions & { tail: number; budget: number },
): Promise<RangedOpen> {
  const opened = await openDownload(source, { Range: `bytes=-${tail}` }, options);
  const { response } = opened;
  if (response.status === 416) {
    await response.body?.cancel().catch(() => undefined);
    opened.release();
    return { kind: 'empty' };
  }
  const range =
    response.status === 206 ? parseContentRange(response.headers.get('Content-Range')) : undefined;
  if (!range) {
    return {
      kind: 'whole',
      read: (cap) => readBodyCapped(opened, cap),
      cancel: () => {
        opened.abort();
        opened.release();
      },
    };
  }
  const { bytes } = await readBodyCapped(opened, range.last - range.first + 1);
  return {
    kind: 'ranged',
    file: new RangedFile(source, { start: range.first, bytes }, range.total, budget, options),
  };
}
