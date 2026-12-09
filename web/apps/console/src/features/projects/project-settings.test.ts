// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import type { ContractProject } from '@/api/contract';
import { projectSettingsSchema, projectSettingsValues, toProjectSettingsPayload } from './project-settings';

/** Une couleur de l'ANCIENNE console (donnée stockée dans `badge`), pas une couleur d'interface. */
const legacyColor = (digits: string) => `#${digits}`;

const project: ContractProject = {
  id: 'prj_conso',
  name: 'conso-energie',
  description: 'Consommation régionale.',
  owner: 'Camille Martin',
  badge: 'primary',
  labels: { domaine: 'energie' },
};

const patchFor = (values: Record<string, unknown>) =>
  toJsonPatch(project, toProjectSettingsPayload(project, { ...projectSettingsValues(project), ...values }));

describe('réglages du projet', () => {
  it('rouvert sans modification : aucun patch', () => {
    expect(patchFor({})).toEqual([]);
  });

  it('renommer et changer les étiquettes : des remplacements ciblés, le repère n’est pas touché', () => {
    const operations = patchFor({ name: 'conso-v2', labels: { domaine: 'energie', criticite: 'haute' } });
    expect(operations).toEqual(
      expect.arrayContaining([
        { op: 'replace', path: '/name', value: 'conso-v2' },
        { op: 'add', path: '/labels/criticite', value: 'haute' },
      ]),
    );
    expect(operations.some((operation) => operation.path === '/badge')).toBe(false);
  });

  it('vider la description et les étiquettes les retire', () => {
    const operations = patchFor({ description: '  ', labels: {} });
    expect(operations).toEqual(
      expect.arrayContaining([
        { op: 'remove', path: '/description' },
        { op: 'remove', path: '/labels' },
      ]),
    );
  });

  it('un repère hérité de l’ancienne console (#hex) reste tel quel, même en renommant le projet', () => {
    const legacy = { ...project, badge: legacyColor('1a2b3c') };
    const values = projectSettingsValues(legacy);
    expect(toJsonPatch(legacy, toProjectSettingsPayload(legacy, values))).toEqual([]);
    expect(toJsonPatch(legacy, toProjectSettingsPayload(legacy, { ...values, name: 'conso-v2' }))).toEqual([
      { op: 'replace', path: '/name', value: 'conso-v2' },
    ]);
  });

  it('le schéma refuse un nom hors format et des étiquettes illisibles', () => {
    const schema = projectSettingsSchema();
    const valid = projectSettingsValues(project);
    expect(schema.safeParse(valid).success).toBe(true);
    expect(schema.safeParse({ ...valid, name: 'Nom Avec Espaces' }).success).toBe(false);
    expect(schema.safeParse({ ...valid, labels: { 'clé accentuée': '1' } }).success).toBe(false);
  });
});
