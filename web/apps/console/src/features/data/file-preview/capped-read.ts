// SPDX-License-Identifier: Apache-2.0
import { ApiError, getAccessToken, getCurrentTenant, parseRetryAfter } from '@graal/api';
import { runtimeEnv } from '@/lib/env';

/**
 * CAPPED read of a download: the first `cap` bytes, then the request is
 * aborted. This is what makes it possible to preview a multi-GB object without pulling it into
 * the tab, and `apiFetch` always reads the ENTIRE response (`response.blob()`).
 *
 * Since 2026-10-30, the backend also serves `Range: bytes=…` on these downloads (206, `Content-Range`;
 * `BucketHandler#downloadFile`, `LibraryHandler#downloadLibrary`): `readHead` requests the range right away, and
 * `ranged-file.ts` reads a Parquet by ranges. An older backend (or an Azure bucket, whose adapter ignores
 * the range) answers 200: the read falls back to the stream cut at the cap, as before.
 *
 * Same headers as the `@graal/api` mutator (`X-Tenant`, `Authorization`), set here as
 * `lib/sse.ts` does for the same reason: we need the body as a stream (`ReadableStream`), which the mutator does
 * not return. The tenant comes from `getCurrentTenant()` (itself set from the URL), never from a parameter.
 */
export type DownloadSource = {
  /** Path under the API base (`/buckets/…/data?download`), query already encoded or not. */
  url: string;
  params?: Record<string, string>;
  /** `Accept` in particular: it chooses the backend route (see `bucket-api.ts`). */
  headers?: Record<string, string>;
};

export type CappedRead = {
  bytes: Uint8Array;
  /** True if the object exceeded `cap`: the read was cut, `bytes` is only the beginning. */
  truncated: boolean;
};

export type ReadOptions = { signal?: AbortSignal | undefined; fetchImpl?: typeof fetch };

export function downloadUrl(source: DownloadSource): string {
  const base = runtimeEnv().apiUrl.replace(/\/+$/u, '');
  const [path, embedded] = source.url.split('?', 2);
  const search = new URLSearchParams(embedded ?? '');
  for (const [key, value] of Object.entries(source.params ?? {})) search.append(key, value);
  // `?download` without a value: `URLSearchParams` would write it `download=` — same backend route
  // (`queryParam("download").isPresent()`), but we keep the contract's form.
  const query = search.toString().replace(/(^|&)download=(?=&|$)/u, '$1download');
  return `${base}${path}${query ? `?${query}` : ''}`;
}

/** An open download request: its response (2xx or 416) and the means to abort it. */
export type OpenedDownload = {
  response: Response;
  /** Closes the connection: the server stops sending. */
  abort: () => void;
  /** To call once reading is finished (detaches the listener from the caller's signal). */
  release: () => void;
};

/**
 * Opens the download of `source` (mutator headers, plus `headers`). A server refusal becomes
 * an `ApiError` (status and code read by the patterns); 416 is not one: the range fell outside
 * the object, the caller decides.
 */
export async function openDownload(
  source: DownloadSource,
  extraHeaders: Record<string, string>,
  { signal, fetchImpl = fetch }: ReadOptions = {},
): Promise<OpenedDownload> {
  const controller = new AbortController();
  const abort = () => controller.abort(signal?.reason);
  if (signal?.aborted) abort();
  signal?.addEventListener('abort', abort, { once: true });
  const release = () => signal?.removeEventListener('abort', abort);

  const headers = new Headers(source.headers);
  if (!headers.has('Accept')) headers.set('Accept', '*/*');
  for (const [name, value] of Object.entries(extraHeaders)) headers.set(name, value);
  const tenant = getCurrentTenant();
  if (tenant) headers.set('X-Tenant', tenant);
  const token = getAccessToken();
  if (token) headers.set('Authorization', `Bearer ${token}`);

  try {
    const response = await fetchImpl(downloadUrl(source), {
      method: 'GET',
      headers,
      signal: controller.signal,
      credentials: 'omit',
      cache: 'no-store',
    });
    if (!response.ok && response.status !== 416) {
      const text = await response.text().catch(() => '');
      let body: unknown = text;
      try {
        body = text ? (JSON.parse(text) as unknown) : undefined;
      } catch {
        // non-JSON body: kept as is
      }
      throw new ApiError(
        response.status,
        body,
        undefined,
        parseRetryAfter(response.headers.get('Retry-After')),
        response.headers.get('X-Request-Id'),
      );
    }
    return { response, abort: () => controller.abort(), release };
  } catch (error) {
    release();
    throw error;
  }
}

/** Reads the body of `opened` up to at most `cap` bytes; beyond that, cuts the connection. */
export async function readBodyCapped(opened: OpenedDownload, cap: number): Promise<CappedRead> {
  const { response } = opened;
  try {
    if (!response.body) {
      const whole = new Uint8Array(await response.arrayBuffer());
      return { bytes: whole.slice(0, cap), truncated: whole.length > cap };
    }
    const reader = response.body.getReader();
    const chunks: Uint8Array[] = [];
    let received = 0;
    let truncated = false;
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      if (received + value.length > cap) {
        chunks.push(value.subarray(0, cap - received));
        received = cap;
        truncated = true;
        // We want no more: the connection is closed, the server stops sending.
        await reader.cancel().catch(() => undefined);
        opened.abort();
        break;
      }
      chunks.push(value);
      received += value.length;
    }
    const bytes = new Uint8Array(received);
    let offset = 0;
    for (const chunk of chunks) {
      bytes.set(chunk, offset);
      offset += chunk.length;
    }
    return { bytes, truncated };
  } finally {
    opened.release();
  }
}

export async function readCapped(
  source: DownloadSource,
  cap: number,
  options: ReadOptions = {},
): Promise<CappedRead> {
  return readBodyCapped(await openDownload(source, {}, options), cap);
}

/** `Content-Range: bytes first-last/total` of a 206 response; `undefined` if missing or unreadable. */
export function parseContentRange(
  header: string | null,
): { first: number; last: number; total: number } | undefined {
  const match = /^\s*bytes\s+(\d+)-(\d+)\/(\d+)\s*$/iu.exec(header ?? '');
  if (!match) return undefined;
  const [first, last, total] = [Number(match[1]), Number(match[2]), Number(match[3])];
  return last >= first && total > last ? { first, last, total } : undefined;
}

/**
 * The FIRST `cap` bytes, requested with `Range: bytes=0-(cap-1)`: the server does not read more from
 * storage. Without range support (200), the stream is cut at the cap, as before. An empty object
 * answers 416 (no range satisfies it): nothing to read.
 */
export async function readHead(
  source: DownloadSource,
  cap: number,
  options: ReadOptions = {},
): Promise<CappedRead> {
  const opened = await openDownload(source, { Range: `bytes=0-${cap - 1}` }, options);
  if (opened.response.status === 416) {
    await opened.response.body?.cancel().catch(() => undefined);
    opened.release();
    return { bytes: new Uint8Array(), truncated: false };
  }
  const read = await readBodyCapped(opened, cap);
  if (opened.response.status !== 206) return read;
  const range = parseContentRange(opened.response.headers.get('Content-Range'));
  return { bytes: read.bytes, truncated: range ? range.total > range.last + 1 : read.truncated };
}
