// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import {
  NAME_MAX,
  resourceDefaults,
  resourceFields,
  resourceSchema,
  stageFields,
  stageSchema,
  toCreatePayload,
  toEditPayload,
  toVersionPayload,
  versionDefaults,
  versionFields,
  versionSchema,
} from './ml-forms';

const issues = (result: {
  success: boolean;
  error?: { issues: { path: PropertyKey[]; message: string }[] };
}) => Object.fromEntries((result.error?.issues ?? []).map((issue) => [issue.path.join('.'), issue.message]));

const t = ((key: string) => key) as unknown as TFunction;

describe('experiment and model — creation and definition', () => {
  it('the name is mandatory and bounded; the description is free; labels have a valid key', () => {
    expect(resourceSchema.safeParse({ name: 'x', labels: { domain: 'energie' } }).success).toBe(true);
    expect(issues(resourceSchema.safeParse({ name: 'x', labels: { 'clé invalide': 'a' } }))).toEqual({
      labels: 'invalidLabels',
    });
    expect(resourceSchema.safeParse({ name: 'previsions-conso' }).success).toBe(true);
    expect(resourceSchema.safeParse({ name: 'Prévisions conso (J+1)', description: '' }).success).toBe(true);
    expect(issues(resourceSchema.safeParse({ name: '  ' }))).toEqual({ name: 'required' });
    expect(issues(resourceSchema.safeParse({}))).toEqual({ name: 'required' });
    expect(issues(resourceSchema.safeParse({ name: 'x'.repeat(NAME_MAX + 1) }))).toEqual({ name: 'tooLong' });
  });

  it('the fields: name (mandatory), description, labels; the name help depends on the resource', () => {
    expect(
      resourceFields('experiment', t).map((field) => [field.name, field.kind, field.required ?? false]),
    ).toEqual([
      ['name', 'text', true],
      ['description', 'textarea', false],
      ['labels', 'keyvalue', false],
    ]);
    expect(resourceFields('model', t)[0]?.description).toBe('ml.fields.nameHelp.model');
  });

  it('creation: trimmed name, empty description not sent', () => {
    expect(toCreatePayload({ name: '  previsions-conso ', description: '   ' })).toEqual({
      name: 'previsions-conso',
    });
    expect(toCreatePayload({ name: 'conso-temperature', description: 'J+1' })).toEqual({
      name: 'conso-temperature',
      description: 'J+1',
    });
  });

  it('creation: labels sent, none → field omitted; empty initial value', () => {
    expect(resourceDefaults()).toEqual({ name: '', description: '', labels: {} });
    expect(toCreatePayload({ ...resourceDefaults(), name: 'winter-peak' })).toEqual({
      name: 'winter-peak',
    });
    expect(
      toCreatePayload({
        name: 'winter-peak',
        project_id: 'prj_1',
        labels: { domain: 'energie', act: '6' },
      }),
    ).toEqual({ name: 'winter-peak', project_id: 'prj_1', labels: { domain: 'energie', act: '6' } });
  });

  it('definition: the whole object is returned, only what changes produces a JSON Patch', () => {
    const original = {
      id: 'exp_1',
      name: 'previsions-conso',
      description: 'Régression.',
      owner: 'Camille Martin',
      labels: { domain: 'energie' },
    };
    expect(resourceDefaults(original)).toEqual({
      name: 'previsions-conso',
      description: 'Régression.',
      labels: { domain: 'energie' },
    });
    const untouched = toEditPayload(original, resourceDefaults(original));
    expect(toJsonPatch(original, untouched)).toEqual([]);
    const edited = toEditPayload(original, { ...resourceDefaults(original), description: 'Trois modèles.' });
    expect(toJsonPatch(original, edited)).toEqual([
      { op: 'replace', path: '/description', value: 'Trois modèles.' },
    ]);
    // An emptied description is removed, not set to ''; labels are not touched.
    expect(
      toJsonPatch(original, toEditPayload(original, { ...resourceDefaults(original), description: '' })),
    ).toEqual([{ op: 'remove', path: '/description' }]);
    // Labels added, modified, then all removed: `{}` is never written.
    const relabelled = toEditPayload(original, {
      ...resourceDefaults(original),
      labels: { domain: 'climat', act: '7' },
    });
    expect(relabelled['labels']).toEqual({ domain: 'climat', act: '7' });
    expect(toJsonPatch(original, relabelled)).not.toEqual([]);
    const cleared = toEditPayload(original, { ...resourceDefaults(original), labels: {} });
    expect('labels' in cleared).toBe(false);
    expect(toJsonPatch(original, cleared)).toEqual([{ op: 'remove', path: '/labels' }]);
    // A resource without labels does not receive any.
    const bare = { id: 'mdl_1', name: 'winter-peak' };
    expect(toJsonPatch(bare, toEditPayload(bare, resourceDefaults(bare)))).toEqual([]);
  });
});

