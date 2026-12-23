// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { base64ToBytes, clientFiles, TOKEN_TYPE, tokenBlob, XML_TYPE, xmlBlob } from './bridge-files';

describe('client files of a YARN bridge', () => {
  it('three XML in order, the token apart, the rest as is', () => {
    const files = clientFiles({
      'mapred-site.xml': '<m/>',
      'graal-yarn.tokens': 'SERUUw==',
      'core-site.xml': '<c/>',
      'yarn-site.xml': '<y/>',
      'other.key': 'v',
    });
    expect(files.xml.map((file) => file.name)).toEqual(['core-site.xml', 'yarn-site.xml', 'mapred-site.xml']);
    expect(files.token).toBe('SERUUw==');
    expect(files.others).toEqual([['other.key', 'v']]);
    expect(clientFiles({ 'core-site.xml': '<c/>' }).token).toBeUndefined();
    expect(clientFiles(undefined)).toEqual({ xml: [], token: undefined, s3: undefined, others: [] });
  });

  it('the token decodes to BYTES (binary, not UTF-8 text)', () => {
    // "HDTS", then 0x00 0x01 0xff: a byte > 0x7f must not become two UTF-8 bytes.
    const base64 = btoa('HDTS\u0000\u0001ÿ');
    expect([...base64ToBytes(base64)!]).toEqual([0x48, 0x44, 0x54, 0x53, 0x00, 0x01, 0xff]);
    // MIME Base64 (line breaks) tolerated.
    expect([...base64ToBytes('SERU\nUw==')!]).toEqual([0x48, 0x44, 0x54, 0x53]);
  });

  it('an unreadable base64 gives no file', () => {
    expect(base64ToBytes('not base64 !')).toBeUndefined();
    expect(base64ToBytes('')).toBeUndefined();
    expect(base64ToBytes('A')).toBeUndefined();
    expect(tokenBlob('###')).toBeUndefined();
  });

  it('MIME types: XML as application/xml, token as application/octet-stream of the right size', async () => {
    const xml = xmlBlob('<configuration/>');
    expect(xml.type).toBe(XML_TYPE);
    expect(await xml.text()).toBe('<configuration/>');
    const token = tokenBlob(btoa('HDTS\u0000ÿ'))!;
    expect(token.type).toBe(TOKEN_TYPE);
    expect(token.size).toBe(6);
    expect([...new Uint8Array(await token.arrayBuffer())]).toEqual([0x48, 0x44, 0x54, 0x53, 0x00, 0xff]);
  });
});
