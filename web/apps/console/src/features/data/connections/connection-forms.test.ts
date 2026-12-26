// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { CONNECTION_TYPES, connectionDestination, defaultPort, type ConnectionType } from './connection-api';
import {
  connectionDefaults,
  connectionFields,
  connectionSchema,
  connectionValues,
  formDestination,
  secretChoices,
  toConnectionEditPayload,
  toConnectionPayload,
  type ConnectionCatalogs,
} from './connection-forms';
import { childObject, crumbsOf, isFolder } from './connection-explore';

const t = ((key: string) => key) as unknown as TFunction;
const CATALOGS: ConnectionCatalogs = {
  buckets: [{ value: 'bkt_energie_demo', label: 'energie-demo' }],
  secrets: [
    { id: 'sec_pg', name: 'PG_PASSWORD', host: 'pg.example.internal:5432' },
    { id: 'sec_sftp', name: 'SFTP_PASSWORD', host: 'sftp.example.com:22' },
  ],
};
const issues = (values: Record<string, unknown>, mode: 'create' | 'edit' = 'create') => {
  const result = connectionSchema(t, CATALOGS, mode).safeParse(values);
  return result.success
    ? {}
    : Object.fromEntries(result.error.issues.map((issue) => [issue.path.join('.'), issue.message]));
};

describe('connections — destination and ports (DataConnection#destination)', () => {
  it('lowercase host:port, default port of the type', () => {
    expect(defaultPort('postgresql')).toBe(5432);
    expect(defaultPort('mariadb')).toBe(3306);
    expect(defaultPort('sqlserver')).toBe(1433);
    expect(defaultPort('oracle')).toBe(1521);
    expect(defaultPort('sftp')).toBe(22);
    expect(defaultPort('hdfs')).toBe(9870);
    expect(connectionDestination({ type: 'postgresql', host: ' PG.Example.Internal ' })).toBe(
      'pg.example.internal:5432',
    );
    expect(connectionDestination({ type: 'mysql', host: 'db', port: 3307 })).toBe('db:3307');
  });

  it('an API: the host of the base URL, 443 or 80 by default; S3 and an incomplete connection: none', () => {
    expect(connectionDestination({ type: 'http', base_url: 'https://API.example.com' })).toBe(
      'api.example.com:443',
    );
    expect(connectionDestination({ type: 'http', base_url: 'http://api.example.com' })).toBe(
      'api.example.com:80',
    );
    expect(connectionDestination({ type: 'http', base_url: 'https://api.example.com:8443' })).toBe(
      'api.example.com:8443',
    );
    expect(connectionDestination({ type: 'http', base_url: 'not a url' })).toBeUndefined();
    expect(connectionDestination({ type: 's3', host: 'ignore' })).toBeUndefined();
    expect(connectionDestination({ type: 'sftp' })).toBeUndefined();
  });
});

