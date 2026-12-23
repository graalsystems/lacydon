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

  it('the model is a registry VERSION, chosen from the list — not a typed identifier', () => {
    const defaults = endpointDefaults(CATALOGS);
    expect(defaults['replicas']).toBe(1);
    expect(issues(schema.safeParse(defaults))).toEqual({ name: 'required', model: 'required' });
    expect(issues(schema.safeParse({ ...defaults, name: 'prevision', model: 'p1.invente@1' }))).toEqual({
      model: 'required',
    });
    expect(schema.safeParse({ ...defaults, name: 'prevision', model: 'p1.prevision@4' }).success).toBe(true);
  });

  it('replicas: an integer from 0 to 10', () => {
    const valid = { ...endpointDefaults(CATALOGS), name: 'prevision', model: 'p1.prevision@3' };
    expect(schema.safeParse({ ...valid, replicas: 0 }).success).toBe(true);
    expect(schema.safeParse({ ...valid, replicas: 10 }).success).toBe(true);
    for (const replicas of [11, -1, 1.5, '2'])
      expect(issues(schema.safeParse({ ...valid, replicas })), String(replicas)).toEqual({
        replicas: 'replicas',
      });
  });

  it('the `Endpoint` body: separate `model_id` and `model_version`, `replicas` as a number', () => {
    expect(
      toEndpointPayload({
        ...endpointDefaults(CATALOGS),
        name: 'peak-forecast',
        type: 'mlflow',
        model: 'p1.prevision@4',
        replicas: 2,
      }),
    ).toEqual({
      name: 'peak-forecast',
      type: 'mlflow',
      model_id: 'p1.prevision',
      model_version: '4',
      replicas: 2,
      instance_type: 'Standard_General_D4_v1',
      infrastructure_id: 'inf_graal_run',
    });
    expect(splitModelOption(modelOption('p1.a-b', '12'))).toEqual({ modelId: 'p1.a-b', version: '12' });
  });

  it('labels at creation: sent if present, omitted otherwise; invalid key refused', () => {
    const valid = { ...endpointDefaults(CATALOGS), name: 'prevision', model: 'p1.prevision@3' };
    expect(toEndpointPayload({ ...valid, labels: { modelName: 'gbm' } })).toMatchObject({
      labels: { modelName: 'gbm' },
    });
    expect(toEndpointPayload(valid)).not.toHaveProperty('labels');
    expect(issues(schema.safeParse({ ...valid, labels: { '': 'x' } }))).toEqual({ labels: 'invalidLabels' });
  });

  it('definition: replicas and description; minimal JSON Patch (0 stops)', () => {
    const entry = { id: 'ept_1', name: 'prevision', replicas: 2, description: 'GBM' };
    expect(endpointEditSchema.safeParse({ replicas: 11 }).success).toBe(false);
    expect(toJsonPatch(entry, toEndpointEditPayload(entry, { replicas: 0, description: 'GBM' }))).toEqual([
      { op: 'replace', path: '/replicas', value: 0 },
    ]);
  });

  it('definition: labels set, unchanged (no patch), removed; invalid key refused', () => {
    const entry = { id: 'ept_1', name: 'prevision', replicas: 2, labels: { modelName: 'gbm' } };
    const values = endpointEditValues(entry);
    expect(values['labels']).toEqual({ modelName: 'gbm' });
    expect(toJsonPatch(entry, toEndpointEditPayload(entry, values))).toEqual([]);
    expect(
      toJsonPatch(
        entry,
        toEndpointEditPayload(entry, { ...values, labels: { modelName: 'gbm', team: 'prevision' } }),
      ),
    ).toEqual([{ op: 'add', path: '/labels/team', value: 'prevision' }]);
    expect(toJsonPatch(entry, toEndpointEditPayload(entry, { ...values, labels: {} }))).toEqual([
      { op: 'remove', path: '/labels' },
    ]);
    expect(endpointEditSchema.safeParse({ replicas: 1, labels: { 'a b': '1' } }).success).toBe(false);
  });
});

describe('test request (proxy/infer)', () => {
  it('a JSON object in MLflow shape, with rows', () => {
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
      'not json',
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
