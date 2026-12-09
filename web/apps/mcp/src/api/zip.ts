// SPDX-License-Identifier: Apache-2.0
import { inflateRawSync } from 'node:zlib';

/**
 * Lecteur d'archive ZIP minimal, pour `generate_lowcode_code` : le moteur low-code rend une
 * archive de deux fichiers (le code et `requirements.txt` ou `pom.xml`,
 * `lowcode/src/etl/dag/schemas/dag.py#get_zipped_code`), que l'agent doit pouvoir LIRE plutôt que
 * recevoir en base64 opaque.
 *
 * Seules les deux méthodes que produit `zipfile` de Python sont lues : 0 (stockée) et 8 (deflate).
 * Une entrée chiffrée ou d'une autre méthode est signalée, pas devinée. La taille décompressée est
 * bornée (`maxEntryBytes`) : une archive hostile ne fait pas exploser la mémoire du serveur.
 */
export type ZipEntry = { name: string; size: number; data?: Uint8Array; skipped?: string };

const EOCD = 0x06054b50;
const CENTRAL = 0x02014b50;
const LOCAL = 0x04034b50;

export class ZipError extends Error {
  constructor(message: string) {
    super(message);
    this.name = 'ZipError';
  }
}

export function readZip(bytes: Uint8Array, maxEntryBytes = 1_048_576): ZipEntry[] {
  const view = new DataView(bytes.buffer, bytes.byteOffset, bytes.byteLength);
  // La fin du répertoire central est dans les 64 Kio + 22 derniers octets (commentaire compris).
  let eocd = -1;
  for (let at = bytes.length - 22; at >= Math.max(0, bytes.length - 65_557); at -= 1) {
    if (view.getUint32(at, true) === EOCD) {
      eocd = at;
      break;
    }
  }
  if (eocd < 0) throw new ZipError('archive ZIP illisible : fin du répertoire central introuvable');

  const count = view.getUint16(eocd + 10, true);
  let at = view.getUint32(eocd + 16, true);
  const entries: ZipEntry[] = [];
  for (let index = 0; index < count; index += 1) {
    if (at + 46 > bytes.length || view.getUint32(at, true) !== CENTRAL) {
      throw new ZipError('archive ZIP illisible : répertoire central corrompu');
    }
    const flags = view.getUint16(at + 8, true);
    const method = view.getUint16(at + 10, true);
    const compressed = view.getUint32(at + 20, true);
    const size = view.getUint32(at + 24, true);
    const nameLength = view.getUint16(at + 28, true);
    const extraLength = view.getUint16(at + 30, true);
    const commentLength = view.getUint16(at + 32, true);
    const localAt = view.getUint32(at + 42, true);
    const name = new TextDecoder().decode(bytes.subarray(at + 46, at + 46 + nameLength));
    at += 46 + nameLength + extraLength + commentLength;

    if (name.endsWith('/')) continue;
    if (flags & 0x1) {
      entries.push({ name, size, skipped: 'entrée chiffrée' });
      continue;
    }
    if (size > maxEntryBytes) {
      entries.push({ name, size, skipped: `plus de ${maxEntryBytes} octets` });
      continue;
    }
    if (view.getUint32(localAt, true) !== LOCAL) throw new ZipError(`entrée ${name} : en-tête local absent`);
    const start = localAt + 30 + view.getUint16(localAt + 26, true) + view.getUint16(localAt + 28, true);
    const raw = bytes.subarray(start, start + compressed);
    if (method === 0) entries.push({ name, size, data: raw });
    else if (method === 8) {
      entries.push({
        name,
        size,
        data: new Uint8Array(inflateRawSync(raw, { maxOutputLength: maxEntryBytes })),
      });
    } else entries.push({ name, size, skipped: `méthode de compression ${method} non lue` });
  }
  return entries;
}
