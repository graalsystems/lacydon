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

/** Le fichier à prévisualiser, tel que la liste le connaît (métadonnées). */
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
      /** Lecture par plages : octets tirés du serveur, sur un fichier de `size` octets. */
      transfer?: { read: number; size: number; requests: number };
    }
  | { kind: 'unavailable'; reason: UnavailableReason; limit?: number };

type LoadOptions = { signal?: AbortSignal | undefined; fetchImpl?: typeof fetch };

/**
 * Lit ce qu'il faut — et pas plus — pour l'aperçu de `file`, et le met en forme. Ne lance AUCUNE
 * requête quand le type n'est pas prévisualisable, ou quand la taille annoncée dépasse le plafond
 * d'un rendu qui exige le fichier entier (PDF, image). Une taille inconnue n'y change rien : la lecture reste
 * plafonnée (`readCapped`), et un fichier qui déborde devient « trop volumineux ». Le texte est demandé par
 * `Range` (`readHead`) ; un Parquet se lit par plages (`loadParquet`).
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
      // Le type du blob est POSÉ ici, jamais repris de la réponse : le lecteur ne reçoit qu'un PDF.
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
 * Parquet PAR PLAGES : `bytes=-512 Kio` (pied de page et taille), puis la plage des premiers groupes de
 * lignes ; jamais plus de {@link PREVIEW_LIMITS.parquet} tirés au total. Un serveur qui ignore `Range`
 * (backend d'avant, bucket Azure) répond 200 : retour au fichier ENTIER sous ce plafond, comme avant —
 * refusé tout de suite quand la taille annoncée le dépasse (la connexion est coupée).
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
    // Un refus du serveur pendant la lecture reste une erreur de requête ; le reste est un contenu illisible.
    if (error instanceof ApiError) throw error;
    return { kind: 'unavailable', reason: 'invalid' };
  }
}
