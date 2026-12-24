// SPDX-License-Identifier: Apache-2.0
/**
 * Files of the Hadoop client of a YARN bridge (ADR 0054), as `GET /bridges/{id}` returns them in
 * `configuration` (`YarnClientConfig#render`): three XML files as text and, for whoever can modify the bridge
 * AND use its identity, `graal-yarn.tokens` — a BINARY Hadoop token file
 * (`Credentials#writeTokenStorageFile`), base64-encoded — and, if the bridge identity can read and
 * write its bucket, `graal-s3.env`: the bucket's S3 keys (`AWS_*`), to download, never
 * displayed. Pure, tested by `bridge-files.test.ts`.
 */
export const CLIENT_XML_FILES = ['core-site.xml', 'yarn-site.xml', 'mapred-site.xml'] as const;
export const TOKEN_FILE = 'graal-yarn.tokens';
export const S3_FILE = 'graal-s3.env';

export const XML_TYPE = 'application/xml';
export const TOKEN_TYPE = 'application/octet-stream';
export const S3_TYPE = 'text/plain';

export type ClientFiles = {
  /** The returned XML files, in the order of `CLIENT_XML_FILES`. */
  xml: { name: string; content: string }[];
  /** The base64 token file, absent if the server did not return it. */
  token: string | undefined;
  /** The bucket's S3 keys (`KEY=value`), absent if the server did not return them. */
  s3: string | undefined;
  /** Any other entry (bridge of another type, old rendering): displayed as is. */
  others: [string, string][];
};

export function clientFiles(configuration: Record<string, string> | undefined): ClientFiles {
  const entries = configuration ?? {};
  const known = new Set<string>([...CLIENT_XML_FILES, TOKEN_FILE, S3_FILE]);
  const token = entries[TOKEN_FILE];
  const s3 = entries[S3_FILE];
  return {
    xml: CLIENT_XML_FILES.filter((name) => typeof entries[name] === 'string').map((name) => ({
      name,
      content: entries[name]!,
    })),
    token: typeof token === 'string' && token.trim() !== '' ? token : undefined,
    s3: typeof s3 === 'string' && s3.trim() !== '' ? s3 : undefined,
    others: Object.entries(entries).filter(([key]) => !known.has(key)),
  };
}

/**
 * Base64 (whitespace tolerated) → bytes. `undefined` if the string is not base64: we never
 * offer for download a truncated token file or one reinterpreted as text.
 */
export function base64ToBytes(base64: string): Uint8Array<ArrayBuffer> | undefined {
  const compact = base64.replace(/\s+/gu, '');
  if (compact === '' || !/^[A-Za-z0-9+/]*={0,2}$/u.test(compact) || compact.length % 4 === 1)
    return undefined;
  let binary: string;
  try {
    binary = atob(compact);
  } catch {
    return undefined;
  }
  const bytes = new Uint8Array(new ArrayBuffer(binary.length));
  for (let index = 0; index < binary.length; index += 1) bytes[index] = binary.charCodeAt(index);
  return bytes;
}

export const xmlBlob = (content: string) => new Blob([content], { type: XML_TYPE });
export const s3Blob = (content: string) => new Blob([content], { type: S3_TYPE });

export function tokenBlob(base64: string): Blob | undefined {
  const bytes = base64ToBytes(base64);
  return bytes ? new Blob([bytes], { type: TOKEN_TYPE }) : undefined;
}
