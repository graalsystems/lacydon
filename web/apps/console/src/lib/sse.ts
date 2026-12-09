// SPDX-License-Identifier: Apache-2.0
import { ApiError, getAccessToken, getCurrentTenant, parseRetryAfter } from '@graal/api';

/**
 * Flux SSE lus par `fetch` (ReadableStream). `EventSource` ne pose AUCUN en-tête : ni
 * `Authorization`, ni `X-Tenant` ; on lit donc la réponse soi-même, avec les deux en-têtes du
 * mutator, et on la découpe selon la grammaire du W3C (« Server-sent events », § 9.2) : lignes
 * terminées par LF, CR ou CRLF ; ligne vide = fin d'un événement ; `:` en tête = commentaire ;
 * `champ: valeur` (un seul espace retiré) ; plusieurs `data` se joignent par LF.
 */
export type SseMessage = { event: string; data: string; id?: string };

/**
 * Analyseur incrémental : on lui passe les morceaux de texte DANS L'ORDRE, tels que le réseau les
 * découpe (une ligne, un événement, voire un CRLF, peuvent être coupés en deux).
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
    if (text.startsWith(':')) return; // commentaire : `connected`, `keep-alive`
    const colon = text.indexOf(':');
    const field = colon < 0 ? text : text.slice(0, colon);
    let value = colon < 0 ? '' : text.slice(colon + 1);
    if (value.startsWith(' ')) value = value.slice(1);
    if (field === 'event') event = value;
    else if (field === 'data') data.push(value);
    else if (field === 'id' && !value.includes('\0')) id = value;
    // `retry` et les champs inconnus sont ignorés : la reconnexion est décidée par la console.
  };

  return (chunk: string) => {
    let text = chunk;
    // Un CR en fin de morceau précédent suivi d'un LF ici : c'est UN seul saut de ligne (CRLF).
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
 * Ouvre un flux et rend la main QUAND IL SE FERME (fin normale : le serveur a coupé). Lève une
 * `ApiError` si la réponse n'est pas un 2xx (403 sans droit, 429 trop de flux, 501 fonction
 * coupée…), et l'erreur d'annulation quand `signal` est déclenché.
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
      // corps non JSON : gardé tel quel
    }
    throw new ApiError(
      response.status,
      body,
      undefined,
      parseRetryAfter(response.headers.get('Retry-After')),
    );
  }
  if (!response.body) throw new ApiError(response.status, undefined, 'SSE sans corps');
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

/** Délai avant la n-ième reconnexion : 2 s, 4 s, 8 s… plafonné à 30 s. */
export const reconnectDelay = (attempt: number) => Math.min(30_000, 2_000 * 2 ** Math.max(0, attempt));

/** Un refus qui ne changera pas en réessayant : pas de reconnexion, l'écran reste en interrogation. */
export const isTerminalStreamError = (error: unknown) =>
  error instanceof ApiError && [400, 403, 404, 501].includes(error.status);
