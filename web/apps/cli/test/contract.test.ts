// SPDX-License-Identifier: Apache-2.0
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { describe, expect, it } from 'vitest';
import { parse } from 'yaml';
import { HELP, VERSION } from '../src/cli.ts';

/**
 * La CLI lit les champs du contrat sans le client généré (aucune dépendance d'exécution) : ce test les
 * relie à `backend/protocol/src/main/resources/merged.yaml`, déjà matérialisé par le clone de la CI
 * (`SPARSE_DIRS`). Un champ renommé côté serveur fait échouer ce test, pas un `graal kinit` sur un poste.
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

describe('contrat des routes me/*', () => {
  it('GET /kerberos/kdc/me/client-config rend les champs que lit la CLI (proxy_url facultatif)', () => {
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

  it('POST /kerberos/kdc/me/certificate : public_key en entrée, principal et certificate_pem en sortie', () => {
    const op = merged.paths['/kerberos/kdc/me/certificate']?.['post'];
    expect(op?.operationId).toBe('issueKerberosUserCertificate');
    expect(merged.components.schemas['KerberosCertificateRequest']?.required).toEqual(['public_key']);
    const props = Object.keys(merged.components.schemas['KerberosCertificate']?.properties ?? {});
    expect(props).toEqual(expect.arrayContaining(['principal', 'certificate_pem', 'not_after']));
  });

  it('le lookup public tenant → realm existe', () => {
    expect(merged.paths['/tenants/{tenantId}?attribute=realm']?.['get']?.operationId).toBe(
      'findRealmByTenantId',
    );
  });
});

describe('aide et version', () => {
  it('la version affichée est celle du paquet ; l’aide nomme les codes de sortie', () => {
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
