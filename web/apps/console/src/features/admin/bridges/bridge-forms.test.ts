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

describe('bridge YARN — form', () => {
  const schema = bridgeSchema(t);

  it('the four metadata of checkYarnBridge are required client-side', () => {
    expect(issues(schema.safeParse(bridgeDefaults()))).toEqual({
      projectId: 'required',
      identityId: 'required',
      infrastructureId: 'required',
      bucket: 'required',
    });
    expect(issues(schema.safeParse({ ...filled, bucket: '  ' }))).toEqual({ bucket: 'required' });
    expect(schema.safeParse(filled).success).toBe(true);
  });

  it('S3 endpoint optional but in http(s); known mode only', () => {
    expect(schema.safeParse({ ...filled, s3Endpoint: 'https://s3.example.org:9000' }).success).toBe(true);
    expect(issues(schema.safeParse({ ...filled, s3Endpoint: 's3.example.org' }))).toEqual({
      s3Endpoint: 'admin.bridges.errors.endpoint',
    });
    expect(issues(schema.safeParse({ ...filled, mode: 'cluster' }))).toEqual({ mode: 'invalid' });
    expect(schema.safeParse({ ...filled, mode: 'local' }).success).toBe(true);
  });

  it('the `Bridge` body: metadata with the four keys, without sentinels or empties', () => {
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
    // No more typed `configuration`: the server returns the client files.
    expect(toBridgePayload(filled)).not.toHaveProperty('configuration');
  });

  it('bucket = S3 NAME (host of uri.path), not the id; s3 and managed only; one choice per name', () => {
    expect(s3BucketName({ id: 'bkt_1', uri: { type: 's3', path: 's3://energie-demo/raw/' } })).toBe(
      'energie-demo',
    );
    expect(s3BucketName({ id: 'bkt_2', uri: { type: 'managed', path: 's3://models' } })).toBe('models');
    expect(
      s3BucketName({ id: 'bkt_3', uri: { type: 'azure', path: 'abfs://c@a.dfs.core.windows.net' } }),
    ).toBe(undefined);
    expect(s3BucketName({ id: 'bkt_4', uri: { type: 's3', path: '' } })).toBe(undefined);
    expect(
      bucketOptions([
        { id: 'bkt_energie_demo', name: 'energie-demo', uri: { type: 's3', path: 's3://energie-demo' } },
        { id: 'bkt_models', name: 'models', uri: { type: 'managed', path: 's3://energie-demo-models' } },
        { id: 'bkt_duplicate', name: 'duplicate', uri: { type: 's3', path: 's3://energie-demo/other' } },
        { id: 'bkt_azure', name: 'azure', uri: { type: 'azure', path: 'abfs://x@y' } },
      ]),
    ).toEqual([
      { value: 'energie-demo', label: 's3://energie-demo' },
      { value: 'energie-demo-models', label: 'models · s3://energie-demo-models' },
    ]);
  });

  it('catalogs: locked identities discarded, automatic instance type first, current value kept', () => {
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

  it('editing: the type is no longer a field', () => {
    expect(bridgeFields(t).map((field) => field.name)).toContain('type');
    expect(bridgeFields(t, undefined, { mode: 'edit' }).map((field) => field.name)).not.toContain('type');
  });
});

describe('YARN bridge — editing as JSON Patch', () => {
  const bridge: ContractBridge = {
    id: 'brg_yarn_cdh_nantes',
    type: 'yarn',
    description: 'Bridge CDH',
    configuration: { 'core-site.xml': '<configuration/>', 'graal-yarn.tokens': 'SERUUw==' },
    metadata: {
      project_id: 'prj_conso',
      identity_id: 'idn_agent_mcp',
      infrastructure_id: 'inf_graal_run',
      bucket: 'energie-demo',
      mode: 'distributed',
      otherValue: 'gardée',
    },
  };

  it('values read back; absent optional ones = sentinels', () => {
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

  it('without changes, no operation; the returned configuration (and the token) is never rewritten', () => {
    expect(toJsonPatch(bridge, toBridgeEditPayload(bridge, bridgeValuesOf(bridge)))).toEqual([]);
    const operations = toJsonPatch(
      bridge,
      toBridgeEditPayload(bridge, {
        ...bridgeValuesOf(bridge),
        mode: MODE_DEFAULT,
        instanceType: 'Standard_General_D4_v1',
        bucket: 'energie-demo-models',
      }),
    );
    expect(operations).toEqual([
      { op: 'replace', path: '/metadata/bucket', value: 'energie-demo-models' },
      { op: 'remove', path: '/metadata/mode' },
      { op: 'add', path: '/metadata/instance_type', value: 'Standard_General_D4_v1' },
    ]);
    expect(operations.some((operation) => operation.path.startsWith('/configuration'))).toBe(false);
  });

  it('a non-empty patch also empties `configuration`: the returned token is never saved to the database', () => {
    const operations = [{ op: 'replace' as const, path: '/description', value: 'x' }];
    expect(bridgePatch(bridge, operations)).toEqual([...operations, CLEAR_RENDERED_CONFIGURATION]);
    expect(CLEAR_RENDERED_CONFIGURATION).toEqual({ op: 'replace', path: '/configuration', value: {} });
    // Without a change, nothing is sent (ResourceForm does not call onPatch): nothing is added.
    expect(bridgePatch(bridge, [])).toEqual([]);
  });
});
