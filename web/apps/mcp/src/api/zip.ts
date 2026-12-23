// SPDX-License-Identifier: Apache-2.0
import { inflateRawSync } from 'node:zlib';

/**
 * Minimal ZIP archive reader, for `generate_lowcode_code`: the low-code engine returns an
 * archive of two files (the code and `requirements.txt` or `pom.xml`,
 * `lowcode/src/etl/dag/schemas/dag.py#get_zipped_code`), which the agent must be able to READ
 * rather than receive as opaque base64.
 *
 * Only the two methods produced by Python's `zipfile` are read: 0 (stored) and 8 (deflate).
 * An entry that is encrypted or uses another method is reported, not guessed. The decompressed size
 * is bounded (`maxEntryBytes`): a hostile archive does not blow up the server's memory.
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
  // The end of central directory is within the last 64 KiB + 22 bytes (comment included).
  let eocd = -1;
  for (let at = bytes.length - 22; at >= Math.max(0, bytes.length - 65_557); at -= 1) {
    if (view.getUint32(at, true) === EOCD) {
      eocd = at;
      break;
    }
  }
  if (eocd < 0) throw new ZipError('unreadable ZIP archive: end of central directory not found');

  const count = view.getUint16(eocd + 10, true);
  let at = view.getUint32(eocd + 16, true);
  const entries: ZipEntry[] = [];
  for (let index = 0; index < count; index += 1) {
    if (at + 46 > bytes.length || view.getUint32(at, true) !== CENTRAL) {
      throw new ZipError('unreadable ZIP archive: corrupted central directory');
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
      entries.push({ name, size, skipped: 'encrypted entry' });
      continue;
    }
    if (size > maxEntryBytes) {
      entries.push({ name, size, skipped: `more than ${maxEntryBytes} bytes` });
      continue;
    }
    if (view.getUint32(localAt, true) !== LOCAL) throw new ZipError(`entry ${name}: local header missing`);
    const start = localAt + 30 + view.getUint16(localAt + 26, true) + view.getUint16(localAt + 28, true);
    const raw = bytes.subarray(start, start + compressed);
    if (method === 0) entries.push({ name, size, data: raw });
    else if (method === 8) {
      entries.push({
        name,
        size,
        data: new Uint8Array(inflateRawSync(raw, { maxOutputLength: maxEntryBytes })),
      });
    } else entries.push({ name, size, skipped: `compression method ${method} not read` });
  }
  return entries;
}
