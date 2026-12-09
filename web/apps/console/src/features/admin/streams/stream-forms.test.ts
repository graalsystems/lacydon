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

  it('nom : minuscules, chiffres, . _ -, 249 caractères au plus', () => {
    expect(TOPIC_NAME.test('mesures-postes-sources')).toBe(true);
    expect(TOPIC_NAME.test('Mesures')).toBe(false);
    expect(TOPIC_NAME.test('a'.repeat(250))).toBe(false);
    expect(issues(schema.safeParse({ ...streamDefaults(catalogs), name: '' }))).toEqual({ name: 'required' });
  });

  it('défauts : Kafka géré, l’infrastructure unique et le premier type d’instance pris d’office', () => {
    expect(streamDefaults(catalogs)).toMatchObject({
      engine: 'kafka',
      infrastructure: 'inf_graal_run',
      instanceType: 'D2',
      identity: 'idn_agent_mcp',
    });
    expect(issues(schema.safeParse({ ...streamDefaults(catalogs), name: 'releves' }))).toEqual({});
  });

  it('identité exigée pour TOUT flux, géré comme externe (colonne NOT NULL côté serveur)', () => {
    const sans = { ...streamDefaults(catalogs), name: 'releves', identity: '' };
    expect(issues(schema.safeParse(sans))).toEqual({ identity: 'required' });
    expect(issues(schema.safeParse({ ...sans, engine: 'external' }))).toEqual({ identity: 'required' });
    expect(issues(schema.safeParse({ ...sans, identity: 'idn_inconnue' }))).toEqual({ identity: 'required' });
    expect(streamDefaults({ ...catalogs, identities: [] })).toMatchObject({ identity: '' });
  });

  it('géré : infrastructure et type d’instance exigés, connus ; externe : ni l’un ni l’autre', () => {
    const managed = { ...streamDefaults(catalogs), name: 'releves', infrastructure: '', instanceType: 'X' };
    expect(issues(schema.safeParse(managed))).toEqual({
      infrastructure: 'required',
      instanceType: 'required',
    });
    expect(issues(schema.safeParse({ ...managed, engine: 'external' }))).toEqual({});
  });

  it('conf Kafka : lignes clé=valeur, une ligne illisible est refusée avant l’envoi', () => {
    expect(parseConf('log.retention.hours=24\n\n# commentaire\nnum.partitions = 3')).toEqual({
      'log.retention.hours': '24',
      'num.partitions': '3',
    });
    expect(parseConf('Log.Retention=1')).toBeUndefined();
    expect(parseConf('sans-egal')).toBeUndefined();
    expect(
      issues(schema.safeParse({ ...streamDefaults(catalogs), name: 'releves', conf: 'pas une clé' })),
    ).toEqual({ conf: 'admin.streams.errors.conf' });
  });

  it('corps : Kafka géré (un nœud, conf), Pulsar géré (sans conf), externe (sans options)', () => {
    expect(
      toStreamPayload({ ...streamDefaults(catalogs), name: 'releves', conf: 'log.retention.hours=24' }),
    ).toEqual({
      name: 'releves',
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
        name: 'amont',
        engine: 'external',
        username: 'lecteur',
        password: 's3cret',
      }),
    ).toEqual({
      name: 'amont',
      identity_id: 'idn_agent_mcp',
      type: 'external',
      username: 'lecteur',
      password: 's3cret',
    });
  });

  it('champs : infrastructure et type d’instance pour un flux géré, conf pour Kafka, identifiants pour un externe', () => {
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

  it('modification : nom et description, en JSON Patch minimal ; jamais le moteur', () => {
    const stream = {
      id: 'str_1',
      name: 'releves',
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

  it('étiquettes : envoyées à la création si présentes, omises sinon ; clé invalide refusée', () => {
    expect(
      toStreamPayload({ ...streamDefaults(catalogs), name: 'releves', labels: { domaine: 'reseau' } }),
    ).toMatchObject({ name: 'releves', labels: { domaine: 'reseau' } });
    expect(toStreamPayload({ ...streamDefaults(catalogs), name: 'releves' })).not.toHaveProperty('labels');
    expect(
      issues(schema.safeParse({ ...streamDefaults(catalogs), name: 'releves', labels: { '-x': 'y' } })),
    ).toEqual({ labels: 'invalidLabels' });
  });

  it('modification des étiquettes : add, replace, remove en JSON Patch', () => {
    const stream = { id: 'str_1', name: 'releves', labels: { domaine: 'reseau' } };
    expect(streamValuesOf(stream)['labels']).toEqual({ domaine: 'reseau' });
    expect(toJsonPatch(stream, toStreamEditPayload(stream, streamValuesOf(stream)))).toEqual([]);
    expect(
      toJsonPatch(
        stream,
        toStreamEditPayload(stream, { ...streamValuesOf(stream), labels: { domaine: 'eau' } }),
      ),
    ).toEqual([{ op: 'replace', path: '/labels/domaine', value: 'eau' }]);
    expect(
      toJsonPatch(stream, toStreamEditPayload(stream, { ...streamValuesOf(stream), labels: {} })),
    ).toEqual([{ op: 'remove', path: '/labels' }]);
    const bare = { id: 'str_2', name: 'evts' };
    expect(
      toJsonPatch(bare, toStreamEditPayload(bare, { ...streamValuesOf(bare), labels: { site: 'cholet' } })),
    ).toEqual([{ op: 'add', path: '/labels', value: { site: 'cholet' } }]);
  });

  it('moteur affiché : kafka, pulsar, external', () => {
    expect(engineOf({ type: 'managed', options: { type: 'pulsar' } })).toBe('pulsar');
    expect(engineOf({ type: 'external' })).toBe('external');
    expect(engineOf({})).toBeUndefined();
  });

  it('refus du serveur traduits : clé réservée, type d’instance inconnu ; le reste passe tel quel', () => {
    const reserved = new ApiError(400, {
      code: 'STREAM_INVALID',
      message: 'Stream invalid: conf: listeners is set by the platform',
    });
    expect(streamRefusal(t, reserved)).toBe('admin.streams.refusals.reservedKey:listeners');
    const traduite = withStreamReason(t, reserved);
    expect(traduite).toBeInstanceOf(ApiError);
    expect((traduite as ApiError).body).toMatchObject({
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
    const autre = new ApiError(400, { code: 'MISSING_PARAMETER', message: 'x' });
    expect(withStreamReason(t, autre)).toBe(autre);
  });
});
