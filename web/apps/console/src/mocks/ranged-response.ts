// SPDX-License-Identifier: Apache-2.0
import { HttpResponse } from 'msw';

/**
 * Un fichier servi par les mocks, sans être forcément matérialisé : `slice` rend `[start, end)`. Le
 * « gros Parquet » de l'aperçu fait ~40 Mio annoncés et n'en occupe que quelques Kio en mémoire.
 */
export type VirtualFile = { size: number; slice: (start: number, end: number) => Uint8Array };

export const fromBytes = (bytes: Uint8Array): VirtualFile => ({
  size: bytes.length,
  slice: (start, end) => bytes.slice(start, end),
});

/**
 * `Range: bytes=…` comme le backend le sert depuis le 2026-10-30 (`BlobDownloadResponses`, `ByteRange`) :
 * UNE plage (`a-b`, `a-`, `-n`) → 206 + `Content-Range` ; hors de l'objet (ou `-0`, ou objet vide) → 416
 * `bytes *∕taille` ; plusieurs plages, autre unité, syntaxe invalide → ignorée, 200 entier.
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

/** Le corps de l'objet entier, en morceaux de 1 Mio : un gros fichier n'est jamais copié d'un bloc. */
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
 * Backend d'AVANT le 2026-10-30, qui ignore `Range` (e2e, mocks seulement :
 * `sessionStorage['graal.mock.sans-range'] = '1'`) : l'objet entier, en 200 — le repli de l'aperçu.
 */
export const sansRange = () =>
  typeof sessionStorage !== 'undefined' && sessionStorage.getItem('graal.mock.sans-range') === '1';

export function rangedResponse(
  request: Request,
  file: VirtualFile,
  headers: Record<string, string>,
): HttpResponse<BodyInit> {
  if (sansRange())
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
