// SPDX-License-Identifier: Apache-2.0
import {
  createECDH,
  createHash,
  createHmac,
  createPrivateKey,
  createPublicKey,
  type KeyObject,
  randomBytes,
  sign,
} from 'node:crypto';

/**
 * What graal-api’s `KdcPkinit` does, in Node and without dependencies, for the CLI benches: the PKINIT
 * authority of a realm DERIVED from the KDC root key (same formula as `graal-kdc.sh`: HMAC-SHA256 of
 * `graal-kdc/v1|pkinit-ca|REALM`, reduced modulo the n of P-256), and the 5-minute user certificate
 * (EKU id-pkinit-KPClientAuth, SAN KRB5PrincipalName `name@REALM`, one minute ahead). The real KDC
 * (`runtime-images/kdc`) computes the same authority: a certificate signed here is accepted there.
 */

const N = BigInt('0xffffffff00000000ffffffffffffffffbce6faada7179e84f3b9cac2fc632551');

// --- DER minimal ----------------------------------------------------------------------------------------
const len = (n: number): Buffer => {
  if (n < 0x80) return Buffer.from([n]);
  const bytes: number[] = [];
  for (let v = n; v > 0; v >>= 8) bytes.unshift(v & 0xff);
  return Buffer.from([0x80 | bytes.length, ...bytes]);
};
const tlv = (tag: number, content: Buffer) =>
  Buffer.concat([Buffer.from([tag]), len(content.length), content]);
const seq = (...parts: Buffer[]) => tlv(0x30, Buffer.concat(parts));
const set = (...parts: Buffer[]) => tlv(0x31, Buffer.concat(parts));
const explicit = (n: number, content: Buffer) => tlv(0xa0 + n, content);
const bool = () => tlv(0x01, Buffer.from([0xff]));
const byteString = (b: Buffer) => tlv(0x04, b);
const bits = (b: Buffer, unused = 0) => tlv(0x03, Buffer.concat([Buffer.from([unused]), b]));
const utf8 = (s: string) => tlv(0x0c, Buffer.from(s, 'utf8'));
const general = (s: string) => tlv(0x1b, Buffer.from(s, 'ascii'));
function int(value: bigint): Buffer {
  let hex = value.toString(16);
  if (hex.length % 2) hex = `0${hex}`;
  let b = Buffer.from(hex, 'hex');
  if (b[0]! & 0x80) b = Buffer.concat([Buffer.from([0]), b]);
  return tlv(0x02, b);
}
function oid(dotted: string): Buffer {
  const [a, b, ...rest] = dotted.split('.').map(Number);
  const out = [a! * 40 + b!];
  for (const n of rest) {
    const chunk = [n & 0x7f];
    for (let v = n >> 7; v > 0; v >>= 7) chunk.unshift((v & 0x7f) | 0x80);
    out.push(...chunk);
  }
  return tlv(0x06, Buffer.from(out));
}
function time(date: Date): Buffer {
  const iso = date.toISOString().replace(/[-:T]/g, '').slice(0, 14); // YYYYMMDDHHMMSS
  return date.getUTCFullYear() < 2050
    ? tlv(0x17, Buffer.from(`${iso.slice(2)}Z`, 'ascii'))
    : tlv(0x18, Buffer.from(`${iso}Z`, 'ascii'));
}
const ext = (id: string, critical: boolean, value: Buffer) =>
  critical ? seq(oid(id), bool(), byteString(value)) : seq(oid(id), byteString(value));

const ECDSA_SHA256 = seq(oid('1.2.840.10045.4.3.2'));
const name = (realm: string, cn: string) =>
  seq(
    set(seq(oid('2.5.4.10'), utf8('graal'))),
    set(seq(oid('2.5.4.11'), utf8(realm))),
    set(seq(oid('2.5.4.3'), utf8(cn))),
  );
/** The EC point of a P-256 SPKI (65 bytes, uncompressed), whose SKI/AKI are the SHA-1 (RFC 5280 §4.2.1.2). */
const keyId = (spki: Buffer) =>
  createHash('sha1')
    .update(spki.subarray(spki.length - 65))
    .digest();

const pem = (der: Buffer) =>
  `-----BEGIN CERTIFICATE-----\n${der
    .toString('base64')
    .match(/.{1,64}/g)!
    .join('\n')}\n-----END CERTIFICATE-----\n`;

