// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import type { ContractProject } from '@/api/contract';
import { projectSettingsSchema, projectSettingsValues, toProjectSettingsPayload } from './project-settings';

/** A color of the OLD console (data stored in `badge`), not an interface color. */
const legacyColor = (digits: string) => `#${digits}`;

const project: ContractProject = {
  id: 'prj_conso',
  name: 'conso-energie',
  description: 'Consommation régionale.',
  owner: 'Camille Martin',
  badge: 'primary',
  labels: { domain: 'energie' },
};

const patchFor = (values: Record<string, unknown>) =>
  toJsonPatch(project, toProjectSettingsPayload(project, { ...projectSettingsValues(project), ...values }));

describe('project settings', () => {
  it('reopened without changes: no patch', () => {
    expect(patchFor({})).toEqual([]);
  });

  it('rename and change labels: targeted replacements, the marker is not touched', () => {
    const operations = patchFor({ name: 'conso-v2', labels: { domain: 'energie', criticite: 'high' } });
    expect(operations).toEqual(
      expect.arrayContaining([
        { op: 'replace', path: '/name', value: 'conso-v2' },
        { op: 'add', path: '/labels/criticite', value: 'high' },
      ]),
    );
    expect(operations.some((operation) => operation.path === '/badge')).toBe(false);
  });

  it('emptying the description and labels removes them', () => {
    const operations = patchFor({ description: '  ', labels: {} });
    expect(operations).toEqual(
      expect.arrayContaining([
        { op: 'remove', path: '/description' },
        { op: 'remove', path: '/labels' },
      ]),
    );
  });

  it('a marker inherited from the old console (#hex) stays as is, even when renaming the project', () => {
    const legacy = { ...project, badge: legacyColor('1a2b3c') };
    const values = projectSettingsValues(legacy);
    expect(toJsonPatch(legacy, toProjectSettingsPayload(legacy, values))).toEqual([]);
    expect(toJsonPatch(legacy, toProjectSettingsPayload(legacy, { ...values, name: 'conso-v2' }))).toEqual([
      { op: 'replace', path: '/name', value: 'conso-v2' },
    ]);
  });

  it('the schema refuses a badly formatted name and unreadable labels', () => {
    const schema = projectSettingsSchema();
    const valid = projectSettingsValues(project);
    expect(schema.safeParse(valid).success).toBe(true);
    expect(schema.safeParse({ ...valid, name: 'Nom Avec Espaces' }).success).toBe(false);
    expect(schema.safeParse({ ...valid, labels: { 'clé accentuée': '1' } }).success).toBe(false);
  });
});
