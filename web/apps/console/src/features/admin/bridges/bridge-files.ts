// SPDX-License-Identifier: Apache-2.0
/**
 * Fichiers du client Hadoop d'un pont YARN (ADR 0054), tels que `GET /bridges/{id}` les rend dans
 * `configuration` (`YarnClientConfig#render`) : trois XML en texte et, pour qui peut modifier le pont
 * ET utiliser son identité, `graal-yarn.tokens` — un fichier BINAIRE de jetons Hadoop
 * (`Credentials#writeTokenStorageFile`), encodé en base64 — et, si l'identité du pont peut lire et
 * écrire son bucket, `graal-s3.env` : les clés S3 du bucket (`AWS_*`), à télécharger, jamais
 * affichées. Pur, testé par `bridge-files.test.ts`.
 */
export const CLIENT_XML_FILES = ['core-site.xml', 'yarn-site.xml', 'mapred-site.xml'] as const;
export const TOKEN_FILE = 'graal-yarn.tokens';
export const S3_FILE = 'graal-s3.env';

export const XML_TYPE = 'application/xml';
export const TOKEN_TYPE = 'application/octet-stream';
export const S3_TYPE = 'text/plain';

export type ClientFiles = {
  /** Les XML rendus, dans l'ordre de `CLIENT_XML_FILES`. */
  xml: { name: string; content: string }[];
  /** Le fichier de jetons en base64, absent si le serveur ne l'a pas rendu. */
  token: string | undefined;
  /** Les clés S3 du bucket (`KEY=valeur`), absentes si le serveur ne les a pas rendues. */
  s3: string | undefined;
  /** Toute autre entrée (pont d'un autre type, ancien rendu) : affichée telle quelle. */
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
 * Base64 (blancs tolérés) → octets. `undefined` si la chaîne n'est pas du base64 : on ne propose
 * jamais au téléchargement un fichier de jetons tronqué ou réinterprété en texte.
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