describe('connections — creation form', () => {
  it('only offers the project secrets, never a bucket secret', () => {
    const choices = secretChoices(
      [
        { id: 'a', name: 'A', labels: { 'graal.systems/project': 'prj', 'lowcode-host': 'h:1' } },
        { id: 'b', name: 'B', labels: { 'graal.systems/project': 'other' } },
        { id: 'c', name: 'C', labels: { 'graal.systems/project': 'prj', bucket: 'bkt' } },
        { id: 'd', name: 'D' },
      ],
      'prj',
    );
    expect(choices).toEqual([{ id: 'a', name: 'A', host: 'h:1', keytab: false }]);
  });

  it('PostgreSQL: only the fields of the type are sent, never an empty string, never a secret value', () => {
    const payload = toConnectionPayload(
      {
        ...connectionDefaults('postgresql'),
        name: ' pg-conso ',
        host: 'pg.example.internal',
        database: 'conso',
        username: 'reader',
        sslMode: 'require',
        baseUrl: 'https://ignore.example',
        bucket: 'bkt_energie_demo',
        secretMode: 'existing',
        secretId: 'sec_pg',
      },
      'prj',
    );
    expect(payload).toEqual({
      connection: {
        name: 'pg-conso',
        type: 'postgresql',
        host: 'pg.example.internal',
        username: 'reader',
        database: 'conso',
        ssl_mode: 'require',
        secret_id: 'sec_pg',
      },
    });
  });

  it('“driver default” sends no ssl_mode; an API without authentication has no secret', () => {
    const pg = toConnectionPayload({ ...connectionDefaults('postgresql'), name: 'pg', host: 'h' }, 'prj');
    expect(pg.connection).not.toHaveProperty('ssl_mode');
    const http = toConnectionPayload(
      {
        ...connectionDefaults('http'),
        name: 'api',
        baseUrl: 'https://api.example.com',
        path: '/v1',
        secretId: 'sec_pg',
      },
      'prj',
    );
    expect(http.connection).toEqual({
      name: 'api',
      type: 'http',
      base_url: 'https://api.example.com',
      auth_type: 'none',
      path: '/v1',
    });
  });

  it('create the secret here: it is sent with the project and destination labels', () => {
    const payload = toConnectionPayload(
      {
        ...connectionDefaults('sftp'),
        name: 'sftp-meteo',
        host: 'SFTP.example.com',
        username: 'graal',
        secretMode: 'new',
        secretName: 'SFTP_METEO',
        secretValue: ' mot de passe ',
      },
      'prj_conso',
    );
    expect(payload.connection).not.toHaveProperty('secret_id');
    expect(payload.secret).toEqual({
      name: 'SFTP_METEO',
      data: 'IG1vdCBkZSBwYXNzZSA=', // the base64 of the value, spaces kept
      description: 'sftp-meteo',
      labels: { 'graal.systems/project': 'prj_conso', 'lowcode-host': 'sftp.example.com:22' },
    });
  });

  it('a private key keeps its lines: SFTP and service account key, never a password or a keytab', () => {
    const multiline = (values: Record<string, unknown>) =>
      connectionFields(t, CATALOGS, 'create')
        .filter((field) => field.kind === 'secret' && (field.visibleWhen?.(values) ?? true))
        .map((field) => [field.name, field.multiline === true]);
    const created = (type: ConnectionType) => ({ ...connectionDefaults(type), secretMode: 'new' });
    expect(multiline(created('sftp'))).toEqual([['secretValue', true]]);
    expect(multiline(created('postgresql'))).toEqual([['secretValue', false]]);
    expect(multiline({ ...created('http'), authType: 'oauth2-jwt-bearer' })).toEqual([['secretKey', true]]);
    expect(
      multiline({ ...created('hdfs'), kerberosLegacy: true, kerberosPrincipal: 'graal@EXAMPLE.ORG' }),
    ).toEqual([['secretValue', false]]);
  });

  it('S3: the bucket, no host or secret', () => {
    const payload = toConnectionPayload(
      {
        ...connectionDefaults('s3'),
        name: 's3',
        bucket: 'bkt_energie_demo',
        path: 'raw/',
        host: 'ignore',
        secretId: 'x',
      },
      'prj',
    );
    expect(payload).toEqual({
      connection: { name: 's3', type: 's3', bucket_id: 'bkt_energie_demo', path: 'raw/' },
    });
  });

  it('validates by type: host required, URL without path, known bucket, named header', () => {
    expect(issues({ ...connectionDefaults('postgresql'), name: 'pg', secretMode: 'none' })).toMatchObject({
      host: 'required',
    });
    expect(
      issues({ ...connectionDefaults('http'), name: 'api', baseUrl: 'https://api.example.com/v1' }),
    ).toMatchObject({
      baseUrl: 'connections.errors.baseUrl',
    });
    expect(
      issues({
        ...connectionDefaults('http'),
        name: 'api',
        baseUrl: 'https://api.example.com',
        authType: 'header',
        secretMode: 'none',
      }),
    ).toMatchObject({ authHeader: 'required' });
    expect(issues({ ...connectionDefaults('s3'), name: 's3', bucket: 'unknown' })).toMatchObject({
      bucket: 'required',
    });
    expect(
      issues({ ...connectionDefaults('postgresql'), name: 'PG CONSO', host: 'h', secretMode: 'none' }),
    ).toMatchObject({
      name: 'connections.errors.name',
    });
  });

  it('a chosen secret must be bound to THE connection’s destination (CONNECTION_SECRET)', () => {
    const values = {
      ...connectionDefaults('postgresql'),
      name: 'pg',
      host: 'pg.example.internal',
      secretMode: 'existing',
      secretId: 'sec_sftp',
    };
    expect(issues(values)).toMatchObject({ secretId: 'connections.errors.secretHost' });
    expect(issues({ ...values, secretId: 'sec_pg' })).toEqual({});
    expect(issues({ ...values, secretId: 'sec_pg', port: 5433 })).toMatchObject({
      secretId: 'connections.errors.secretHost',
    });
    expect(formDestination({ ...values, port: 5433 })).toBe('pg.example.internal:5433');
  });

  it('a secret created here requires a valid name, a value and a destination', () => {
    expect(
      issues({
        ...connectionDefaults('sftp'),
        name: 'sftp',
        secretMode: 'new',
        secretName: 'mal nommé',
        secretValue: '',
      }),
    ).toMatchObject({
      host: 'required',
      secretName: 'connections.errors.secretName',
      secretValue: 'required',
    });
  });

  it('fields follow the type; the definition shows neither the type nor secret creation', () => {
    const visible = (values: Record<string, unknown>, mode: 'create' | 'edit' = 'create') =>
      connectionFields(t, CATALOGS, mode)
        .filter((field) => !field.visibleWhen || field.visibleWhen(values))
        .map((field) => field.name);
    expect(visible(connectionDefaults('postgresql'))).toEqual([
      'name',
      'type',
      'host',
      'port',
      'database',
      'schema',
      'username',
      'sslMode',
      'secretMode',
      'secretId',
      'description',
    ]);
    expect(visible(connectionDefaults('s3'))).toEqual(['name', 'type', 'bucket', 'path', 'description']);
    expect(visible({ ...connectionDefaults('sftp'), secretMode: 'new' })).toEqual([
      'name',
      'type',
      'host',
      'port',
      'username',
      'hostKey',
      'path',
      'secretMode',
      'secretName',
      'secretValue',
      'description',
    ]);
    expect(visible({ ...connectionDefaults('http'), authType: 'header' })).toContain('authHeader');
    expect(visible(connectionDefaults('hdfs'))).toContain('rpcPort');
    const edit = connectionFields(t, CATALOGS, 'edit');
    expect(edit.map((field) => field.name)).not.toContain('type');
    expect(edit.map((field) => field.name)).not.toContain('secretValue');
    expect(edit.find((field) => field.name === 'secretMode')?.options?.map((option) => option.value)).toEqual(
      ['none', 'existing'],
    );
  });
});

