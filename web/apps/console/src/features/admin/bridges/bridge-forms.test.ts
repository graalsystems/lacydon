// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { issues, t } from '../shared/form-test-kit';
import type { ContractBridge } from './bridge-api';
import {
  bridgeDefaults,
  bridgeFields,
  bridgePatch,
  bridgeSchema,
  CLEAR_RENDERED_CONFIGURATION,
  bridgeValuesOf,
  bucketOptions,
  identityOptions,
  INSTANCE_TYPE_AUTO,
  instanceTypeOptions,
  MODE_DEFAULT,
  s3BucketName,
  toBridgeEditPayload,
  toBridgePayload,
  withCurrent,
} from './bridge-forms';

const filled = {
  ...bridgeDefaults(),
  projectId: 'prj_conso',
  identityId: 'idn_agent_mcp',
  infrastructureId: 'inf_graal_run',
  bucket: 'energie-demo',
};

describe('bridge YARN — formulaire', () => {
  const schema = bridgeSchema(t);

  it('les quatre métadonnées de checkYarnBridge sont exigées côté client', () => {
    expect(issues(schema.safeParse(bridgeDefaults()))).toEqual({
      projectId: 'required',
      identityId: 'required',
      infrastructureId: 'required',
      bucket: 'required',
    });
    expect(issues(schema.safeParse({ ...filled, bucket: '  ' }))).toEqual({ bucket: 'required' });
    expect(schema.safeParse(filled).success).toBe(true);
  });

  it('endpoint S3 facultatif mais en http(s) ; mode connu seulement', () => {
    expect(schema.safeParse({ ...filled, s3Endpoint: 'https://s3.example.org:9000' }).success).toBe(true);
    expect(issues(schema.safeParse({ ...filled, s3Endpoint: 's3.example.org' }))).toEqual({
      s3Endpoint: 'admin.bridges.errors.endpoint',
    });
    expect(issues(schema.safeParse({ ...filled, mode: 'cluster' }))).toEqual({ mode: 'invalid' });
    expect(schema.safeParse({ ...filled, mode: 'local' }).success).toBe(true);
  });

  it('corps `Bridge` : metadata avec les quatre clés, sans les sentinelles ni les vides', () => {
    expect(toBridgePayload(filled)).toEqual({
      type: 'yarn',
      metadata: {
        project_id: 'prj_conso',
        identity_id: 'idn_agent_mcp',
        infrastructure_id: 'inf_graal_run',
        bucket: 'energie-demo',
      },
    });
    expect(
      toBridgePayload({
        ...filled,
        description: ' Pont des clients CDH ',
        mode: 'distributed',
        instanceType: 'Standard_General_D4_v1',
        s3Endpoint: ' https://s3.energie.example ',
      }),
    ).toEqual({
      type: 'yarn',
      description: 'Pont des clients CDH',
      metadata: {
        project_id: 'prj_conso',
        identity_id: 'idn_agent_mcp',
        infrastructure_id: 'inf_graal_run',
        bucket: 'energie-demo',
        mode: 'distributed',
        instance_type: 'Standard_General_D4_v1',
        s3_endpoint: 'https://s3.energie.example',
      },
    });
    // Plus de `configuration` saisie : c'est le serveur qui rend les fichiers du client.
    expect(toBridgePayload(filled)).not.toHaveProperty('configuration');
  });

  it('bucket = NOM S3 (hôte de uri.path), pas l’id ; s3 et managed seulement ; un choix par nom', () => {
    expect(s3BucketName({ id: 'bkt_1', uri: { type: 's3', path: 's3://energie-demo/raw/' } })).toBe(
      'energie-demo',
    );
    expect(s3BucketName({ id: 'bkt_2', uri: { type: 'managed', path: 's3://modeles' } })).toBe('modeles');
    expect(
      s3BucketName({ id: 'bkt_3', uri: { type: 'azure', path: 'abfs://c@a.dfs.core.windows.net' } }),
    ).toBe(undefined);
    expect(s3BucketName({ id: 'bkt_4', uri: { type: 's3', path: '' } })).toBe(undefined);
    expect(
      bucketOptions([
        { id: 'bkt_energie_demo', name: 'energie-demo', uri: { type: 's3', path: 's3://energie-demo' } },
        { id: 'bkt_modeles', name: 'modeles', uri: { type: 'managed', path: 's3://energie-demo-modeles' } },
        { id: 'bkt_doublon', name: 'doublon', uri: { type: 's3', path: 's3://energie-demo/autre' } },
        { id: 'bkt_azure', name: 'azure', uri: { type: 'azure', path: 'abfs://x@y' } },
      ]),
    ).toEqual([
      { value: 'energie-demo', label: 's3://energie-demo' },
      { value: 'energie-demo-modeles', label: 'modeles · s3://energie-demo-modeles' },
    ]);
  });

  it('catalogues : identités verrouillées écartées, type d’instance automatique en tête, valeur courante gardée', () => {
    expect(
      identityOptions([
        { id: 'idn_a', name: 'agent-mcp' },
        { id: 'idn_b', name: 'verrouillée', locked: true },
        { name: 'sans id' },
      ]),
    ).toEqual([{ value: 'idn_a', label: 'agent-mcp' }]);
    expect(instanceTypeOptions(t, [{ id: 'Standard_General_D4_v1', cpus: 4, memory: '16Gi' }])).toEqual([
      { value: INSTANCE_TYPE_AUTO, label: 'admin.bridges.instanceTypes.auto' },
      { value: 'Standard_General_D4_v1', label: 'Standard_General_D4_v1 · 4 vCPU · 16Gi' },
    ]);
    expect(withCurrent([{ value: 'a', label: 'A' }], 'b')).toEqual([
      { value: 'a', label: 'A' },
      { value: 'b', label: 'b' },
    ]);
    expect(withCurrent([{ value: 'a', label: 'A' }], 'a')).toHaveLength(1);
  });

  it('édition : le type n’est plus un champ', () => {
    expect(bridgeFields(t).map((field) => field.name)).toContain('type');
    expect(bridgeFields(t, undefined, { mode: 'edit' }).map((field) => field.name)).not.toContain('type');
  });
});

