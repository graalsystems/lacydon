// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { warehouseManageEn } from '@/i18n/locales/gestures.en';
import { warehouseManageFr } from '@/i18n/locales/gestures.fr';
import type { ContractDataWarehouse } from './warehouse-api';
import {
  toWarehouseEditPayload,
  toWarehousePayload,
  warehouseDefaults,
  warehouseEditValues,
  warehouseSchema,
} from './warehouse-forms';

const t = ((key: string) => key) as unknown as TFunction;
const schema = warehouseSchema(t);

describe('creating a warehouse', () => {
  it('ADR 0104: no more platform Trino — without infrastructure, a Trino is refused before sending', () => {
    const values = {
      ...warehouseDefaults(),
      name: 'conso-sql',
      description: 'Requêtes',
      labels: { domain: 'energie' },
    };
    expect(warehouseDefaults()['engine']).toBe('trino');
    const result = schema.safeParse(values);
    expect(result.success).toBe(false);
    const paths = result.success ? [] : result.error.issues.map((issue) => issue.path.join('.'));
    expect(paths).toEqual(['infrastructure']);
  });

  it('the Trino option no longer offers “Trino (platform)”, in French as in English', () => {
    expect(warehouseManageFr.engineOptions.trino).not.toMatch(/platform/iu);
    expect(warehouseManageEn.engineOptions.trino).not.toMatch(/platform/iu);
    expect(warehouseManageFr.newSubtitle).not.toMatch(/Trino de la plateforme/iu);
  });

  it('external database: host, database, user and password required', () => {
    const result = schema.safeParse({ ...warehouseDefaults(), name: 'pg', engine: 'postgresql' });
    expect(result.success).toBe(false);
    const paths = result.success ? [] : result.error.issues.map((issue) => issue.path.join('.'));
    expect(paths).toEqual(expect.arrayContaining(['host', 'database', 'username', 'password']));
  });

  it('external database: default port of the engine, encryption only if chosen', () => {
    const values = {
      ...warehouseDefaults(),
      name: 'referentiel',
      engine: 'mysql',
      host: 'mysql.internal.example',
      database: 'ref',
      username: 'reader',
      password: 'dummy-password',
      sslMode: 'require',
    };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toWarehousePayload(values)).toEqual({
      name: 'referentiel',
      type: 'external',
      username: 'reader',
      password: 'dummy-password',
      options: {
        type: 'mysql',
        host: 'mysql.internal.example',
        port: 3306,
        database: 'ref',
        ssl_mode: 'require',
      },
    });
  });

  it('DB2: external database by host, port 50000 by default', () => {
    const values = {
      ...warehouseDefaults(),
      name: 'accounting-db2',
      engine: 'db2',
      host: 'db2.internal.example',
      database: 'BLUDB',
      schema: 'ACCOUNTING',
      username: 'reader',
      password: 'dummy-password',
      sslMode: 'verify',
    };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toWarehousePayload(values)).toEqual({
      name: 'accounting-db2',
      type: 'external',
      username: 'reader',
      password: 'dummy-password',
      options: {
        type: 'db2',
        host: 'db2.internal.example',
        port: 50000,
        database: 'BLUDB',
        schema: 'ACCOUNTING',
        ssl_mode: 'verify',
      },
    });
  });

  it('Snowflake: an account, no host or encryption; compute warehouse and role optional', () => {
    const values = {
      ...warehouseDefaults(),
      name: 'ventes-sf',
      engine: 'snowflake',
      host: 'ignore.example',
      sslMode: 'disable',
      account: 'acme-prod',
      computeWarehouse: 'COMPUTE_WH',
      role: 'ANALYST',
      database: 'ANALYTICS',
      schema: 'PUBLIC',
      username: 'GRAAL_READER',
      password: 'dummy-password',
    };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toWarehousePayload(values)).toEqual({
      name: 'ventes-sf',
      type: 'external',
      username: 'GRAAL_READER',
      password: 'dummy-password',
      options: {
        type: 'snowflake',
        account: 'acme-prod',
        port: 443,
        database: 'ANALYTICS',
        schema: 'PUBLIC',
        warehouse: 'COMPUTE_WH',
        role: 'ANALYST',
        authentication: 'password',
      },
    });
  });

  it('Snowflake with key pair: the private key is sent as a secret, the password is not required', () => {
    const base = {
      ...warehouseDefaults(),
      name: 'ventes-sf',
      engine: 'snowflake',
      account: 'xy12345.eu-west-1',
      database: 'ANALYTICS',
      username: 'GRAAL_SERVICE',
      authentication: 'key_pair',
    };
    const missing = schema.safeParse(base);
    expect(missing.success).toBe(false);
    const paths = missing.success ? [] : missing.error.issues.map((issue) => issue.path.join('.'));
    expect(paths).toEqual(['privateKey']);
    const values = { ...base, privateKey: 'dummy-key-pkcs8', password: 'not-sent' };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toWarehousePayload(values)).toMatchObject({
      password: 'dummy-key-pkcs8',
      options: { type: 'snowflake', account: 'xy12345.eu-west-1', authentication: 'key_pair' },
    });
  });

  it('Snowflake: account required and checked, compute warehouse and role as unquoted identifiers', () => {
    const base = {
      ...warehouseDefaults(),
      name: 'sf',
      engine: 'snowflake',
      database: 'D',
      username: 'u',
      password: 'p',
    };
    const issues = (values: Record<string, unknown>) => {
      const result = schema.safeParse(values);
      return result.success ? [] : result.error.issues.map((issue) => issue.path.join('.'));
    };
    expect(issues(base)).toEqual(['account']);
    expect(issues({ ...base, account: 'acme?authenticator=externalbrowser' })).toEqual(['account']);
    expect(issues({ ...base, account: 'acme', computeWarehouse: 'WH;DROP', role: 'R x' })).toEqual([
      'computeWarehouse',
      'role',
    ]);
    expect(issues({ ...base, account: 'acme' })).toEqual([]);
  });

  it('refuses a host with a scheme or a port out of bounds', () => {
    const base = {
      ...warehouseDefaults(),
      name: 'pg',
      engine: 'postgresql',
      database: 'd',
      username: 'u',
      password: 'p',
    };
    expect(schema.safeParse({ ...base, host: 'https://pg.example' }).success).toBe(false);
    expect(schema.safeParse({ ...base, host: 'pg.example', port: 70000 }).success).toBe(false);
    expect(schema.safeParse({ ...base, host: '10.0.0.5', port: 5433 }).success).toBe(true);
  });
});

describe('definition of a warehouse', () => {
  const warehouse: ContractDataWarehouse = {
    id: 'dwh_trino_conso',
    name: 'conso-trino',
    type: 'managed',
    options: { type: 'trino' },
    labels: { domain: 'energie' },
  };

  it('reopened without changes: no patch; options never touched', () => {
    const values = warehouseEditValues(warehouse);
    expect(toJsonPatch(warehouse, toWarehouseEditPayload(warehouse, values))).toEqual([]);
    const operations = toJsonPatch(
      warehouse,
      toWarehouseEditPayload(warehouse, {
        ...values,
        name: 'conso-sql',
        description: 'Requêtes',
        labels: {},
      }),
    );
    expect(operations).toEqual(
      expect.arrayContaining([
        { op: 'replace', path: '/name', value: 'conso-sql' },
        { op: 'add', path: '/description', value: 'Requêtes' },
        { op: 'remove', path: '/labels' },
      ]),
    );
    expect(operations.some((operation) => operation.path.startsWith('/options'))).toBe(false);
  });
});
