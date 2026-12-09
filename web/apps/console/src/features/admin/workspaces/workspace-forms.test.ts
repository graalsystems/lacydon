// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { issues, t } from '../shared/form-test-kit';
import {
  DELIVERED_WORKSPACE_TYPES,
  isUploadPath,
  NO_PROJECT,
  toWorkspaceEditPayload,
  toWorkspacePayload,
  workspaceDefaults,
  workspaceEditSchema,
  workspaceFields,
  workspaceSchema,
  WORKSPACE_TYPES,
  withCurrentProject,
  workspaceEditValues,
} from './workspace-forms';

const CATALOGS = {
  instanceTypes: [
    { value: 'Standard_Development_D2_v1', label: 'D2' },
    { value: 'Standard_General_D4_v1', label: 'D4' },
  ],
  infrastructures: [{ value: 'inf_graal_run', label: 'graal-run' }],
};

describe('espace de travail', () => {
  const schema = workspaceSchema(t, CATALOGS);

  it('Jupyter, VS Code, RStudio, Grafana, Superset, Metabase et Zeppelin livrés ; SAS Studio proposé avec « bientôt » ; rien d’autre', () => {
    const delivered = ['jupyter', 'vscode', 'rstudio', 'grafana', 'superset', 'metabase', 'zeppelin'];
    expect(WORKSPACE_TYPES).toEqual([...delivered, 'sas-studio']);
    expect(DELIVERED_WORKSPACE_TYPES).toEqual(delivered);
    const type = workspaceFields(t, CATALOGS).find((field) => field.name === 'type')!;
    expect(type.options?.map((option) => option.label)).toEqual([
      ...delivered.map((name) => `admin.workspaces.types.${name}`),
      'admin.workspaces.soon:admin.workspaces.types.sas-studio',
    ]);
  });

  it('un espace Grafana, Superset, Metabase ou Zeppelin se crée comme les autres', () => {
    for (const type of ['grafana', 'superset', 'metabase', 'zeppelin'] as const) {
      const values = { ...workspaceDefaults(type, CATALOGS), name: `${type}-essai` };
      expect(schema.safeParse(values).success).toBe(true);
      expect(toWorkspacePayload(values)).toEqual({
        name: `${type}-essai`,
        type,
        instance_type: 'Standard_Development_D2_v1',
        infrastructure_id: 'inf_graal_run',
      });
    }
  });

  it('une seule infrastructure : prise d’office ; plusieurs : à choisir', () => {
    expect(workspaceDefaults('vscode', CATALOGS)).toEqual({
      type: 'vscode',
      name: '',
      description: '',
      instanceType: 'Standard_Development_D2_v1',
      infrastructure: 'inf_graal_run',
      project: NO_PROJECT,
      labels: {},
    });
    const two = {
      ...CATALOGS,
      infrastructures: [...CATALOGS.infrastructures, { value: 'inf_gpu', label: 'gpu' }],
    };
    expect(workspaceDefaults('jupyter', two)['infrastructure']).toBe('');
  });

  it('nom k8s ; type, type d’instance et infrastructure pris dans leurs catalogues', () => {
    expect(
      schema.safeParse({ ...workspaceDefaults('jupyter', CATALOGS), name: 'jupyter-essai' }).success,
    ).toBe(true);
    expect(
      issues(
        schema.safeParse({
          ...workspaceDefaults('jupyter', CATALOGS),
          type: 'livecoding',
          name: 'Jupyter Essai',
          instanceType: 'Standard_Inconnu',
        }),
      ),
    ).toEqual({ type: 'required', name: 'admin.common.errors.resourceName', instanceType: 'required' });
  });

  it('corps `Workspace` : le propriétaire et la version sont posés par le backend', () => {
    expect(
      toWorkspacePayload({
        ...workspaceDefaults('rstudio', CATALOGS),
        name: 'rstudio-essai',
        description: '',
      }),
    ).toEqual({
      name: 'rstudio-essai',
      type: 'rstudio',
      instance_type: 'Standard_Development_D2_v1',
      infrastructure_id: 'inf_graal_run',
    });
  });

  it('définition : nom et description seulement (le type ne change pas)', () => {
    const entry = { id: 'wks-1', name: 'jupyter-conso', type: 'jupyter', description: 'Exploration' };
    expect(workspaceEditSchema(t).safeParse({ name: 'Jupyter' }).success).toBe(false);
    expect(
      toJsonPatch(
        entry,
        toWorkspaceEditPayload(entry, { name: 'jupyter-conso-2', description: 'Exploration' }),
      ),
    ).toEqual([{ op: 'replace', path: '/name', value: 'jupyter-conso-2' }]);
  });

  it('projet (#55) : facultatif ; proposé d’office s’il est connu ; jamais `none` au serveur', () => {
    const withProjects = { ...CATALOGS, projects: [{ value: 'prj_conso', label: 'conso-regionale' }] };
    const fields = workspaceFields(t, withProjects);
    expect(fields.find((field) => field.name === 'project')?.options?.map((option) => option.value)).toEqual([
      NO_PROJECT,
      'prj_conso',
    ]);
    // Sans catalogue de projets, pas de champ (et le corps reste celui d'avant).
    expect(workspaceFields(t, CATALOGS).some((field) => field.name === 'project')).toBe(false);
    expect(workspaceDefaults('jupyter', withProjects, 'prj_conso')['project']).toBe('prj_conso');
    expect(workspaceDefaults('jupyter', withProjects, 'prj_inconnu')['project']).toBe(NO_PROJECT);
    const schema = workspaceSchema(t, withProjects);
    const values = { ...workspaceDefaults('jupyter', withProjects, 'prj_conso'), name: 'jupyter-essai' };
    expect(schema.safeParse(values).success).toBe(true);
    expect(schema.safeParse({ ...values, project: 'prj_autre' }).success).toBe(false);
    expect(toWorkspacePayload(values)).toMatchObject({ project_id: 'prj_conso' });
    expect(toWorkspacePayload({ ...values, project: NO_PROJECT })).not.toHaveProperty('project_id');
  });

  it('définition : rattacher (add), changer (replace), détacher (remove) en JSON Patch', () => {
    const free = { id: 'wks-1', name: 'jupyter-conso', type: 'jupyter' };
    expect(
      toJsonPatch(free, toWorkspaceEditPayload(free, { ...workspaceEditValues(free), project: 'prj_conso' })),
    ).toEqual([{ op: 'add', path: '/project_id', value: 'prj_conso' }]);
    const attached = { ...free, project_id: 'prj_conso' };
    expect(workspaceEditValues(attached).project).toBe('prj_conso');
    expect(
      toJsonPatch(
        attached,
        toWorkspaceEditPayload(attached, { ...workspaceEditValues(attached), project: 'prj_b' }),
      ),
    ).toEqual([{ op: 'replace', path: '/project_id', value: 'prj_b' }]);
    expect(
      toJsonPatch(
        attached,
        toWorkspaceEditPayload(attached, { ...workspaceEditValues(attached), project: NO_PROJECT }),
      ),
    ).toEqual([{ op: 'remove', path: '/project_id' }]);
    // Le projet en place, illisible pour l'utilisateur, reste proposé par son identifiant.
    expect(withCurrentProject([], 'prj_cache')).toEqual([{ value: 'prj_cache', label: 'prj_cache' }]);
  });

  it('étiquettes : envoyées à la création, posées puis retirées en JSON Patch, clé invalide refusée', () => {
    const values = { ...workspaceDefaults('jupyter', CATALOGS), name: 'jupyter-essai' };
    expect(toWorkspacePayload(values)).not.toHaveProperty('labels');
    expect(toWorkspacePayload({ ...values, labels: { domaine: 'energie' } })).toMatchObject({
      labels: { domaine: 'energie' },
    });
    expect(schema.safeParse({ ...values, labels: { 'clé invalide': 'x' } }).success).toBe(false);

    const free = { id: 'wks-1', name: 'jupyter-conso', type: 'jupyter' };
    expect(workspaceEditValues(free).labels).toEqual({});
    expect(
      toJsonPatch(
        free,
        toWorkspaceEditPayload(free, { ...workspaceEditValues(free), labels: { domaine: 'energie' } }),
      ),
    ).toEqual([{ op: 'add', path: '/labels', value: { domaine: 'energie' } }]);
    const labelled = { ...free, labels: { domaine: 'energie' } };
    expect(toJsonPatch(labelled, toWorkspaceEditPayload(labelled, workspaceEditValues(labelled)))).toEqual(
      [],
    );
    expect(
      toJsonPatch(
        labelled,
        toWorkspaceEditPayload(labelled, { ...workspaceEditValues(labelled), labels: {} }),
      ),
    ).toEqual([{ op: 'remove', path: '/labels' }]);
    expect(workspaceEditSchema(t).safeParse({ name: 'jupyter-conso', labels: { 'a b': '1' } }).success).toBe(
      false,
    );
  });

  it('dossier de dépôt : absolu, sans « .. »', () => {
    for (const valid of ['/', '/carnets', '/carnets/2026/']) expect(isUploadPath(valid), valid).toBe(true);
    for (const invalid of ['carnets', '/../etc', '/a b', ''])
      expect(isUploadPath(invalid), invalid).toBe(false);
  });
});
