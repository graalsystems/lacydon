// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { issues, t } from '../shared/form-test-kit';
import {
  endpointDefaults,
  endpointEditSchema,
  endpointEditValues,
  endpointSchema,
  INFER_EXAMPLE,
  inferSchema,
  modelOption,
  parseInferPayload,
  splitModelOption,
  toEndpointEditPayload,
  toEndpointPayload,
} from './endpoint-forms';

const CATALOGS = {
  models: [
    { value: 'p1.prevision@3', label: 'prevision · v3' },
    { value: 'p1.prevision@4', label: 'prevision · v4' },
  ],
  instanceTypes: [{ value: 'Standard_General_D4_v1', label: 'D4' }],
  infrastructures: [{ value: 'inf_graal_run', label: 'graal-run' }],
};

describe('endpoint de serving', () => {
  const schema = endpointSchema(t, CATALOGS);

  it('le modèle est une VERSION du registre, choisie dans la liste — pas un identifiant saisi', () => {
    const defaults = endpointDefaults(CATALOGS);
    expect(defaults['replicas']).toBe(1);
    expect(issues(schema.safeParse(defaults))).toEqual({ name: 'required', model: 'required' });
    expect(issues(schema.safeParse({ ...defaults, name: 'prevision', model: 'p1.invente@1' }))).toEqual({
      model: 'required',
    });
    expect(schema.safeParse({ ...defaults, name: 'prevision', model: 'p1.prevision@4' }).success).toBe(true);
  });

  it('répliques : un entier de 0 à 10', () => {
    const valid = { ...endpointDefaults(CATALOGS), name: 'prevision', model: 'p1.prevision@3' };
    expect(schema.safeParse({ ...valid, replicas: 0 }).success).toBe(true);
    expect(schema.safeParse({ ...valid, replicas: 10 }).success).toBe(true);
    for (const replicas of [11, -1, 1.5, '2'])
      expect(issues(schema.safeParse({ ...valid, replicas })), String(replicas)).toEqual({
        replicas: 'replicas',
      });
  });

  it('corps `Endpoint` : `model_id` et `model_version` séparés, `replicas` en nombre', () => {
    expect(
      toEndpointPayload({
        ...endpointDefaults(CATALOGS),
        name: 'prevision-pointe',
        type: 'mlflow',
        model: 'p1.prevision@4',
        replicas: 2,
      }),
    ).toEqual({
      name: 'prevision-pointe',
      type: 'mlflow',
      model_id: 'p1.prevision',
      model_version: '4',
      replicas: 2,
      instance_type: 'Standard_General_D4_v1',
      infrastructure_id: 'inf_graal_run',
    });
    expect(splitModelOption(modelOption('p1.a-b', '12'))).toEqual({ modelId: 'p1.a-b', version: '12' });
  });

  it('étiquettes à la création : envoyées si présentes, omises sinon ; clé invalide refusée', () => {
    const valid = { ...endpointDefaults(CATALOGS), name: 'prevision', model: 'p1.prevision@3' };
    expect(toEndpointPayload({ ...valid, labels: { modele: 'gbm' } })).toMatchObject({
      labels: { modele: 'gbm' },
    });
    expect(toEndpointPayload(valid)).not.toHaveProperty('labels');
    expect(issues(schema.safeParse({ ...valid, labels: { '': 'x' } }))).toEqual({ labels: 'invalidLabels' });
  });

  it('définition : répliques et description ; JSON Patch minimal (0 arrête)', () => {
    const entry = { id: 'ept_1', name: 'prevision', replicas: 2, description: 'GBM' };
    expect(endpointEditSchema.safeParse({ replicas: 11 }).success).toBe(false);
    expect(toJsonPatch(entry, toEndpointEditPayload(entry, { replicas: 0, description: 'GBM' }))).toEqual([
      { op: 'replace', path: '/replicas', value: 0 },
    ]);
  });

  it('définition : étiquettes posées, inchangées (aucun patch), retirées ; clé invalide refusée', () => {
    const entry = { id: 'ept_1', name: 'prevision', replicas: 2, labels: { modele: 'gbm' } };
    const values = endpointEditValues(entry);
    expect(values['labels']).toEqual({ modele: 'gbm' });
    expect(toJsonPatch(entry, toEndpointEditPayload(entry, values))).toEqual([]);
    expect(
      toJsonPatch(
        entry,
        toEndpointEditPayload(entry, { ...values, labels: { modele: 'gbm', equipe: 'prevision' } }),
      ),
    ).toEqual([{ op: 'add', path: '/labels/equipe', value: 'prevision' }]);
    expect(toJsonPatch(entry, toEndpointEditPayload(entry, { ...values, labels: {} }))).toEqual([
      { op: 'remove', path: '/labels' },
    ]);
    expect(endpointEditSchema.safeParse({ replicas: 1, labels: { 'a b': '1' } }).success).toBe(false);
  });
});

describe('requête de test (proxy/infer)', () => {
  it('un objet JSON à la forme MLflow, avec des lignes', () => {
    expect(parseInferPayload(INFER_EXAMPLE)).toMatchObject({ ok: true });
    expect(parseInferPayload('{"instances": [[1, 2]]}')).toEqual({
      ok: true,
      payload: { instances: [[1, 2]] },
    });
    expect(parseInferPayload('{"dataframe_records": [{"x": 1}]}').ok).toBe(true);
    expect(
      parseInferPayload('{"inputs": [{"name": "x", "shape": [1], "datatype": "FP64", "data": [1]}]}').ok,
    ).toBe(true);
    for (const invalid of [
      '',
      'pas du json',
      '[1,2]',
      '{"inputs": []}',
      '{"data": [1]}',
      '{"dataframe_split": {"columns": ["x"], "data": []}}',
      'null',
    ])
      expect(parseInferPayload(invalid).ok, invalid).toBe(false);
    const schema = inferSchema(t);
    expect(issues(schema.safeParse({ payload: '{"inputs": []}' }))).toEqual({
      payload: 'admin.endpoints.test.invalid',
    });
  });
});