describe('connections — kerberized hdfs, old mode (ADR 0105, lot H1; deprecated by ADR 0114 K2)', () => {
  const kerberized = {
    ...connectionDefaults('hdfs'),
    name: 'lac',
    host: 'nn.lac.internal',
    username: 'ignore',
    kerberosLegacy: true,
    kerberosPrincipal: 'graal-svc@LAC.INTERNAL',
    kerberosKdcs: 'kdc1.lac.internal, kdc2.lac.internal:88, kdc1.lac.internal',
    datanodes: 'dn1.lac.internal dn2.lac.internal',
    secretMode: 'existing',
    secretId: 'sec_keytab',
  };
  const catalogs: ConnectionCatalogs = {
    ...CATALOGS,
    secrets: [
      { id: 'sec_keytab', name: 'KEYTAB', host: 'nn.lac.internal:9870', keytab: true },
      { id: 'sec_mdp', name: 'MDP', host: 'nn.lac.internal:9870' },
    ],
  };
  const failures = (values: Record<string, unknown>) => {
    const result = connectionSchema(t, catalogs, 'create').safeParse(values);
    return result.success
      ? {}
      : Object.fromEntries(result.error.issues.map((i) => [i.path.join('.'), i.message]));
  };

  it('by default: the identity selector, old mode collapsed; without identity, no secret or KDC', () => {
    const visible = (values: Record<string, unknown>) =>
      connectionFields(t, catalogs, 'create')
        .filter((field) => field.visibleWhen?.(values) ?? true)
        .map((field) => field.name);
    const names = visible(connectionDefaults('hdfs'));
    expect(names).toEqual(
      expect.arrayContaining(['username', 'datanodes', 'kerberosIdentity', 'kerberosLegacy']),
    );
    expect(names).not.toContain('kerberosPrincipal');
    expect(names).not.toContain('secretMode');
    expect(names).not.toContain('kerberosKdcs');
    expect(failures({ ...connectionDefaults('hdfs'), name: 'lac', host: 'nn' })).toEqual({});
    // "Old mode" expanded: the deprecated fields, plus the selector.
    const legacy = visible({ ...connectionDefaults('hdfs'), kerberosLegacy: true });
    expect(legacy).toContain('kerberosPrincipal');
    expect(legacy).not.toContain('kerberosIdentity');
  });

  it('with principal: KDCs required, keytab as secret, split lists, no user', () => {
    expect(failures(kerberized)).toEqual({});
    expect(toConnectionPayload(kerberized, 'prj').connection).toEqual({
      name: 'lac',
      type: 'hdfs',
      host: 'nn.lac.internal',
      kerberos_principal: 'graal-svc@LAC.INTERNAL',
      kerberos_kdcs: ['kdc1.lac.internal', 'kdc2.lac.internal:88'],
      datanodes: ['dn1.lac.internal', 'dn2.lac.internal'],
      secret_id: 'sec_keytab',
    });
    expect(failures({ ...kerberized, kerberosKdcs: '' })).toMatchObject({ kerberosKdcs: 'required' });
    // A keytab is only used for Kerberos, and Kerberos only accepts a keytab (label graal.systems/kerberos-keytab).
    expect(failures({ ...kerberized, secretId: 'sec_mdp' })).toMatchObject({
      secretId: 'connections.errors.notKeytab',
    });
    const created = toConnectionPayload(
      { ...kerberized, secretMode: 'new', secretName: 'LAC_KEYTAB', secretValue: 'BQIAAA==' },
      'prj',
    );
    // A keytab is binary: typed already in base64, sent as typed; its help says so.
    expect(created.secret?.data).toBe('BQIAAA==');
    const help = (values: Record<string, unknown>) =>
      connectionFields(t, CATALOGS, 'create')
        .filter((field) => field.name === 'secretValue' && (field.visibleWhen?.(values) ?? true))
        .map((field) => field.description);
    expect(help({ ...kerberized, secretMode: 'new' })).toEqual(['connections.fields.secretKeytabHelp']);
    expect(help({ ...connectionDefaults('postgresql'), secretMode: 'new' })).toEqual([
      'connections.fields.secretValueHelp',
    ]);
    expect(created.secret?.labels).toEqual({
      'graal.systems/project': 'prj',
      'lowcode-host': 'nn.lac.internal:9870',
      'graal.systems/kerberos-keytab': 'true',
    });
    expect(failures({ ...kerberized, kerberosPrincipal: 'no-realm' })).toMatchObject({
      kerberosPrincipal: 'connections.errors.principal',
    });
    expect(failures({ ...kerberized, kerberosKdcs: 'a,b,c,d,e,f' })).toMatchObject({
      kerberosKdcs: 'connections.errors.hosts',
    });
    expect(failures({ ...kerberized, datanodes: 'dn1;rm -rf' })).toMatchObject({
      datanodes: 'connections.errors.hosts',
    });
  });

  it('read back then rewritten: no operation; removing Kerberos removes its fields', () => {
    const read = {
      id: 'cnx_lac',
      name: 'lac',
      type: 'hdfs',
      host: 'nn.lac.internal',
      secret_id: 'sec_keytab',
      kerberos_principal: 'graal-svc@LAC.INTERNAL',
      kerberos_kdcs: ['kdc1.lac.internal'],
      datanodes: ['dn1.lac.internal'],
    };
    expect(toJsonPatch(read, toConnectionEditPayload(read, connectionValues(read)))).toEqual([]);
    // Read back, a connection in the old mode opens expanded (`kerberosLegacy`).
    expect(connectionValues(read)).toMatchObject({ kerberosLegacy: true, kerberosIdentity: 'none' });
    const simple = toConnectionEditPayload(read, { ...connectionValues(read), kerberosPrincipal: '' });
    expect(simple).not.toHaveProperty('kerberos_principal');
    expect(simple).not.toHaveProperty('kerberos_kdcs');
    expect(simple).not.toHaveProperty('secret_id');
  });
});

