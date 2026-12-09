// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { warehouseManageEn } from '@/i18n/locales/gestes.en';
import { warehouseManageFr } from '@/i18n/locales/gestes.fr';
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

describe('création d’un entrepôt', () => {
  it('ADR 0104 : plus de Trino de la plateforme — sans infrastructure, un Trino est refusé avant l’envoi', () => {
    const values = {
      ...warehouseDefaults(),
      name: 'conso-sql',
      description: 'Requêtes',
      labels: { domaine: 'energie' },
    };
    expect(warehouseDefaults()['engine']).toBe('trino');
    const result = schema.safeParse(values);
    expect(result.success).toBe(false);
    const paths = result.success ? [] : result.error.issues.map((issue) => issue.path.join('.'));
    expect(paths).toEqual(['infrastructure']);
  });

  it('l’option Trino ne propose plus « Trino (plateforme) », en français comme en anglais', () => {
    expect(warehouseManageFr.engineOptions.trino).not.toMatch(/plateforme/iu);
    expect(warehouseManageEn.engineOptions.trino).not.toMatch(/platform/iu);
    expect(warehouseManageFr.newSubtitle).not.toMatch(/Trino de la plateforme/iu);
  });

  it('base externe : hôte, base, utilisateur et mot de passe exigés', () => {
    const result = schema.safeParse({ ...warehouseDefaults(), name: 'pg', engine: 'postgresql' });
    expect(result.success).toBe(false);
    const paths = result.success ? [] : result.error.issues.map((issue) => issue.path.join('.'));
    expect(paths).toEqual(expect.arrayContaining(['host', 'database', 'username', 'password']));
  });

  it('base externe : port par défaut du moteur, chiffrement seulement s’il est choisi', () => {
    const values = {
      ...warehouseDefaults(),
      name: 'referentiel',
      engine: 'mysql',
      host: 'mysql.interne.example',
      database: 'ref',
      username: 'lecteur',
      password: 'mot-de-passe-factice',
      sslMode: 'require',
    };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toWarehousePayload(values)).toEqual({
      name: 'referentiel',
      type: 'external',
      username: 'lecteur',
      password: 'mot-de-passe-factice',
      options: {
        type: 'mysql',
        host: 'mysql.interne.example',
        port: 3306,
        database: 'ref',
        ssl_mode: 'require',
      },
    });
  });

  it('DB2 : base externe par hôte, port 50000 par défaut', () => {
    const values = {
      ...warehouseDefaults(),
      name: 'compta-db2',
      engine: 'db2',
      host: 'db2.interne.example',
      database: 'BLUDB',
      schema: 'COMPTA',
      username: 'lecteur',
      password: 'mot-de-passe-factice',
      sslMode: 'verify',
    };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toWarehousePayload(values)).toEqual({
      name: 'compta-db2',
      type: 'external',
      username: 'lecteur',
      password: 'mot-de-passe-factice',
      options: {
        type: 'db2',
        host: 'db2.interne.example',
        port: 50000,
        database: 'BLUDB',
        schema: 'COMPTA',
        ssl_mode: 'verify',
      },
    });
  });

  it('Snowflake : un compte, ni hôte ni chiffrement ; entrepôt de calcul et rôle facultatifs', () => {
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
      password: 'mot-de-passe-factice',
    };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toWarehousePayload(values)).toEqual({
      name: 'ventes-sf',
      type: 'external',
      username: 'GRAAL_READER',
      password: 'mot-de-passe-factice',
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

  it('Snowflake par paire de clés : la clé privée part comme secret, le mot de passe n’est pas exigé', () => {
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
    const values = { ...base, privateKey: 'clé-factice-pkcs8', password: 'non-envoyé' };
    expect(schema.safeParse(values).success).toBe(true);
    expect(toWarehousePayload(values)).toMatchObject({
      password: 'clé-factice-pkcs8',
      options: { type: 'snowflake', account: 'xy12345.eu-west-1', authentication: 'key_pair' },
    });
  });

  it('Snowflake : compte exigé et contrôlé, entrepôt de calcul et rôle en identifiants non quotés', () => {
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

  it('refuse un hôte avec schéma ou un port hors bornes', () => {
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

describe('définition d’un entrepôt', () => {
  const warehouse: ContractDataWarehouse = {
    id: 'dwh_trino_conso',
    name: 'conso-trino',
    type: 'managed',
    options: { type: 'trino' },
    labels: { domaine: 'energie' },
  };

  it('rouverte sans modification : aucun patch ; options jamais touchées', () => {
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