// --- The derived authority ---------------------------------------------------------------------------------
export function derivedKey(rootHex: string, label: string): KeyObject {
  const mac = createHmac('sha256', Buffer.from(rootHex.trim(), 'hex'))
    .update(`graal-kdc/v1|${label}`)
    .digest('hex');
  let scalar = BigInt(`0x${mac}`);
  if (scalar >= N) scalar -= N;
  const d = Buffer.from(scalar.toString(16).padStart(64, '0'), 'hex');
  const ecdh = createECDH('prime256v1');
  ecdh.setPrivateKey(d);
  const point = ecdh.getPublicKey();
  return createPrivateKey({
    key: {
      kty: 'EC',
      crv: 'P-256',
      d: d.toString('base64url'),
      x: point.subarray(1, 33).toString('base64url'),
      y: point.subarray(33, 65).toString('base64url'),
    },
    format: 'jwk',
  });
}

export type Authority = { realm: string; key: KeyObject; spki: Buffer; certificatePem: string };

/** The PKINIT authority of the realm: key derived from the root; certificate given (that of the KDC) or built here. */
export function authority(rootHex: string, realm: string, certificatePem?: string): Authority {
  const key = derivedKey(rootHex, `pkinit-ca|${realm}`);
  const spki = Buffer.from(createPublicKey(key).export({ type: 'spki', format: 'der' }));
  if (certificatePem) return { realm, key, spki, certificatePem };
  const subject = name(realm, 'graal-kdc PKINIT CA');
  const tbs = seq(
    explicit(0, int(2n)),
    int(1n),
    ECDSA_SHA256,
    subject,
    seq(time(new Date('2026-01-01T00:00:00Z')), time(new Date('9999-12-31T23:59:59Z'))),
    subject,
    spki,
    explicit(
      3,
      seq(
        ext('2.5.29.19', true, seq(bool())),
        ext('2.5.29.15', true, bits(Buffer.from([0x06]), 1)),
        ext('2.5.29.14', false, byteString(keyId(spki))),
      ),
    ),
  );
  return { realm, key, spki, certificatePem: pem(seq(tbs, ECDSA_SHA256, bits(sign('sha256', tbs, key)))) };
}

/** The user certificate returned by `POST /kerberos/kdc/me/certificate` (KdcPkinit#issueClientCertificate). */
export function clientCertificate(
  ca: Authority,
  name_: string,
  subjectSpki: Buffer,
  options: { now?: Date; validityMs?: number; eku?: string } = {},
): { pem: string; notAfter: Date } {
  const now = options.now ?? new Date();
  const notBefore = new Date(now.getTime() - 60_000);
  const notAfter = new Date(now.getTime() + (options.validityMs ?? 5 * 60_000));
  const principal = seq(
    explicit(0, general(ca.realm)),
    explicit(1, seq(explicit(0, int(1n)), explicit(1, seq(...name_.split('/').map(general))))),
  );
  // otherName [0] IMPLICIT { type-id, [0] EXPLICIT value }
  const otherName = tlv(0xa0, Buffer.concat([oid('1.3.6.1.5.2.2'), explicit(0, principal)]));
  const serial = BigInt(`0x${randomBytes(16).toString('hex')}`) >> 1n;
  const tbs = seq(
    explicit(0, int(2n)),
    int(serial | (1n << 126n)),
    ECDSA_SHA256,
    nameOf(ca),
    seq(time(notBefore), time(notAfter)),
    name(ca.realm, name_),
    subjectSpki,
    explicit(
      3,
      seq(
        ext('2.5.29.19', true, seq()),
        ext('2.5.29.15', true, bits(Buffer.from([0x80]), 7)),
        ext('2.5.29.37', false, seq(oid(options.eku ?? '1.3.6.1.5.2.3.4'))),
        ext('2.5.29.14', false, byteString(keyId(subjectSpki))),
        ext('2.5.29.35', false, seq(tlv(0x80, keyId(ca.spki)))),
        ext('2.5.29.17', false, seq(otherName)),
      ),
    ),
  );
  return { pem: pem(seq(tbs, ECDSA_SHA256, bits(sign('sha256', tbs, ca.key)))), notAfter };
}

const nameOf = (ca: Authority) => name(ca.realm, 'graal-kdc PKINIT CA');
