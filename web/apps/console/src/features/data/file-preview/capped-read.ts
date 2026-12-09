// SPDX-License-Identifier: Apache-2.0
import { ApiError, getAccessToken, getCurrentTenant, parseRetryAfter } from '@graal/api';
import { runtimeEnv } from '@/lib/env';

/**
 * Lecture PLAFONNÉE d'un téléchargement : les `cap` premiers octets, puis la requête est
 * interrompue. C'est ce qui permet d'ouvrir l'aperçu d'un objet de plusieurs Go sans le tirer dans
 * l'onglet, et `apiFetch` lit toujours la réponse ENTIÈRE (`response.blob()`).
 *
 * Depuis le 2026-10-30, le backend sert aussi `Range: bytes=…` sur ces téléchargements (206, `Content-Range` ;
 * `BucketHandler#downloadFile`, `LibraryHandler#downloadLibrary`) : `readHead` demande la plage d'emblée, et
 * `ranged-file.ts` lit un Parquet par plages. Un backend d'avant (ou un bucket Azure, dont l'adaptateur ignore
 * la plage) répond 200 : la lecture retombe sur le flux coupé au plafond, comme avant.
 *
 * Mêmes en-têtes que le mutator de `@graal/api` (`X-Tenant`, `Authorization`), posés ici comme le fait
 * `lib/sse.ts` pour la même raison : il faut le corps en flux (`ReadableStream`), que le mutator ne rend
 * pas. Le tenant vient de `getCurrentTenant()` (lui-même posé depuis l'URL), jamais d'un paramètre.
 */
export type DownloadSource = {
  /** Chemin sous la base de l'API (`/buckets/…/data?download`), query déjà encodée ou non. */
  url: string;
  params?: Record<string, string>;
  /** `Accept` en particulier : il choisit la route du backend (voir `bucket-api.ts`). */
  headers?: Record<string, string>;
};

export type CappedRead = {
  bytes: Uint8Array;
  /** Vrai si l'objet dépassait `cap` : la lecture a été coupée, `bytes` n'en est que le début. */
  truncated: boolean;
};

export type ReadOptions = { signal?: AbortSignal | undefined; fetchImpl?: typeof fetch };

export function downloadUrl(source: DownloadSource): string {
  const base = runtimeEnv().apiUrl.replace(/\/+$/u, '');
  const [path, embedded] = source.url.split('?', 2);
  const search = new URLSearchParams(embedded ?? '');
  for (const [key, value] of Object.entries(source.params ?? {})) search.append(key, value);
  // `?download` sans valeur : `URLSearchParams` l'écrirait `download=` — même route au backend
  // (`queryParam("download").isPresent()`), mais on garde la forme du contrat.
  const query = search.toString().replace(/(^|&)download=(?=&|$)/u, '$1download');
  return `${base}${path}${query ? `?${query}` : ''}`;
}

/** Une requête de téléchargement ouverte : sa réponse (2xx ou 416) et de quoi l'interrompre. */
export type OpenedDownload = {
  response: Response;
  /** Ferme la connexion : le serveur cesse d'émettre. */
  abort: () => void;
  /** À appeler une fois la lecture finie (détache l'écoute du signal de l'appelant). */
  release: () => void;
};

/**
 * Ouvre le téléchargement de `source` (en-têtes du mutator, plus `headers`). Un refus du serveur devient
 * une `ApiError` (statut et code lus par les patterns) ; 416 n'en est pas un : la plage tombait hors de
 * l'objet, l'appelant en décide.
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
        // corps non JSON : gardé tel quel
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

/** Lit le corps de `opened` jusqu'à `cap` octets au plus ; au-delà, coupe la connexion. */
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
        // On n'en veut pas plus : la connexion est fermée, le serveur cesse d'émettre.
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

/** `Content-Range: bytes first-last/total` d'une réponse 206 ; `undefined` s'il manque ou ne se lit pas. */
export function parseContentRange(
  header: string | null,
): { first: number; last: number; total: number } | undefined {
  const match = /^\s*bytes\s+(\d+)-(\d+)\/(\d+)\s*$/iu.exec(header ?? '');
  if (!match) return undefined;
  const [first, last, total] = [Number(match[1]), Number(match[2]), Number(match[3])];
  return last >= first && total > last ? { first, last, total } : undefined;
}

/**
 * Les `cap` PREMIERS octets, demandés par `Range: bytes=0-(cap-1)` : le serveur n'en lit pas plus au
 * stockage. Sans prise en charge des plages (200), le flux est coupé au plafond, comme avant. Un objet vide
 * répond 416 (aucune plage ne le satisfait) : rien à lire.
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
