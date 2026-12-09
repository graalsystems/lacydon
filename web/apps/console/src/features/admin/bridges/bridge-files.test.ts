// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { base64ToBytes, clientFiles, TOKEN_TYPE, tokenBlob, XML_TYPE, xmlBlob } from './bridge-files';

describe('fichiers du client d’un pont YARN', () => {
  it('trois XML dans l’ordre, le jeton à part, le reste tel quel', () => {
    const files = clientFiles({
      'mapred-site.xml': '<m/>',
      'graal-yarn.tokens': 'SERUUw==',
      'core-site.xml': '<c/>',
      'yarn-site.xml': '<y/>',
      'autre.cle': 'v',
    });
    expect(files.xml.map((file) => file.name)).toEqual(['core-site.xml', 'yarn-site.xml', 'mapred-site.xml']);
    expect(files.token).toBe('SERUUw==');
    expect(files.others).toEqual([['autre.cle', 'v']]);
    expect(clientFiles({ 'core-site.xml': '<c/>' }).token).toBeUndefined();
    expect(clientFiles(undefined)).toEqual({ xml: [], token: undefined, s3: undefined, others: [] });
  });

  it('le jeton se décode en OCTETS (binaire, pas du texte UTF-8)', () => {
    // « HDTS », puis 0x00 0x01 0xff : un octet > 0x7f ne doit pas devenir deux octets UTF-8.
    const base64 = btoa('HDTS\u0000\u0001ÿ');
    expect([...base64ToBytes(base64)!]).toEqual([0x48, 0x44, 0x54, 0x53, 0x00, 0x01, 0xff]);
    // Base64 MIME (retours à la ligne) toléré.
    expect([...base64ToBytes('SERU\nUw==')!]).toEqual([0x48, 0x44, 0x54, 0x53]);
  });

  it('un base64 illisible ne donne aucun fichier', () => {
    expect(base64ToBytes('pas du base64 !')).toBeUndefined();
    expect(base64ToBytes('')).toBeUndefined();
    expect(base64ToBytes('A')).toBeUndefined();
    expect(tokenBlob('###')).toBeUndefined();
  });

  it('types MIME : XML en application/xml, jeton en application/octet-stream de la bonne taille', async () => {
    const xml = xmlBlob('<configuration/>');
    expect(xml.type).toBe(XML_TYPE);
    expect(await xml.text()).toBe('<configuration/>');
    const token = tokenBlob(btoa('HDTS\u0000ÿ'))!;
    expect(token.type).toBe(TOKEN_TYPE);
    expect(token.size).toBe(6);
    expect([...new Uint8Array(await token.arrayBuffer())]).toEqual([0x48, 0x44, 0x54, 0x53, 0x00, 0xff]);
  });
});
