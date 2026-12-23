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

describe('enrollment', () => {
  it('a description required (it alone will say what the certificate is for)', () => {
    expect(issues(enrollmentSchema.safeParse(enrollmentDefaults()))).toEqual({ description: 'required' });
    expect(issues(enrollmentSchema.safeParse({ description: 'x'.repeat(257) }))).toEqual({
      description: 'tooLong',
    });
    expect(toEnrollmentPayload({ description: ' Desk source de Cholet ' })).toEqual({
      description: 'Desk source de Cholet',
    });
  });
});

describe('device — definition', () => {
  const device = {
    id: 'dev_1',
    name: 'substation-nantes',
    location: 'Nantes',
    country: 'FR',
    description: 'Gateway',
    target: { type: 'kubernetes', subtype: 'k3s' },
  };

  it('name required, country as ISO code', () => {
    const schema = deviceEditSchema(t);
    expect(schema.safeParse(deviceValuesOf(device)).success).toBe(true);
    expect(issues(schema.safeParse({ ...deviceValuesOf(device), name: '', country: 'fr' }))).toEqual({
      name: 'required',
      country: 'admin.common.errors.country',
    });
  });

  it('JSON Patch of the changed fields only; the target is never touched', () => {
    expect(
      toJsonPatch(device, toDeviceEditPayload(device, { ...deviceValuesOf(device), location: 'Nantes-Est' })),
    ).toEqual([{ op: 'replace', path: '/location', value: 'Nantes-Est' }]);
    expect(toJsonPatch(device, toDeviceEditPayload(device, deviceValuesOf(device)))).toEqual([]);
  });

  it('labels: initial values taken over, add, remove, invalid key refused', () => {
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
  it('name required; the name goes as description, the place in metadata.location (absent if empty)', () => {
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
