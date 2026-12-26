// SPDX-License-Identifier: Apache-2.0

/**
 * How the value of a secret is written in `data`. A secret that a JOB names is handed to the program
 * as stored; a secret that the PLATFORM opens is the base64 of its content (`ConnectionSecrets`). The
 * labels of the secret say which: they are what the platform opens it by.
 */
export type SecretWriting = 'encoded' | 'keytab' | 'asTyped';

const KEYTAB = 'graal.systems/kerberos-keytab';

/** Connection (`lowcode-*`), bucket, external warehouse or stream, password of a Kerberos identity. */
const OPENED_BY_THE_PLATFORM = [
  'lowcode-host',
  'lowcode-api-host',
  'bucket',
  'datawarehouse',
  'stream',
  'graal.systems/kerberos-password',
];

export function secretWriting(labels: Record<string, string> | undefined): SecretWriting {
  // A keytab is binary: it is pasted already in base64.
  if (labels?.[KEYTAB] === 'true') return 'keytab';
  return OPENED_BY_THE_PLATFORM.some((label) => labels?.[label] !== undefined) ? 'encoded' : 'asTyped';
}

/** UTF-8 then base64 (`btoa` alone refuses anything beyond Latin-1, and mangles `é`). Nothing is trimmed. */
export function encodeSecretValue(value: string): string {
  let binary = '';
  for (const byte of new TextEncoder().encode(value)) binary += String.fromCharCode(byte);
  return btoa(binary);
}