describe('connections — Hive metastore (ADR 0106, lot H2a)', () => {
  it('no user or path; Kerberos like hdfs, without datanodes or RPC port', () => {
    const names = (values: Record<string, unknown>) =>
      connectionFields(t, CATALOGS, 'create')
        .filter((field) => field.visibleWhen?.(values) ?? true)
        .map((field) => field.name);
    const simple = { ...connectionDefaults('hive-metastore'), name: 'hms', host: 'hms.lac.internal' };
    expect(names(simple)).toEqual(expect.arrayContaining(['host', 'port', 'kerberosIdentity']));
    for (const hidden of ['username', 'path', 'rpcPort', 'datanodes', 'secretMode'])
      expect(names(simple)).not.toContain(hidden);
    expect(toConnectionPayload({ ...simple, username: 'hive', path: '/x' }, 'prj').connection).toEqual({
      name: 'hms',
      type: 'hive-metastore',
      host: 'hms.lac.internal',
    });
    expect(names(simple)).toContain('catalogSync');
    expect(toConnectionPayload({ ...simple, catalogSync: true }, 'prj').connection).toMatchObject({
      catalog_sync: true,
    });
    expect(names(simple)).toContain('hiveVersion');
    expect(toConnectionPayload(simple, 'prj').connection).not.toHaveProperty('hive_version');
    expect(toConnectionPayload({ ...simple, hiveVersion: '4' }, 'prj').connection).toMatchObject({
      hive_version: '4',
    });
    const kerberized = {
      ...simple,
      kerberosLegacy: true,
      kerberosPrincipal: 'graal-svc@LAC.INTERNAL',
      kerberosKdcs: 'kdc.lac.internal',
      secretMode: 'new',
      secretName: 'HMS_KEYTAB',
      secretValue: 'BQIAAA==',
    };
    const payload = toConnectionPayload(kerberized, 'prj');
    expect(payload.connection).toMatchObject({
      kerberos_principal: 'graal-svc@LAC.INTERNAL',
      kerberos_kdcs: ['kdc.lac.internal'],
    });
    expect(payload.secret?.labels).toMatchObject({
      'lowcode-host': 'hms.lac.internal:9083',
      'graal.systems/kerberos-keytab': 'true',
    });
  });
});

