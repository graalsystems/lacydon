// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { issues, t } from '../shared/form-test-kit';
import {
  deviceEditSchema,
  deviceValuesOf,
  edgeSiteDefaults,
  edgeSiteSchema,
  enrollmentDefaults,
  enrollmentSchema,
  toDeviceEditPayload,
  toEdgeSitePayload,
  toEnrollmentPayload,
} from './device-forms';

describe('enrôlement', () => {
  it('une description exigée (elle seule dira à quoi sert le certificat)', () => {
    expect(issues(enrollmentSchema.safeParse(enrollmentDefaults()))).toEqual({ description: 'required' });
    expect(issues(enrollmentSchema.safeParse({ description: 'x'.repeat(257) }))).toEqual({
      description: 'tooLong',
    });
    expect(toEnrollmentPayload({ description: ' Poste source de Cholet ' })).toEqual({
      description: 'Poste source de Cholet',
    });
  });
});

describe('appareil — définition', () => {
  const device = {
    id: 'dev_1',
    name: 'poste-source-nantes',
    location: 'Nantes',
    country: 'FR',
    description: 'Passerelle',
    target: { type: 'kubernetes', subtype: 'k3s' },
  };

  it('nom exigé, pays en code ISO', () => {
    const schema = deviceEditSchema(t);
    expect(schema.safeParse(deviceValuesOf(device)).success).toBe(true);
    expect(issues(schema.safeParse({ ...deviceValuesOf(device), name: '', country: 'fr' }))).toEqual({
      name: 'required',
      country: 'admin.common.errors.country',
    });
  });

  it('JSON Patch des seuls champs changés ; la cible n’est jamais touchée', () => {
    expect(
      toJsonPatch(device, toDeviceEditPayload(device, { ...deviceValuesOf(device), location: 'Nantes-Est' })),
    ).toEqual([{ op: 'replace', path: '/location', value: 'Nantes-Est' }]);
    expect(toJsonPatch(device, toDeviceEditPayload(device, deviceValuesOf(device)))).toEqual([]);
  });

  it('étiquettes : valeurs initiales reprises, ajout, retrait, clé invalide refusée', () => {
    const labelled = { ...device, labels: { site: 'nantes-est' } };
    expect(deviceValuesOf(labelled)['labels']).toEqual({ site: 'nantes-est' });
    expect(toJsonPatch(labelled, toDeviceEditPayload(labelled, deviceValuesOf(labelled)))).toEqual([]);
    expect(
      toJsonPatch(
        labelled,
        toDeviceEditPayload(labelled, {
          ...deviceValuesOf(labelled),
          labels: { site: 'nantes-est', zone: 'b' },
        }),
      ),
    ).toEqual([{ op: 'add', path: '/labels/zone', value: 'b' }]);
    expect(
      toJsonPatch(labelled, toDeviceEditPayload(labelled, { ...deviceValuesOf(labelled), labels: {} })),
    ).toEqual([{ op: 'remove', path: '/labels' }]);
    expect(
      toJsonPatch(
        device,
        toDeviceEditPayload(device, { ...deviceValuesOf(device), labels: { site: 'angers' } }),
      ),
    ).toEqual([{ op: 'add', path: '/labels', value: { site: 'angers' } }]);
    expect(
      issues(deviceEditSchema(t).safeParse({ ...deviceValuesOf(device), labels: { 'a b': 'x' } })),
    ).toEqual({ labels: 'invalidLabels' });
  });
});

describe('site edge (ADR 0085)', () => {
  it('nom exigé ; le nom part en description, le lieu en metadata.location (absent s’il est vide)', () => {
    expect(issues(edgeSiteSchema.safeParse(edgeSiteDefaults()))).toEqual({ name: 'required' });
    expect(issues(edgeSiteSchema.safeParse({ name: 'x', location: 'y'.repeat(65) }))).toEqual({
      location: 'tooLong',
    });
    expect(toEdgeSitePayload({ name: ' Poste source de Saumur ', location: ' Saumur, armoire A ' })).toEqual({
      description: 'Poste source de Saumur',
      metadata: { location: 'Saumur, armoire A' },
    });
    expect(toEdgeSitePayload({ name: 'Saumur', location: '' })).toEqual({ description: 'Saumur' });
  });
});
