// SPDX-License-Identifier: Apache-2.0
import { ApiError, getAccessToken, getCurrentTenant, parseRetryAfter } from '@graal/api';

/**
 * SSE streams read by `fetch` (ReadableStream). `EventSource` sets NO header: neither
 * `Authorization`, nor `X-Tenant`; so we read the response ourselves, with the two headers of the
 * mutator, and split it according to the W3C grammar ("Server-sent events", § 9.2): lines
 * ended by LF, CR or CRLF; empty line = end of an event; leading `:` = comment;
 * `field: value` (a single space removed); several `data` are joined with LF.
 */
export type SseMessage = { event: string; data: string; id?: string };

/**
 * Incremental parser: it is given the pieces of text IN ORDER, as the network splits
 * them (a line, an event, even a CRLF, can be cut in two).
 */
export function createSseParser(onMessage: (message: SseMessage) => void): (chunk: string) => void {
  let buffer = '';
  let pendingCr = false;
  let event = '';
  let data: string[] = [];
  let id: string | undefined;

  const dispatch = () => {
    if (data.length > 0) {
      onMessage({ event: event || 'message', data: data.join('\n'), ...(id === undefined ? {} : { id }) });
    }
    event = '';
    data = [];
  };

  const line = (text: string) => {
    if (text === '') return dispatch();
    if (text.startsWith(':')) return; // comment : `connected`, `keep-alive`
    const colon = text.indexOf(':');
    const field = colon < 0 ? text : text.slice(0, colon);
    let value = colon < 0 ? '' : text.slice(colon + 1);
    if (value.startsWith(' ')) value = value.slice(1);
    if (field === 'event') event = value;
    else if (field === 'data') data.push(value);
    else if (field === 'id' && !value.includes('\0')) id = value;
    // `retry` and unknown fields are ignored: reconnection is decided by the console.
  };

  return (chunk: string) => {
    let text = chunk;
    // A CR at the end of the previous piece followed by an LF here: it is ONE single line break (CRLF).
    if (pendingCr && text.startsWith('\n')) text = text.slice(1);
    pendingCr = false;
    buffer += text;
    let start = 0;
    for (let index = 0; index < buffer.length; index += 1) {
      const char = buffer[index];
      if (char !== '\n' && char !== '\r') continue;
      line(buffer.slice(start, index));
      if (char === '\r') {
        if (index + 1 === buffer.length) pendingCr = true;
        else if (buffer[index + 1] === '\n') index += 1;
      }
      start = index + 1;
    }
    buffer = buffer.slice(start);
  };
}

/**
 * Opens a stream and returns WHEN IT CLOSES (normal end: the server cut). Throws an
 * `ApiError` if the response is not a 2xx (403 without permission, 429 too many streams, 501 disabled
 * feature…), and the abort error when `signal` is triggered.
 */
export async function openSse({
  url,
  signal,
  lastEventId,
  onOpen,
  onMessage,
  fetchImpl = fetch,
}: {
  url: string;
  signal: AbortSignal;
  lastEventId?: string | undefined;
  onOpen?: () => void;
  onMessage: (message: SseMessage) => void;
  fetchImpl?: typeof fetch;
}): Promise<void> {
  const headers = new Headers({ Accept: 'text/event-stream' });
  const tenant = getCurrentTenant();
  if (tenant) headers.set('X-Tenant', tenant);
  const token = getAccessToken();
  if (token) headers.set('Authorization', `Bearer ${token}`);
  if (lastEventId) headers.set('Last-Event-ID', lastEventId);
  const response = await fetchImpl(url, {
    method: 'GET',
    headers,
    signal,
    credentials: 'omit',
    cache: 'no-store',
  });
  if (!response.ok) {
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
    );
  }
  if (!response.body) throw new ApiError(response.status, undefined, 'SSE without body');
  onOpen?.();
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  const parse = createSseParser(onMessage);
  try {
    for (;;) {
      const { done, value } = await reader.read();
      if (done) break;
      parse(decoder.decode(value, { stream: true }));
    }
    parse(decoder.decode());
  } finally {
    reader.releaseLock();
  }
}

/** Delay before the n-th reconnection: 2 s, 4 s, 8 s… capped at 30 s. */
export const reconnectDelay = (attempt: number) => Math.min(30_000, 2_000 * 2 ** Math.max(0, attempt));

/** A refusal that will not change on retry: no reconnection, the screen stays on polling. */
export const isTerminalStreamError = (error: unknown) =>
  error instanceof ApiError && [400, 403, 404, 501].includes(error.status);