describe('connections — the typed secret is encoded, the platform opens it', () => {
  const typed = ' pàss € 🔑 ';

  it.each([
    ['database password', { ...connectionDefaults('postgresql'), host: 'pg.internal' }],
    ['SFTP password', { ...connectionDefaults('sftp'), host: 'sftp.internal' }],
    ...['bearer', 'basic', 'header'].map(
      (authType) =>
        [
          `HTTP ${authType}`,
          { ...connectionDefaults('http'), baseUrl: 'https://api.internal', authType, authHeader: 'X-Key' },
        ] as const,
    ),
  ] as const)('%s: base64 of its UTF-8 bytes, nothing trimmed', (_, values) => {
    const payload = toConnectionPayload(
      { ...values, name: 'c', secretMode: 'new', secretName: 'S', secretValue: typed },
      'prj',
    );
    const data = payload.secret?.data ?? '';
    const bytes = Uint8Array.from(atob(data), (char) => char.charCodeAt(0));
    expect(new TextDecoder().decode(bytes)).toBe(typed);
  });
});

describe('connections — definition as JSON Patch', () => {
  const original = {
    id: 'cnx_pg',
    name: 'pg',
    type: 'postgresql',
    project_id: 'prj',
    host: 'pg.example.internal',
    port: 5432,
    database: 'conso',
    secret_id: 'sec_pg',
    ssl_mode: 'require' as const,
    owner: 'usr',
  };

  it('without changes, no operation', () => {
    expect(toJsonPatch(original, toConnectionEditPayload(original, connectionValues(original)))).toEqual([]);
  });

  it('a changed field is replaced, an emptied field removed, server fields kept', () => {
    const operations = toJsonPatch(
      original,
      toConnectionEditPayload(original, {
        ...connectionValues(original),
        database: 'reseau',
        sslMode: 'default',
        secretMode: 'none',
        schema: 'public',
      }),
    );
    expect(operations).toEqual(
      expect.arrayContaining([
        { op: 'replace', path: '/database', value: 'reseau' },
        { op: 'remove', path: '/ssl_mode' },
        { op: 'remove', path: '/secret_id' },
        { op: 'add', path: '/schema', value: 'public' },
      ]),
    );
    expect(operations.map((operation) => operation.path)).not.toContain('/owner');
    expect(operations.map((operation) => operation.path)).not.toContain('/type');
  });

  it('hive_version: read back as is, removed when going back to the default', () => {
    const hms = {
      id: 'cnx_hms',
      name: 'hms',
      type: 'hive-metastore',
      project_id: 'prj',
      host: 'hms.lac.internal',
      hive_version: '4' as const,
    };
    expect(toJsonPatch(hms, toConnectionEditPayload(hms, connectionValues(hms)))).toEqual([]);
    expect(
      toJsonPatch(hms, toConnectionEditPayload(hms, { ...connectionValues(hms), hiveVersion: 'default' })),
    ).toEqual([{ op: 'remove', path: '/hive_version' }]);
  });
});