describe('bridge YARN — édition en JSON Patch', () => {
  const bridge: ContractBridge = {
    id: 'brg_yarn_cdh_nantes',
    type: 'yarn',
    description: 'Pont CDH',
    configuration: { 'core-site.xml': '<configuration/>', 'graal-yarn.tokens': 'SERUUw==' },
    metadata: {
      project_id: 'prj_conso',
      identity_id: 'idn_agent_mcp',
      infrastructure_id: 'inf_graal_run',
      bucket: 'energie-demo',
      mode: 'distributed',
      autre: 'gardée',
    },
  };

  it('valeurs relues ; facultatives absentes = sentinelles', () => {
    expect(bridgeValuesOf(bridge)).toMatchObject({
      projectId: 'prj_conso',
      identityId: 'idn_agent_mcp',
      bucket: 'energie-demo',
      mode: 'distributed',
      instanceType: INSTANCE_TYPE_AUTO,
      s3Endpoint: '',
    });
    expect(bridgeValuesOf({ type: 'yarn' }).mode).toBe(MODE_DEFAULT);
  });

  it('sans modification, aucune opération ; la configuration rendue (et le jeton) n’est jamais réécrite', () => {
    expect(toJsonPatch(bridge, toBridgeEditPayload(bridge, bridgeValuesOf(bridge)))).toEqual([]);
    const operations = toJsonPatch(
      bridge,
      toBridgeEditPayload(bridge, {
        ...bridgeValuesOf(bridge),
        mode: MODE_DEFAULT,
        instanceType: 'Standard_General_D4_v1',
        bucket: 'energie-demo-modeles',
      }),
    );
    expect(operations).toEqual([
      { op: 'replace', path: '/metadata/bucket', value: 'energie-demo-modeles' },
      { op: 'remove', path: '/metadata/mode' },
      { op: 'add', path: '/metadata/instance_type', value: 'Standard_General_D4_v1' },
    ]);
    expect(operations.some((operation) => operation.path.startsWith('/configuration'))).toBe(false);
  });

  it('un patch non vide vide aussi `configuration` : le jeton rendu n’est jamais enregistré en base', () => {
    const operations = [{ op: 'replace' as const, path: '/description', value: 'x' }];
    expect(bridgePatch(bridge, operations)).toEqual([...operations, CLEAR_RENDERED_CONFIGURATION]);
    expect(CLEAR_RENDERED_CONFIGURATION).toEqual({ op: 'replace', path: '/configuration', value: {} });
    // Sans modification, rien n'est envoyé (ResourceForm n'appelle pas onPatch) : rien n'est ajouté.
    expect(bridgePatch(bridge, [])).toEqual([]);
  });
});
