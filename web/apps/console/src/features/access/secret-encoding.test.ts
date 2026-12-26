// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { toSecretRotatePatch } from './access-forms';
import { encodeSecretValue, secretWriting } from './secret-encoding';

const decode = (data: string) =>
  new TextDecoder().decode(Uint8Array.from(atob(data), (char) => char.charCodeAt(0)));

describe('the value of a secret that the platform opens', () => {
  it('is the base64 of its UTF-8 bytes, spaces and line breaks included', () => {
    const typed = ' pàss € 🔑\nline ';
    expect(decode(encodeSecretValue(typed))).toBe(typed);
    expect(encodeSecretValue('abcd1234')).toBe('YWJjZDEyMzQ=');
    expect(encodeSecretValue('é')).toBe('w6k=');
  });

  it.each([
    'lowcode-host',
    'lowcode-api-host',
    'bucket',
    'datawarehouse',
    'stream',
    'graal.systems/kerberos-password',
  ])('is encoded on replacement when the secret carries %s', (label) => {
    const labels = { [label]: 'x' };
    expect(secretWriting(labels)).toBe('encoded');
    expect(toSecretRotatePatch({ value: ' é ' }, labels)).toEqual([
      { op: 'replace', path: '/data', value: 'IMOpIA==' },
    ]);
  });

  it('is sent as typed for a keytab, even one bound to a destination', () => {
    const labels = { 'lowcode-host': 'hms:9083', 'graal.systems/kerberos-keytab': 'true' };
    expect(secretWriting(labels)).toBe('keytab');
    expect(toSecretRotatePatch({ value: 'BQIAAA==' }, labels)).toEqual([
      { op: 'replace', path: '/data', value: 'BQIAAA==' },
    ]);
  });

  it('is sent as typed for the secret of a job', () => {
    const unopened: (Record<string, string> | undefined)[] = [
      undefined,
      {},
      { 'graal.systems/project': 'p' },
    ];
    for (const labels of unopened) {
      expect(secretWriting(labels)).toBe('asTyped');
      expect(toSecretRotatePatch({ value: ' é ' }, labels)).toEqual([
        { op: 'replace', path: '/data', value: ' é ' },
      ]);
    }
  });
});