describe('connections: explorer paths', () => {
  it('a folder is listed, an object is previewed', () => {
    expect(isFolder('')).toBe(true);
    expect(isFolder('normales/')).toBe(true);
    expect(isFolder('normales/a.csv')).toBe(false);
  });

  it('child of a folder: full path, trailing slash for a folder', () => {
    expect(childObject('', { name: 'normales/', kind: 'directory' })).toBe('normales/');
    expect(childObject('', { name: 'normales', kind: 'directory' })).toBe('normales/');
    expect(childObject('normales/', { name: 'a.csv', kind: 'file' })).toBe('normales/a.csv');
    expect(childObject('', { name: 'public.regions', kind: 'table' })).toBe('public.regions');
  });

  it('breadcrumb: each parent folder, then the object', () => {
    expect(crumbsOf('a/b/')).toEqual([
      { path: 'a/', label: 'a' },
      { path: 'a/b/', label: 'b' },
    ]);
    expect(crumbsOf('a/b.csv')).toEqual([
      { path: 'a/', label: 'a' },
      { path: 'a/b.csv', label: 'b.csv' },
    ]);
  });
});

describe('connections — Kerberos identity (ADR 0114, lot K2)', () => {
  const catalogs: ConnectionCatalogs = {
    ...CATALOGS,
    identities: [{ value: 'kid_svc', label: 'svc-graal — svc-graal@AD.EXAMPLE.COM' }],
  };
  const failures = (values: Record<string, unknown>) => {
    const result = connectionSchema(t, catalogs, 'create').safeParse(values);
    return result.success
      ? {}
      : Object.fromEntries(result.error.issues.map((i) => [i.path.join('.'), i.message]));
  };
  const hdfs = { ...connectionDefaults('hdfs'), name: 'hdfs-ad', host: 'nn.ad.example.com' };

  it('a chosen identity: `kerberos_identity_id`, no secret, principal or user', () => {
    const values = {
      ...hdfs,
      username: 'ignore',
      kerberosIdentity: 'kid_svc',
      kerberosServicePrincipal: 'nn/_HOST@AD.EXAMPLE.COM',
    };
    expect(failures(values)).toEqual({});
    expect(toConnectionPayload(values, 'prj')).toEqual({
      connection: {
        name: 'hdfs-ad',
        type: 'hdfs',
        host: 'nn.ad.example.com',
        kerberos_identity_id: 'kid_svc',
        kerberos_service_principal: 'nn/_HOST@AD.EXAMPLE.COM',
      },
    });
    const visible = connectionFields(t, catalogs, 'create')
      .filter((field) => field.visibleWhen?.(values) ?? true)
      .map((field) => field.name);
    expect(visible).toEqual(expect.arrayContaining(['kerberosIdentity', 'kerberosServicePrincipal']));
    for (const hidden of ['username', 'secretMode', 'kerberosPrincipal', 'kerberosKdcs'])
      expect(visible).not.toContain(hidden);
  });

  it('an identity unknown to the project is refused before sending', () => {
    expect(failures({ ...hdfs, kerberosIdentity: 'kid_other' })).toMatchObject({
      kerberosIdentity: 'required',
    });
  });

  it('Kafka: declarable with Kerberos only (identity or old mode), without path or user', () => {
    const kafka = { ...connectionDefaults('kafka'), name: 'kafka-ad', host: 'broker.ad.example.com' };
    expect(failures(kafka)).toMatchObject({ kerberosIdentity: 'kerberosK2.connection.identityKafkaHelp' });
    expect(failures({ ...kafka, kerberosIdentity: 'kid_svc' })).toEqual({});
    expect(
      toConnectionPayload({ ...kafka, kerberosIdentity: 'kid_svc', path: '/x' }, 'prj').connection,
    ).toEqual({
      name: 'kafka-ad',
      type: 'kafka',
      host: 'broker.ad.example.com',
      kerberos_identity_id: 'kid_svc',
    });
    expect(failures({ ...kafka, kerberosLegacy: true })).toMatchObject({ kerberosPrincipal: 'required' });
  });

  it('moving from the old mode to an identity removes principal, KDC and keytab as JSON Patch', () => {
    const read = {
      id: 'cnx_hive',
      name: 'hive-ad',
      type: 'hive-metastore',
      host: 'hms.ad.example.com',
      secret_id: 'krb-hive-keytab',
      kerberos_principal: 'svc-hive@AD.EXAMPLE.COM',
      kerberos_kdcs: ['dc1.ad.example.com'],
    };
    const operations = toJsonPatch(
      read,
      toConnectionEditPayload(read, {
        ...connectionValues(read),
        kerberosLegacy: false,
        kerberosIdentity: 'kid_svc',
      }),
    );
    expect(operations).toEqual(
      expect.arrayContaining([
        { op: 'remove', path: '/secret_id' },
        { op: 'remove', path: '/kerberos_principal' },
        { op: 'remove', path: '/kerberos_kdcs' },
        { op: 'add', path: '/kerberos_identity_id', value: 'kid_svc' },
      ]),
    );
    expect(operations).toHaveLength(4);
  });

  it('a connection of the managed KDC (old mode) keeps `kerberos_managed` on read-back', () => {
    const read = { id: 'cnx', name: 'hdfs-kdc', type: 'hdfs', host: 'nn', kerberos_managed: true };
    expect(connectionValues(read)).toMatchObject({ kerberosLegacy: true, kerberosManaged: true });
    expect(toJsonPatch(read, toConnectionEditPayload(read, connectionValues(read)))).toEqual([]);
  });
});

