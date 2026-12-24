// SPDX-License-Identifier: Apache-2.0
import { ApiError, toJsonPatch } from '@graal/api';
import { describe, expect, it } from 'vitest';
import { issues, t } from '../shared/form-test-kit';
import { engineOf } from './stream-api';
import { streamRefusal, withStreamReason } from './stream-errors';
import {
  parseConf,
  streamDefaults,
  streamEditSchema,
  streamFields,
  streamSchema,
  streamValuesOf,
  toStreamEditPayload,
  toStreamPayload,
  TOPIC_NAME,
} from './stream-forms';

const catalogs = {
  instanceTypes: [{ value: 'D2', label: 'D2 — 2 vCPU · 4Gi' }],
  infrastructures: [{ value: 'inf_graal_run', label: 'graal-run' }],
  identities: [{ value: 'idn_agent_mcp', label: 'agent-mcp' }],
};

describe('stream', () => {
  const schema = streamSchema(t, catalogs);

  it('name: lowercase letters, digits, . _ -, 249 characters at most', () => {
    expect(TOPIC_NAME.test('substation-measurements')).toBe(true);
    expect(TOPIC_NAME.test('Measurements')).toBe(false);
    expect(TOPIC_NAME.test('a'.repeat(250))).toBe(false);
    expect(issues(schema.safeParse({ ...streamDefaults(catalogs), name: '' }))).toEqual({ name: 'required' });
  });

  it('defaults: managed Kafka, the single infrastructure and the first instance type chosen automatically', () => {
    expect(streamDefaults(catalogs)).toMatchObject({
      engine: 'kafka',
      infrastructure: 'inf_graal_run',
      instanceType: 'D2',
      identity: 'idn_agent_mcp',
    });
    expect(issues(schema.safeParse({ ...streamDefaults(catalogs), name: 'readings' }))).toEqual({});
  });

  it('identity required for EVERY stream, managed or external (NOT NULL column server-side)', () => {
    const without = { ...streamDefaults(catalogs), name: 'readings', identity: '' };
    expect(issues(schema.safeParse(without))).toEqual({ identity: 'required' });
    expect(issues(schema.safeParse({ ...without, engine: 'external' }))).toEqual({ identity: 'required' });
    expect(issues(schema.safeParse({ ...without, identity: 'idn_unknown' }))).toEqual({
      identity: 'required',
    });
    expect(streamDefaults({ ...catalogs, identities: [] })).toMatchObject({ identity: '' });
  });

  it('managed: infrastructure and instance type required, known; external: neither', () => {
    const managed = { ...streamDefaults(catalogs), name: 'readings', infrastructure: '', instanceType: 'X' };
    expect(issues(schema.safeParse(managed))).toEqual({
      infrastructure: 'required',
      instanceType: 'required',
    });
    expect(issues(schema.safeParse({ ...managed, engine: 'external' }))).toEqual({});
  });

  it('Kafka conf: key=value lines, an unreadable line is refused before sending', () => {
    expect(parseConf('log.retention.hours=24\n\n# comment\nnum.partitions = 3')).toEqual({
      'log.retention.hours': '24',
      'num.partitions': '3',
    });
    expect(parseConf('Log.Retention=1')).toBeUndefined();
    expect(parseConf('no-equals')).toBeUndefined();
    expect(
      issues(schema.safeParse({ ...streamDefaults(catalogs), name: 'readings', conf: 'not a key' })),
    ).toEqual({ conf: 'admin.streams.errors.conf' });
  });

  it('body: managed Kafka (one node, conf), managed Pulsar (no conf), external (no options)', () => {
    expect(
      toStreamPayload({ ...streamDefaults(catalogs), name: 'readings', conf: 'log.retention.hours=24' }),
    ).toEqual({
      name: 'readings',
      identity_id: 'idn_agent_mcp',
      type: 'managed',
      infrastructure_id: 'inf_graal_run',
      options: {
        type: 'kafka',
        broker_instance_type: 'D2',
        number_brokers: 1,
        conf: { 'log.retention.hours': '24' },
      },
    });
    expect(
      toStreamPayload({ ...streamDefaults(catalogs), name: 'evts', engine: 'pulsar', conf: 'ignoree=1' }),
    ).toEqual({
      name: 'evts',
      identity_id: 'idn_agent_mcp',
      type: 'managed',
      infrastructure_id: 'inf_graal_run',
      options: { type: 'pulsar', broker_instance_type: 'D2', number_brokers: 1 },
    });
    expect(
      toStreamPayload({
        ...streamDefaults(catalogs),
        name: 'upstream',
        engine: 'external',
        username: 'reader',
        password: 's3cret',
      }),
    ).toEqual({
      name: 'upstream',
      identity_id: 'idn_agent_mcp',
      type: 'external',
      username: 'reader',
      password: 's3cret',
    });
  });

  it('fields: infrastructure and instance type for a managed stream, conf for Kafka, credentials for an external one', () => {
    const visible = (engine: string) =>
      streamFields(t, catalogs)
        .filter((field) => !field.visibleWhen || field.visibleWhen({ engine }))
        .map((field) => field.name);
    expect(visible('kafka')).toEqual([
      'name',
      'engine',
      'identity',
      'infrastructure',
      'instanceType',
      'conf',
      'description',
      'labels',
    ]);
    expect(visible('pulsar')).toEqual([
      'name',
      'engine',
      'identity',
      'infrastructure',
      'instanceType',
      'description',
      'labels',
    ]);
    expect(visible('external')).toEqual([
      'name',
      'engine',
      'identity',
      'username',
      'password',
      'description',
      'labels',
    ]);
  });

  it('update: name and description, as minimal JSON Patch; never the engine', () => {
    const stream = {
      id: 'str_1',
      name: 'readings',
      identity_id: 'idn_agent_mcp',
      description: 'Relevés',
      type: 'managed',
      options: { type: 'kafka' },
    };
    expect(issues(streamEditSchema(t).safeParse(streamValuesOf(stream)))).toEqual({});
    expect(
      toJsonPatch(
        stream,
        toStreamEditPayload(stream, { ...streamValuesOf(stream), description: 'Relevés minute' }),
      ),
    ).toEqual([{ op: 'replace', path: '/description', value: 'Relevés minute' }]);
  });

  it('labels: sent at creation if present, omitted otherwise; invalid key refused', () => {
    expect(
      toStreamPayload({ ...streamDefaults(catalogs), name: 'readings', labels: { domain: 'reseau' } }),
    ).toMatchObject({ name: 'readings', labels: { domain: 'reseau' } });
    expect(toStreamPayload({ ...streamDefaults(catalogs), name: 'readings' })).not.toHaveProperty('labels');
    expect(
      issues(schema.safeParse({ ...streamDefaults(catalogs), name: 'readings', labels: { '-x': 'y' } })),
    ).toEqual({ labels: 'invalidLabels' });
  });

  it('label update: add, replace, remove as JSON Patch', () => {
    const stream = { id: 'str_1', name: 'readings', labels: { domain: 'reseau' } };
    expect(streamValuesOf(stream)['labels']).toEqual({ domain: 'reseau' });
    expect(toJsonPatch(stream, toStreamEditPayload(stream, streamValuesOf(stream)))).toEqual([]);
    expect(
      toJsonPatch(
        stream,
        toStreamEditPayload(stream, { ...streamValuesOf(stream), labels: { domain: 'eau' } }),
      ),
    ).toEqual([{ op: 'replace', path: '/labels/domain', value: 'eau' }]);
    expect(
      toJsonPatch(stream, toStreamEditPayload(stream, { ...streamValuesOf(stream), labels: {} })),
    ).toEqual([{ op: 'remove', path: '/labels' }]);
    const bare = { id: 'str_2', name: 'evts' };
    expect(
      toJsonPatch(bare, toStreamEditPayload(bare, { ...streamValuesOf(bare), labels: { site: 'cholet' } })),
    ).toEqual([{ op: 'add', path: '/labels', value: { site: 'cholet' } }]);
  });

  it('displayed engine: kafka, pulsar, external', () => {
    expect(engineOf({ type: 'managed', options: { type: 'pulsar' } })).toBe('pulsar');
    expect(engineOf({ type: 'external' })).toBe('external');
    expect(engineOf({})).toBeUndefined();
  });

  it('translated server refusals: reserved key, unknown instance type; the rest passes as is', () => {
    const reserved = new ApiError(400, {
      code: 'STREAM_INVALID',
      message: 'Stream invalid: conf: listeners is set by the platform',
    });
    expect(streamRefusal(t, reserved)).toBe('admin.streams.refusals.reservedKey:listeners');
    const translated = withStreamReason(t, reserved);
    expect(translated).toBeInstanceOf(ApiError);
    expect((translated as ApiError).body).toMatchObject({
      reason: 'admin.streams.refusals.reservedKey:listeners',
    });
    expect(
      streamRefusal(
        t,
        new ApiError(400, {
          code: 'WRONG_TYPE_PARAMETER',
          message: 'Parameter broker_instance_type is expected to be a known instance type, got value: X',
        }),
      ),
    ).toBe('admin.streams.refusals.instanceType');
    expect(
      streamRefusal(
        t,
        new ApiError(400, {
          code: 'MISSING_PARAMETER',
          message: 'Parameter identity_id is mandatory',
          errors: [{ field: 'identity_id', code: 'MISSING_PARAMETER' }],
        }),
      ),
    ).toBe('admin.streams.refusals.identity');
    const otherValue = new ApiError(400, { code: 'MISSING_PARAMETER', message: 'x' });
    expect(withStreamReason(t, otherValue)).toBe(otherValue);
  });
});
