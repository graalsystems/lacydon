// SPDX-License-Identifier: Apache-2.0
import { ApiError } from '@graal/api';
import { readCapped, readHead, type DownloadSource } from './capped-read';
import type { ParquetPreview } from './parquet-preview';
import {
  csvDelimiter,
  decodeText,
  imageMimeOf,
  isParquet,
  isPdf,
  knownSize,
  looksBinary,
  parseCsv,
  prettyJson,
  PREVIEW_LIMITS,
  PREVIEW_ROWS,
  readPlan,
  type PreviewFormat,
} from './preview-kind';

/** The file to preview, as the list knows it (metadata). */
export type PreviewFile = {
  name: string;
  size?: number | string | null | undefined;
  contentType?: string | null | undefined;
};

export type UnavailableReason = 'type' | 'binary' | 'tooLarge' | 'invalid';

export type PreviewResult =
  | { kind: 'text'; text: string; truncated: boolean; empty: boolean }
  | { kind: 'json'; text: string; truncated: boolean; pretty: boolean; empty: boolean }
  | { kind: 'csv'; header: string[]; rows: string[][]; truncated: boolean; more: boolean; delimiter: string }
  | { kind: 'pdf'; blob: Blob }
  | { kind: 'image'; blob: Blob }
  | {
      kind: 'parquet';
      parquet: ParquetPreview;
      /** Read by ranges: bytes pulled from the server, on a file of `size` bytes. */
      transfer?: { read: number; size: number; requests: number };
    }
  | { kind: 'unavailable'; reason: UnavailableReason; limit?: number };

type LoadOptions = { signal?: AbortSignal | undefined; fetchImpl?: typeof fetch };

/**
 * Reads what is needed — and no more — for the preview of `file`, and formats it. Sends NO
 * request when the type cannot be previewed, or when the announced size exceeds the cap
 * of a rendering that requires the whole file (PDF, image). An unknown size changes nothing: the read stays
 * capped (`readCapped`), and a file that overflows becomes "too large". Text is requested with
 * `Range` (`readHead`); a Parquet is read by ranges (`loadParquet`).
 */
export async function loadPreview(
  file: PreviewFile,
  format: PreviewFormat,
  source: DownloadSource,
  { signal, fetchImpl }: LoadOptions = {},
): Promise<PreviewResult> {
  const plan = readPlan(format.kind);
  if (!plan) return { kind: 'unavailable', reason: 'type' };
  const options = { signal, ...(fetchImpl ? { fetchImpl } : {}) };
  if (format.kind === 'parquet') return loadParquet(file, source, options);
  const size = knownSize(file.size);
  if (plan.whole && size !== undefined && size > plan.cap)
    return { kind: 'unavailable', reason: 'tooLarge', limit: plan.cap };

  const { bytes, truncated } = plan.whole
    ? await readCapped(source, plan.cap, options)
    : await readHead(source, plan.cap, options);
  if (plan.whole && truncated) return { kind: 'unavailable', reason: 'tooLarge', limit: plan.cap };

  switch (format.kind) {
    case 'pdf':
      // The blob type is SET here, never taken from the response: the viewer only receives a PDF.
      return isPdf(bytes)
        ? { kind: 'pdf', blob: new Blob([bytes as Uint8Array<ArrayBuffer>], { type: 'application/pdf' }) }
        : { kind: 'unavailable', reason: 'invalid' };
    case 'image': {
      const mime = imageMimeOf(bytes);
      return mime
        ? { kind: 'image', blob: new Blob([bytes as Uint8Array<ArrayBuffer>], { type: mime }) }
        : { kind: 'unavailable', reason: 'invalid' };
    }
    default:
      break;
  }

  if (looksBinary(bytes)) return { kind: 'unavailable', reason: 'binary' };
  const text = decodeText(bytes, truncated);
  const empty = text.trim().length === 0;
  if (format.kind === 'json') {
    const pretty = truncated ? undefined : prettyJson(text);
    return { kind: 'json', text: pretty ?? text, truncated, pretty: pretty !== undefined, empty };
  }
  if (format.kind === 'csv') {
    const delimiter = csvDelimiter(text, format.language);
    const { rows, more } = parseCsv(text, delimiter, PREVIEW_ROWS + 1);
    const [header = [], ...body] = rows;
    return { kind: 'csv', header, rows: body, truncated, more, delimiter };
  }
  return { kind: 'text', text, truncated, empty };
}

const PAR1 = [0x50, 0x41, 0x52, 0x31];
const endsWithPar1 = (bytes: Uint8Array) =>
  bytes.length >= 8 && PAR1.every((byte, index) => bytes[bytes.length - 4 + index] === byte);

/**
 * Parquet BY RANGES: `bytes=-512 KiB` (footer and size), then the range of the first row
 * groups; never more than {@link PREVIEW_LIMITS.parquet} pulled in total. A server that ignores `Range`
 * (older backend, Azure bucket) answers 200: back to the WHOLE file under this cap, as before —
 * rejected right away when the announced size exceeds it (the connection is cut).
 */
async function loadParquet(
  file: PreviewFile,
  source: DownloadSource,
  options: LoadOptions,
): Promise<PreviewResult> {
  const cap = PREVIEW_LIMITS.parquet;
  const [{ openRanged }, { readParquetPreview }] = await Promise.all([
    import('./ranged-file'),
    import('./parquet-preview'),
  ]);
  const opened = await openRanged(source, { tail: PREVIEW_LIMITS.parquetTail, budget: cap, ...options });
  if (opened.kind === 'empty') return { kind: 'unavailable', reason: 'invalid' };
  if (opened.kind === 'whole') {
    const size = knownSize(file.size);
    if (size !== undefined && size > cap) {
      opened.cancel();
      return { kind: 'unavailable', reason: 'tooLarge', limit: cap };
    }
    const { bytes, truncated } = await opened.read(cap);
    if (truncated) return { kind: 'unavailable', reason: 'tooLarge', limit: cap };
    if (!isParquet(bytes)) return { kind: 'unavailable', reason: 'invalid' };
    try {
      const buffer = bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer;
      return { kind: 'parquet', parquet: await readParquetPreview(buffer, PREVIEW_ROWS) };
    } catch {
      return { kind: 'unavailable', reason: 'invalid' };
    }
  }
  const ranged = opened.file;
  if (!endsWithPar1(ranged.tail)) return { kind: 'unavailable', reason: 'invalid' };
  try {
    const parquet = await readParquetPreview(ranged, PREVIEW_ROWS, { rowBudget: cap - ranged.fetched });
    return {
      kind: 'parquet',
      parquet,
      transfer: { read: ranged.fetched, size: ranged.byteLength, requests: ranged.requests },
    };
  } catch (error) {
    // A server refusal during the read stays a request error; the rest is unreadable content.
    if (error instanceof ApiError) throw error;
    return { kind: 'unavailable', reason: 'invalid' };
  }
}
