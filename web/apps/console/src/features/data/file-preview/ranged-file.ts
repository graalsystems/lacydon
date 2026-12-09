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
 * Un fichier distant lu PAR PLAGES (`Range: bytes=…`, 2026-10-30) : c'est l'`AsyncBuffer` que hyparquet sait
 * lire (`byteLength` + `slice(start, end)`). Un Parquet de plusieurs Go s'ouvre ainsi en deux requêtes : le
 * pied de page (les derniers octets, `bytes=-N`, qui donnent aussi la taille), puis la plage des premiers
 * groupes de lignes (`prefetch`) — jamais le fichier entier.
 *
 * Chaque plage lue est gardée ; une `slice` qui tombe dans une plage déjà lue ne coûte aucune requête. Un
 * BUDGET borne le total tiré du serveur : au-delà, `slice` refuse (`RangeBudgetExceeded`) au lieu de lire.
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
  /** Octets reçus du serveur (corps des 206), toutes requêtes confondues. */
  fetched = 0;
  /** Requêtes envoyées, la première comprise. */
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

  /** Les derniers octets lus à l'ouverture (le pied de page). */
  get tail(): Uint8Array {
    return (this.chunks[0] as Chunk).bytes;
  }

  private cached(start: number, end: number): ArrayBuffer | undefined {
    const chunk = this.chunks.find((item) => item.start <= start && end <= item.start + item.bytes.length);
    if (!chunk) return undefined;
    const view = chunk.bytes.subarray(start - chunk.start, end - chunk.start);
    return view.slice().buffer;
  }

  /** Lit `[start, end)` d'une seule requête et la garde (sans rien rendre). */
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
      // Le serveur a servi une plage au premier appel et plus maintenant (objet remplacé entre-temps…).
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
  /** Le serveur sert les plages : le fichier se lit par morceaux. */
  | { kind: 'ranged'; file: RangedFile }
  /** Le serveur a ignoré `Range` (backend d'avant, bucket Azure) : la réponse est l'objet ENTIER, en flux. */
  | { kind: 'whole'; read: (cap: number) => Promise<CappedRead>; cancel: () => void }
  /** 416 sur une plage suffixe : l'objet est vide. */
  | { kind: 'empty' };

/**
 * Ouvre `source` par ses `tail` derniers octets (`Range: bytes=-tail`). Rien n'est lu au-delà ; la taille
 * du fichier vient du `Content-Range` de la réponse.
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