describe('database kinds of add-on modules (ADR 0140)', () => {
  const kinds = [
    {
      id: 'sample-db',
      label: 'Sample database',
      database: 'none' as const,
      default_port: 7001,
      default_ssl_mode: 'verify' as const,
      ssl_modes: [
        { mode: 'disable' as const, default_port: 7000 },
        { mode: 'verify' as const, default_port: 7001 },
      ],
      driver_present: true,
      verified: false,
    },
  ];
  const values = {
    ...connectionDefaults(),
    name: 'sales',
    type: 'module:sample-db',
    host: 'db.example.com',
    database: 'left-over',
    username: 'reader',
  };

  it('sends type module with the kind, and binds the secret to the port of the chosen mode', () => {
    expect(formDestination(values, kinds)).toBe('db.example.com:7001');
    expect(formDestination({ ...values, sslMode: 'disable' }, kinds)).toBe('db.example.com:7000');
    const { connection } = toConnectionPayload(values, 'project-1', kinds);
    expect(connection).toMatchObject({ type: 'module', kind: 'sample-db', host: 'db.example.com' });
    expect(connection).not.toHaveProperty('database');
  });

  /** The fields shown for a choice of type, the kind's text being the key and its values. */
  const shown = (type: string) =>
    connectionFields(described, { buckets: [], secrets: [], kinds }, 'create').filter(
      (field) => !field.visibleWhen || field.visibleWhen({ ...values, type }),
    );
  const described = ((key: string, args?: Record<string, string>) =>
    args ? `${key} ${Object.values(args).join(' ')}` : key) as never;

  it('shows the fields as the kind describes them, without the help of the other types', () => {
    const fields = Object.fromEntries(shown('module:sample-db').map((field) => [field.name, field]));
    expect(fields['type']?.description).toBe('connections.kinds.notVerified');
    expect(fields['port']?.description).toBe(
      'connections.kinds.portHelp 7000 (connections.sslModes.disable), 7001 (connections.sslModes.verify)',
    );
    // This kind takes no database name, and has no "require" mode.
    expect(fields).not.toHaveProperty('database');
    expect(fields).not.toHaveProperty('path');
    expect(fields['sslMode']?.options?.map((option) => option.value)).toEqual([
      'default',
      'disable',
      'verify',
    ]);
    expect(fields['sslMode']?.options?.[0]?.label).toBe(
      'connections.kinds.sslDefault connections.sslModes.verify',
    );
    expect(fields['sslMode']).not.toHaveProperty('description');
    expect(fields['schema']).not.toHaveProperty('placeholder');
  });

  it('shows each field once, whatever the type', () => {
    for (const type of ['module:sample-db', 'module:removed', ...CONNECTION_TYPES]) {
      const names = shown(type).map((field) => field.name);
      expect(names, type).toEqual([...new Set(names)]);
      expect(names, type).toContain('type');
    }
    const postgresql = shown('postgresql');
    expect(postgresql.find((field) => field.name === 'port')?.description).toBe(
      'connections.kinds.portHelp 5432',
    );
    expect(postgresql.map((field) => field.name)).toContain('database');
  });

  it('keeps the kind when the definition of a connection is edited', () => {
    const stored = { type: 'module', kind: 'sample-db', name: 'sales', host: 'db.example.com', port: 7001 };
    expect(connectionValues(stored)['type']).toBe('module:sample-db');
    expect(toConnectionEditPayload(stored, connectionValues(stored))).toMatchObject({
      type: 'module',
      kind: 'sample-db',
      port: 7001,
    });
  });
});
