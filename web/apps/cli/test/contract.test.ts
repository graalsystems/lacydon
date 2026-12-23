// SPDX-License-Identifier: Apache-2.0
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { HELP, VERSION } from '../src/cli.ts';

/**
 * The CLI reads the contract fields without the generated client (no runtime dependency): this test ties them
 * to `backend/protocol/src/main/resources/merged.yaml`, already materialized by the CI clone
 * (`SPARSE_DIRS`). A field renamed on the server side fails this test, not a `graal kinit` on a workstation.
 */
const merged = parse(
  readFileSync(
    fileURLToPath(new URL('../../../../backend/protocol/src/main/resources/merged.yaml', import.meta.url)),
    'utf8',
  ),
) as {
  paths: Record<string, Record<string, { operationId?: string; responses?: Record<string, unknown> }>>;
  components: { schemas: Record<string, { properties?: Record<string, unknown>; required?: string[] }> };
};

describe('contract of the me/* routes', () => {
  it('GET /kerberos/kdc/me/client-config returns the fields the CLI reads (proxy_url optional)', () => {
    const op = merged.paths['/kerberos/kdc/me/client-config']?.['get'];
    expect(op?.operationId).toBe('getKerberosClientConfig');
    expect(Object.keys(op?.responses ?? {})).toEqual(
      expect.arrayContaining(['200', '403', '404', '409', '501']),
    );
    const props = Object.keys(merged.components.schemas['KerberosClientConfig']?.properties ?? {});
    expect(props).toEqual(
      expect.arrayContaining(['realm', 'kdc', 'proxy_url', 'ca_pem', 'krb5_conf', 'principal']),
    );
  });

  it('POST /kerberos/kdc/me/certificate: public_key as input, principal and certificate_pem as output', () => {
    const op = merged.paths['/kerberos/kdc/me/certificate']?.['post'];
    expect(op?.operationId).toBe('issueKerberosUserCertificate');
    expect(merged.components.schemas['KerberosCertificateRequest']?.required).toEqual(['public_key']);
    const props = Object.keys(merged.components.schemas['KerberosCertificate']?.properties ?? {});
    expect(props).toEqual(expect.arrayContaining(['principal', 'certificate_pem', 'not_after']));
  });

  it('the public tenant → realm lookup exists', () => {
    expect(merged.paths['/tenants/{tenantId}?attribute=realm']?.['get']?.operationId).toBe(
      'findRealmByTenantId',
    );
  });
});

describe('help and version', () => {
  it('the displayed version is the package’s; the help names the exit codes', () => {
    const pkg = JSON.parse(readFileSync(new URL('../package.json', import.meta.url), 'utf8')) as {
      version: string;
    };
    expect(VERSION).toBe(pkg.version);
    for (const code of [
      '0 ok',
      '3 not signed in',
      '4 refused',
      '5 turned off',
      '6 MIT Kerberos',
      '7 kinit',
      '8 network',
    ]) {
      expect(HELP).toContain(code);
    }
  });
});
