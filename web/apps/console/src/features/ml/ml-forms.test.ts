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

describe('expérience et modèle — création et définition', () => {
  it('le nom est obligatoire et borné ; la description est libre ; les étiquettes ont une clé valide', () => {
    expect(resourceSchema.safeParse({ name: 'x', labels: { domaine: 'energie' } }).success).toBe(true);
    expect(issues(resourceSchema.safeParse({ name: 'x', labels: { 'clé invalide': 'a' } }))).toEqual({
      labels: 'invalidLabels',
    });
    expect(resourceSchema.safeParse({ name: 'previsions-conso' }).success).toBe(true);
    expect(resourceSchema.safeParse({ name: 'Prévisions conso (J+1)', description: '' }).success).toBe(true);
    expect(issues(resourceSchema.safeParse({ name: '  ' }))).toEqual({ name: 'required' });
    expect(issues(resourceSchema.safeParse({}))).toEqual({ name: 'required' });
    expect(issues(resourceSchema.safeParse({ name: 'x'.repeat(NAME_MAX + 1) }))).toEqual({ name: 'tooLong' });
  });

  it('les champs : nom (obligatoire), description, étiquettes ; l’aide du nom dépend de la ressource', () => {
    expect(
      resourceFields('experiment', t).map((field) => [field.name, field.kind, field.required ?? false]),
    ).toEqual([
      ['name', 'text', true],
      ['description', 'textarea', false],
      ['labels', 'keyvalue', false],
    ]);
    expect(resourceFields('model', t)[0]?.description).toBe('ml.fields.nameHelp.model');
  });

  it('création : nom rogné, description vide non envoyée', () => {
    expect(toCreatePayload({ name: '  previsions-conso ', description: '   ' })).toEqual({
      name: 'previsions-conso',
    });
    expect(toCreatePayload({ name: 'conso-temperature', description: 'J+1' })).toEqual({
      name: 'conso-temperature',
      description: 'J+1',
    });
  });

  it('création : étiquettes envoyées, aucune → champ omis ; valeur initiale vide', () => {
    expect(resourceDefaults()).toEqual({ name: '', description: '', labels: {} });
    expect(toCreatePayload({ ...resourceDefaults(), name: 'pointe-hiver' })).toEqual({
      name: 'pointe-hiver',
    });
    expect(
      toCreatePayload({
        name: 'pointe-hiver',
        project_id: 'prj_1',
        labels: { domaine: 'energie', acte: '6' },
      }),
    ).toEqual({ name: 'pointe-hiver', project_id: 'prj_1', labels: { domaine: 'energie', acte: '6' } });
  });

  it('définition : l’objet complet est rendu, seul ce qui change produit un JSON Patch', () => {
    const original = {
      id: 'exp_1',
      name: 'previsions-conso',
      description: 'Régression.',
      owner: 'Camille Martin',
      labels: { domaine: 'energie' },
    };
    expect(resourceDefaults(original)).toEqual({
      name: 'previsions-conso',
      description: 'Régression.',
      labels: { domaine: 'energie' },
    });
    const untouched = toEditPayload(original, resourceDefaults(original));
    expect(toJsonPatch(original, untouched)).toEqual([]);
    const edited = toEditPayload(original, { ...resourceDefaults(original), description: 'Trois modèles.' });
    expect(toJsonPatch(original, edited)).toEqual([
      { op: 'replace', path: '/description', value: 'Trois modèles.' },
    ]);
    // Une description vidée est retirée, pas mise à '' ; les étiquettes ne sont pas touchées.
    expect(
      toJsonPatch(original, toEditPayload(original, { ...resourceDefaults(original), description: '' })),
    ).toEqual([{ op: 'remove', path: '/description' }]);
    // Étiquettes ajoutées, modifiées, puis toutes retirées : jamais `{}` écrit.
    const relabelled = toEditPayload(original, {
      ...resourceDefaults(original),
      labels: { domaine: 'climat', acte: '7' },
    });
    expect(relabelled['labels']).toEqual({ domaine: 'climat', acte: '7' });
    expect(toJsonPatch(original, relabelled)).not.toEqual([]);
    const cleared = toEditPayload(original, { ...resourceDefaults(original), labels: {} });
    expect('labels' in cleared).toBe(false);
    expect(toJsonPatch(original, cleared)).toEqual([{ op: 'remove', path: '/labels' }]);
    // Une ressource sans étiquettes n'en reçoit pas.
    const bare = { id: 'mdl_1', name: 'pointe-hiver' };
    expect(toJsonPatch(bare, toEditPayload(bare, resourceDefaults(bare)))).toEqual([]);
  });
});

describe('version de modèle', () => {
  it('numéro obligatoire, sans espace ni « / » ; source obligatoire, une URI (ADR 0042 §1)', () => {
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

  it('la version naît à l’étape None ; son run d’origine est rangé dans metadata', () => {
    expect(toVersionPayload(versionDefaults('1'))).toEqual({ name: '1', metadata: { stage: 'None' } });
    expect(
      toVersionPayload(
        { name: ' 3 ', source: ' mlflow_artifact:/prj_conso/exp/run_rf/model/ ', description: 'Forêt.' },
        { runId: 'run_rf', experimentId: 'exp_previsions_conso', projectId: 'prj_conso' },
      ),
    ).toEqual({
      name: '3',
      description: 'Forêt.',
      // Les champs du contrat (ADR 0042 §1), ET la convention metadata des écrans existants.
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

describe('changement d’étape', () => {
  it('l’étape est l’une des quatre de MLflow ; l’archivage n’est proposé que vers Production', () => {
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
