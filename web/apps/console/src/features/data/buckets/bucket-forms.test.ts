// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import type { ContractBucket } from './bucket-api';
import {
  bucketDefaults,
  bucketEditValues,
  bucketSchema,
  folderSchema,
  isAzurePath,
  isFolderName,
  toBucketEditPayload,
  toBucketPayload,
} from './bucket-forms';

const t = ((key: string) => key) as unknown as TFunction;

describe('déclarer un bucket S3', () => {
  const values = {
    ...bucketDefaults(),
    name: 'mesures-brutes',
    path: 's3://mesures-brutes/2026',
    endpoint: 'https://s3.fr-par.example.com',
    region: 'fr-par',
    accessKey: 'cle-factice',
    secretKey: 'valeur-factice',
    labels: { domaine: 'reseau' },
  };

  it('corps du contrat : une S3Uri, clés transmises une fois, champs vides omis', () => {
    expect(bucketSchema(t).safeParse(values).success).toBe(true);
    expect(toBucketPayload(values)).toEqual({
      name: 'mesures-brutes',
      labels: { domaine: 'reseau' },
      uri: {
        type: 's3',
        path: 's3://mesures-brutes/2026',
        endpoint: 'https://s3.fr-par.example.com',
        region: 'fr-par',
        access_key: 'cle-factice',
        secret_key: 'valeur-factice',
      },
    });
  });

  it('refuse un emplacement sans s3://, un point d’accès sans schéma, des clés absentes', () => {
    const schema = bucketSchema(t);
    expect(schema.safeParse({ ...values, path: 'mesures-brutes' }).success).toBe(false);
    expect(schema.safeParse({ ...values, endpoint: 's3.example.com' }).success).toBe(false);
    expect(schema.safeParse({ ...values, secretKey: '' }).success).toBe(false);
  });
});

describe('déclarer un bucket Azure', () => {
  const base = {
    ...bucketDefaults(),
    name: 'mesures-azure',
    type: 'azure',
    azurePath: 'https://compteexemple.blob.core.windows.net/graal-preuve/mesures',
  };

  it('clé du compte : une AzureUri avec account_key seul, rien de S3', () => {
    const values = { ...base, accountKey: ' cle-factice ' };
    expect(bucketSchema(t).safeParse(values).success).toBe(true);
    expect(toBucketPayload(values)).toEqual({
      name: 'mesures-azure',
      uri: {
        type: 'azure',
        path: 'https://compteexemple.blob.core.windows.net/graal-preuve/mesures',
        account_key: 'cle-factice',
      },
    });
  });

  it('principal de service : tenant, client et secret, pas de clé du compte', () => {
    const values = {
      ...base,
      azurePath: 'abfss://graal-preuve@compteexemple.dfs.core.windows.net',
      azureAuth: 'servicePrincipal',
      accountKey: 'ignorée',
      tenantId: 'contoso.onmicrosoft.com',
      clientId: '00000000-0000-0000-0000-000000000001',
      clientSecret: 'valeur-factice',
    };
    expect(bucketSchema(t).safeParse(values).success).toBe(true);
    expect(toBucketPayload(values).uri).toEqual({
      type: 'azure',
      path: 'abfss://graal-preuve@compteexemple.dfs.core.windows.net',
      tenant_id: 'contoso.onmicrosoft.com',
      client_id: '00000000-0000-0000-0000-000000000001',
      client_secret: 'valeur-factice',
    });
  });

  it('les champs S3 masqués ne sont pas exigés ; ceux d’Azure le sont, sur LEUR champ', () => {
    const schema = bucketSchema(t);
    const failed = (values: Record<string, unknown>) => {
      const result = schema.safeParse(values);
      return result.success ? [] : result.error.issues.map((issue) => String(issue.path[0]));
    };
    expect(failed({ ...base, accountKey: 'x' })).toEqual([]);
    expect(failed({ ...base })).toEqual(['accountKey']);
    expect(failed({ ...base, azureAuth: 'servicePrincipal' })).toEqual([
      'tenantId',
      'clientId',
      'clientSecret',
    ]);
    expect(
      failed({
        ...base,
        azureAuth: 'servicePrincipal',
        tenantId: '../common',
        clientId: 'c',
        clientSecret: 's',
      }),
    ).toEqual(['tenantId']);
  });

  it('refuse un emplacement qui n’est pas un conteneur Azure, ou qui remonte', () => {
    for (const azurePath of [
      's3://graal-preuve',
      'https://compteexemple.blob.core.windows.net',
      'https://10.0.0.1/graal-preuve',
      'https://compteexemple.blob.core.windows.net/Graal-Preuve',
      'https://compteexemple.blob.core.windows.net/graal-preuve/../autre',
      'abfss://graal-preuve@compteexemple.svc.cluster.local/x',
    ])
      expect(isAzurePath(azurePath), azurePath).toBe(false);
    expect(isAzurePath('wasbs://graal-preuve@compteexemple.blob.core.windows.net/a/..b')).toBe(true);
  });
});

describe('définition d’un bucket', () => {
  const bucket: ContractBucket = {
    id: 'bkt_energie_demo',
    name: 'energie-demo',
    uri: { type: 's3', path: 's3://energie-demo', endpoint: 'http://seaweedfs:8333', region: 'us-east-1' },
    labels: { domaine: 'energie' },
  };

  it('sans modification : aucun patch', () => {
    expect(toJsonPatch(bucket, toBucketEditPayload(bucket, bucketEditValues(bucket)))).toEqual([]);
  });

  it('point d’accès et région se changent, l’emplacement jamais', () => {
    const operations = toJsonPatch(
      bucket,
      toBucketEditPayload(bucket, {
        ...bucketEditValues(bucket),
        endpoint: 'https://s3.fr-par.example.com',
        region: '',
      }),
    );
    expect(operations).toEqual(
      expect.arrayContaining([
        { op: 'replace', path: '/uri/endpoint', value: 'https://s3.fr-par.example.com' },
        { op: 'remove', path: '/uri/region' },
      ]),
    );
    expect(operations.some((operation) => operation.path === '/uri/path')).toBe(false);
  });

  it('un bucket managé : ni point d’accès ni région touchés', () => {
    const managed: ContractBucket = { ...bucket, uri: { type: 'managed', path: 's3://modeles' } };
    const operations = toJsonPatch(
      managed,
      toBucketEditPayload(managed, {
        ...bucketEditValues(managed),
        endpoint: 'https://x.example',
        name: 'm',
      }),
    );
    expect(operations).toEqual([{ op: 'replace', path: '/name', value: 'm' }]);
  });
});

describe('nouveau dossier', () => {
  it('un seul niveau, sans espace en bord, ni . ni ..', () => {
    expect(isFolderName('archives')).toBe(true);
    expect(isFolderName('2026 T4')).toBe(true);
    for (const bad of ['', 'a/b', ' archives', 'archives ', '.', '..']) expect(isFolderName(bad)).toBe(false);
    expect(folderSchema(t).safeParse({ name: 'a/b' }).success).toBe(false);
  });
});
