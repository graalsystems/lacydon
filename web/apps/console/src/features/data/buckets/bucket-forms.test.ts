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

describe('declare an S3 bucket', () => {
  const values = {
    ...bucketDefaults(),
    name: 'raw-measurements',
    path: 's3://raw-measurements/2026',
    endpoint: 'https://s3.fr-par.example.com',
    region: 'fr-par',
    accessKey: 'dummy-key',
    secretKey: 'dummy-value',
    labels: { domain: 'reseau' },
  };

  it('contract body: an S3Uri, keys passed once, empty fields omitted', () => {
    expect(bucketSchema(t).safeParse(values).success).toBe(true);
    expect(toBucketPayload(values)).toEqual({
      name: 'raw-measurements',
      labels: { domain: 'reseau' },
      uri: {
        type: 's3',
        path: 's3://raw-measurements/2026',
        endpoint: 'https://s3.fr-par.example.com',
        region: 'fr-par',
        access_key: 'dummy-key',
        secret_key: 'dummy-value',
      },
    });
  });

  it('refuses a location without s3://, an endpoint without a scheme, missing keys', () => {
    const schema = bucketSchema(t);
    expect(schema.safeParse({ ...values, path: 'raw-measurements' }).success).toBe(false);
    expect(schema.safeParse({ ...values, endpoint: 's3.example.com' }).success).toBe(false);
    expect(schema.safeParse({ ...values, secretKey: '' }).success).toBe(false);
  });
});

describe('declare an Azure bucket', () => {
  const base = {
    ...bucketDefaults(),
    name: 'measurements-azure',
    type: 'azure',
    azurePath: 'https://exampleaccount.blob.core.windows.net/graal-proof/measurements',
  };

  it('account key: an AzureUri with account_key only, nothing from S3', () => {
    const values = { ...base, accountKey: ' dummy-key ' };
    expect(bucketSchema(t).safeParse(values).success).toBe(true);
    expect(toBucketPayload(values)).toEqual({
      name: 'measurements-azure',
      uri: {
        type: 'azure',
        path: 'https://exampleaccount.blob.core.windows.net/graal-proof/measurements',
        account_key: 'dummy-key',
      },
    });
  });

  it('service principal: tenant, client and secret, no account key', () => {
    const values = {
      ...base,
      azurePath: 'abfss://graal-proof@exampleaccount.dfs.core.windows.net',
      azureAuth: 'servicePrincipal',
      accountKey: 'ignorée',
      tenantId: 'contoso.onmicrosoft.com',
      clientId: '00000000-0000-0000-0000-000000000001',
      clientSecret: 'dummy-value',
    };
    expect(bucketSchema(t).safeParse(values).success).toBe(true);
    expect(toBucketPayload(values).uri).toEqual({
      type: 'azure',
      path: 'abfss://graal-proof@exampleaccount.dfs.core.windows.net',
      tenant_id: 'contoso.onmicrosoft.com',
      client_id: '00000000-0000-0000-0000-000000000001',
      client_secret: 'dummy-value',
    });
  });

  it('hidden S3 fields are not required; the Azure ones are, on THEIR field', () => {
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

  it('refuses a location that is not an Azure container, or that goes up', () => {
    for (const azurePath of [
      's3://graal-proof',
      'https://exampleaccount.blob.core.windows.net',
      'https://10.0.0.1/graal-proof',
      'https://exampleaccount.blob.core.windows.net/Graal-Proof',
      'https://exampleaccount.blob.core.windows.net/graal-proof/../other',
      'abfss://graal-proof@exampleaccount.svc.cluster.local/x',
    ])
      expect(isAzurePath(azurePath), azurePath).toBe(false);
    expect(isAzurePath('wasbs://graal-proof@exampleaccount.blob.core.windows.net/a/..b')).toBe(true);
  });
});

describe('definition of a bucket', () => {
  const bucket: ContractBucket = {
    id: 'bkt_energie_demo',
    name: 'energie-demo',
    uri: { type: 's3', path: 's3://energie-demo', endpoint: 'http://seaweedfs:8333', region: 'us-east-1' },
    labels: { domain: 'energie' },
  };

  it('without changes: no patch', () => {
    expect(toJsonPatch(bucket, toBucketEditPayload(bucket, bucketEditValues(bucket)))).toEqual([]);
  });

  it('endpoint and region can change, the location never', () => {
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

  it('a managed bucket: neither endpoint nor region touched', () => {
    const managed: ContractBucket = { ...bucket, uri: { type: 'managed', path: 's3://models' } };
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

describe('new folder', () => {
  it('a single level, without edge spaces, neither . nor ..', () => {
    expect(isFolderName('archives')).toBe(true);
    expect(isFolderName('2026 T4')).toBe(true);
    for (const bad of ['', 'a/b', ' archives', 'archives ', '.', '..']) expect(isFolderName(bad)).toBe(false);
    expect(folderSchema(t).safeParse({ name: 'a/b' }).success).toBe(false);
  });
});
