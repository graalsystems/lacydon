// SPDX-License-Identifier: Apache-2.0
/**
 * Analyseur SSE incrémental (W3C « Server-sent events », § 9.2), le même que celui de la console
 * (`web/apps/console/src/lib/sse.ts`) : lignes terminées par LF, CR ou CRLF ; ligne vide = fin d'un
 * événement ; `:` en tête = commentaire ; plusieurs `data` se joignent par LF.
 */
export type SseMessage = { event: string; data: string; id?: string };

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
    if (text.startsWith(':')) return;
    const colon = text.indexOf(':');
    const field = colon < 0 ? text : text.slice(0, colon);
    let value = colon < 0 ? '' : text.slice(colon + 1);
    if (value.startsWith(' ')) value = value.slice(1);
    if (field === 'event') event = value;
    else if (field === 'data') data.push(value);
    else if (field === 'id' && !value.includes('\0')) id = value;
  };

  return (chunk: string) => {
    let text = chunk;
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
