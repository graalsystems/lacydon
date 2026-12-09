// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import {
  createDefaults,
  createFields,
  createSchema,
  editDefaults,
  editFields,
  editSchema,
  toCreatePayload,
  toEditPayload,
} from './catalog-forms';

const issues = (result: {
  success: boolean;
  error?: { issues: { path: PropertyKey[]; message: string }[] };
}) => Object.fromEntries((result.error?.issues ?? []).map((issue) => [issue.path.join('.'), issue.message]));

describe('catalogue — schémas de création', () => {
  it('le nom technique suit le validateur du legacy : minuscules, chiffres et « _ »', () => {
    const schema = createSchema('layer');
    expect(schema.safeParse({ technicalName: 'curated' }).success).toBe(true);
    expect(schema.safeParse({ technicalName: 'energie_demo_2026' }).success).toBe(true);
    expect(issues(schema.safeParse({ technicalName: '' }))).toEqual({ technicalName: 'required' });
    expect(issues(schema.safeParse({ technicalName: 'Curated' }))).toEqual({ technicalName: 'invalid' });
    expect(issues(schema.safeParse({ technicalName: 'conso-temp' }))).toEqual({ technicalName: 'invalid' });
    expect(issues(schema.safeParse({ technicalName: 'a'.repeat(64) }))).toEqual({ technicalName: 'tooLong' });
  });

  it('une table accepte un emplacement vide ou une URI, pas un chemin nu', () => {
    const schema = createSchema('table');
    expect(schema.safeParse({ technicalName: 't', uri: '' }).success).toBe(true);
    expect(schema.safeParse({ technicalName: 't', uri: 's3://energie-demo/curated/t/' }).success).toBe(true);
    expect(issues(schema.safeParse({ technicalName: 't', uri: 'curated/t/' }))).toEqual({ uri: 'invalid' });
  });

  it('un champ exige son type', () => {
    const schema = createSchema('field');
    expect(issues(schema.safeParse({ technicalName: 'tmoy', fieldType: ' ' }))).toEqual({
      fieldType: 'required',
    });
    expect(schema.safeParse({ technicalName: 'tmoy', fieldType: 'double', nullable: true }).success).toBe(
      true,
    );
  });
});

describe('catalogue — corps envoyés au contrat', () => {
  it('le libellé retombe sur le nom technique ; une description vide n’est pas envoyée', () => {
    expect(toCreatePayload('layer', { ...createDefaults('layer'), technicalName: ' gold ' })).toEqual({
      technical_name: 'gold',
      name: 'gold',
    });
    expect(
      toCreatePayload('database', { technicalName: 'meteo', name: 'Météo', description: 'Stations.' }),
    ).toEqual({ technical_name: 'meteo', name: 'Météo', description: 'Stations.' });
  });

  it('une table porte emplacement, type et format (`Table1`)', () => {
    expect(
      toCreatePayload('table', {
        ...createDefaults('table'),
        technicalName: 'conso_mensuelle',
        uri: 's3://energie-demo/curated/conso_mensuelle/',
        format: 'iceberg',
      }),
    ).toEqual({
      technical_name: 'conso_mensuelle',
      name: 'conso_mensuelle',
      uri: 's3://energie-demo/curated/conso_mensuelle/',
      type: 'file',
      format: 'iceberg',
    });
  });

  it('un champ porte son type et `nullable` (vrai par défaut)', () => {
    expect(
      toCreatePayload('field', { ...createDefaults('field'), technicalName: 'tmoy', fieldType: 'double' }),
    ).toEqual({ technical_name: 'tmoy', name: 'tmoy', type: 'double', nullable: true });
    expect(
      toCreatePayload('field', { technicalName: 'date', fieldType: 'date32[day]', nullable: false }).nullable,
    ).toBe(false);
  });
});

describe('catalogue — édition en JSON Patch', () => {
  const table = {
    id: 'c4a9',
    technical_name: 'eco2mix',
    name: 'eco2mix',
    description: 'Moyenne quotidienne.',
    uri: 's3://energie-demo/raw/eco2mix/',
    type: 'file',
    format: 'parquet',
    created: '2026-09-21T10:00:00Z',
  };

  it('sans modification, aucune opération ; le nom technique et l’identifiant ne bougent jamais', () => {
    expect(toJsonPatch(table, toEditPayload('table', table, editDefaults('table', table)))).toEqual([]);
    const edited = toEditPayload('table', table, { ...editDefaults('table', table), format: 'iceberg' });
    expect(toJsonPatch(table, edited)).toEqual([{ op: 'replace', path: '/format', value: 'iceberg' }]);
  });

  it('un champ vidé est RETIRÉ (remove), pas mis à chaîne vide ; un libellé vidé retombe sur le nom technique', () => {
    const operations = toJsonPatch(
      table,
      toEditPayload('table', table, { ...editDefaults('table', table), description: '', name: '' }),
    );
    expect(operations).toEqual([{ op: 'remove', path: '/description' }]);
  });

  it('un champ bascule `nullable`', () => {
    const field = { id: 'f1', technical_name: 'tmoy', name: 'tmoy', type: 'double', nullable: true };
    expect(
      toJsonPatch(field, toEditPayload('field', field, { ...editDefaults('field', field), nullable: false })),
    ).toEqual([{ op: 'replace', path: '/nullable', value: false }]);
    expect(editSchema('field').safeParse({ fieldType: '' }).success).toBe(false);
  });
});

describe('catalogue — champs des formulaires', () => {
  const t = ((key: string) => key) as never;

  it('création : nom technique requis en tête, puis les champs propres au niveau', () => {
    expect(createFields('layer', t).map((field) => field.name)).toEqual([
      'technicalName',
      'name',
      'description',
    ]);
    expect(createFields('table', t).map((field) => field.name)).toEqual([
      'technicalName',
      'name',
      'description',
      'uri',
      'tableType',
      'format',
    ]);
    expect(createFields('field', t).find((field) => field.name === 'technicalName')?.required).toBe(true);
  });

  it('édition : le nom technique n’est jamais un champ éditable', () => {
    for (const level of ['layer', 'database', 'table', 'field'] as const)
      expect(editFields(level, t).some((field) => field.name === 'technicalName')).toBe(false);
  });
});