describe('model version', () => {
  it('number mandatory, without space or “/”; source mandatory, a URI (ADR 0042 §1)', () => {
    expect(issues(versionSchema.safeParse(versionDefaults('3')))).toEqual({ source: 'required' });
    expect(versionSchema.safeParse(versionDefaults('3', 'runs:/run_rf/model')).success).toBe(true);
    expect(versionSchema.safeParse({ name: '3.1-rc_2', source: 's3://energie-demo/models/3/' }).success).toBe(
      true,
    );
    expect(
      versionSchema.safeParse({ name: '3', source: 'mlflow_artifact:/prj/exp/run/model/' }).success,
    ).toBe(true);
    expect(versionSchema.safeParse({ name: '3', source: 'runs:/run_rf/model' }).success).toBe(true);
    expect(issues(versionSchema.safeParse({ name: '', source: 'runs:/r/model' }))).toEqual({
      name: 'required',
    });
    expect(issues(versionSchema.safeParse({ name: 'v 3', source: 'runs:/r/model' }))).toEqual({
      name: 'invalid',
    });
    expect(issues(versionSchema.safeParse({ name: '3/4', source: 'runs:/r/model' }))).toEqual({
      name: 'invalid',
    });
    expect(issues(versionSchema.safeParse({ name: '3', source: 'models/3/' }))).toEqual({
      source: 'invalid',
    });
    expect(versionFields(t).map((field) => field.name)).toEqual(['name', 'source', 'description']);
  });

  it('the version is born at stage None; its source run is stored in metadata', () => {
    expect(toVersionPayload(versionDefaults('1'))).toEqual({ name: '1', metadata: { stage: 'None' } });
    expect(
      toVersionPayload(
        { name: ' 3 ', source: ' mlflow_artifact:/prj_conso/exp/run_rf/model/ ', description: 'Forêt.' },
        { runId: 'run_rf', experimentId: 'exp_previsions_conso', projectId: 'prj_conso' },
      ),
    ).toEqual({
      name: '3',
      description: 'Forêt.',
      // The contract fields (ADR 0042 §1), AND the metadata convention of the existing screens.
      source: 'mlflow_artifact:/prj_conso/exp/run_rf/model/',
      run_id: 'run_rf',
      metadata: {
        stage: 'None',
        source: 'mlflow_artifact:/prj_conso/exp/run_rf/model/',
        run_id: 'run_rf',
        experiment_id: 'exp_previsions_conso',
        project_id: 'prj_conso',
      },
    });
  });
});

describe('stage change', () => {
  it('the stage is one of the four of MLflow; archiving is only offered towards Production', () => {
    for (const stage of ['None', 'Staging', 'Production', 'Archived'])
      expect(stageSchema.safeParse({ stage }).success).toBe(true);
    expect(issues(stageSchema.safeParse({ stage: 'production' }))).toEqual({ stage: 'required' });
    const [stage, archive] = stageFields(t);
    expect(stage?.options?.map((option) => option.value)).toEqual([
      'None',
      'Staging',
      'Production',
      'Archived',
    ]);
    expect(archive?.visibleWhen?.({ stage: 'Production' })).toBe(true);
    expect(archive?.visibleWhen?.({ stage: 'Staging' })).toBe(false);
  });
});
