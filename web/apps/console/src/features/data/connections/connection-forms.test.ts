// SPDX-License-Identifier: Apache-2.0
import { toJsonPatch } from '@graal/api';
import type { TFunction } from 'i18next';
import { describe, expect, it } from 'vitest';
import { connectionDestination, defaultPort } from './connection-api';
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
    { id: 'sec_pg', name: 'PG_PASSWORD', host: 'pg.exemple.internal:5432' },
    { id: 'sec_sftp', name: 'SFTP_PASSWORD', host: 'sftp.exemple.fr:22' },
  ],
};
const issues = (values: Record<string, unknown>, mode: 'create' | 'edit' = 'create') => {
  const result = connectionSchema(t, CATALOGS, mode).safeParse(values);
  return result.success
    ? {}
    : Object.fromEntries(result.error.issues.map((issue) => [issue.path.join('.'), issue.message]));
};

describe('connexions — destination et ports (DataConnection#destination)', () => {
  it('hôte:port en minuscules, port par défaut du type', () => {
    expect(defaultPort('postgresql')).toBe(5432);
    expect(defaultPort('mariadb')).toBe(3306);
    expect(defaultPort('sqlserver')).toBe(1433);
    expect(defaultPort('oracle')).toBe(1521);
    expect(defaultPort('sftp')).toBe(22);
    expect(defaultPort('hdfs')).toBe(9870);
    expect(connectionDestination({ type: 'postgresql', host: ' PG.Exemple.Internal ' })).toBe(
      'pg.exemple.internal:5432',
    );
    expect(connectionDestination({ type: 'mysql', host: 'db', port: 3307 })).toBe('db:3307');
  });

  it('une API : l’hôte de l’URL de base, 443 ou 80 par défaut ; S3 et une connexion incomplète : aucune', () => {
    expect(connectionDestination({ type: 'http', base_url: 'https://API.exemple.fr' })).toBe(
      'api.exemple.fr:443',
    );
    expect(connectionDestination({ type: 'http', base_url: 'http://api.exemple.fr' })).toBe(
      'api.exemple.fr:80',
    );
    expect(connectionDestination({ type: 'http', base_url: 'https://api.exemple.fr:8443' })).toBe(
      'api.exemple.fr:8443',
    );
    expect(connectionDestination({ type: 'http', base_url: 'pas une url' })).toBeUndefined();
    expect(connectionDestination({ type: 's3', host: 'ignore' })).toBeUndefined();
    expect(connectionDestination({ type: 'sftp' })).toBeUndefined();
  });
});

describe('connexions — formulaire de création', () => {
  it('ne propose que les secrets du projet, jamais un secret de bucket', () => {
    const choices = secretChoices(
      [
        { id: 'a', name: 'A', labels: { 'graal.systems/project': 'prj', 'lowcode-host': 'h:1' } },
        { id: 'b', name: 'B', labels: { 'graal.systems/project': 'autre' } },
        { id: 'c', name: 'C', labels: { 'graal.systems/project': 'prj', bucket: 'bkt' } },
        { id: 'd', name: 'D' },
      ],
      'prj',
    );
    expect(choices).toEqual([{ id: 'a', name: 'A', host: 'h:1', keytab: false }]);
  });

  it('PostgreSQL : seuls les champs du type partent, jamais une chaîne vide, jamais une valeur secrète', () => {
    const payload = toConnectionPayload(
      {
        ...connectionDefaults('postgresql'),
        name: ' pg-conso ',
        host: 'pg.exemple.internal',
        database: 'conso',
        username: 'lecteur',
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
        host: 'pg.exemple.internal',
        username: 'lecteur',
        database: 'conso',
        ssl_mode: 'require',
        secret_id: 'sec_pg',
      },
    });
  });

  it('« défaut du pilote » n’envoie pas de ssl_mode ; une API sans authentification n’a pas de secret', () => {
    const pg = toConnectionPayload({ ...connectionDefaults('postgresql'), name: 'pg', host: 'h' }, 'prj');
    expect(pg.connection).not.toHaveProperty('ssl_mode');
    const http = toConnectionPayload(
      {
        ...connectionDefaults('http'),
        name: 'api',
        baseUrl: 'https://api.exemple.fr',
        path: '/v1',
        secretId: 'sec_pg',
      },
      'prj',
    );
    expect(http.connection).toEqual({
      name: 'api',
      type: 'http',
      base_url: 'https://api.exemple.fr',
      auth_type: 'none',
      path: '/v1',
    });
  });

  it('créer le secret ici : il part avec les labels du projet et de la destination', () => {
    const payload = toConnectionPayload(
      {
        ...connectionDefaults('sftp'),
        name: 'sftp-meteo',
        host: 'SFTP.exemple.fr',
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
      data: ' mot de passe ',
      description: 'sftp-meteo',
      labels: { 'graal.systems/project': 'prj_conso', 'lowcode-host': 'sftp.exemple.fr:22' },
    });
  });

  it('S3 : le bucket, pas d’hôte ni de secret', () => {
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

  it('valide par type : hôte requis, URL sans chemin, bucket connu, en-tête nommé', () => {
    expect(issues({ ...connectionDefaults('postgresql'), name: 'pg', secretMode: 'none' })).toMatchObject({
      host: 'required',
    });
    expect(
      issues({ ...connectionDefaults('http'), name: 'api', baseUrl: 'https://api.exemple.fr/v1' }),
    ).toMatchObject({
      baseUrl: 'connections.errors.baseUrl',
    });
    expect(
      issues({
        ...connectionDefaults('http'),
        name: 'api',
        baseUrl: 'https://api.exemple.fr',
        authType: 'header',
        secretMode: 'none',
      }),
    ).toMatchObject({ authHeader: 'required' });
    expect(issues({ ...connectionDefaults('s3'), name: 's3', bucket: 'inconnu' })).toMatchObject({
      bucket: 'required',
    });
    expect(
      issues({ ...connectionDefaults('postgresql'), name: 'PG CONSO', host: 'h', secretMode: 'none' }),
    ).toMatchObject({
      name: 'connections.errors.name',
    });
  });

  it('un secret choisi doit être lié à LA destination de la connexion (CONNECTION_SECRET)', () => {
    const values = {
      ...connectionDefaults('postgresql'),
      name: 'pg',
      host: 'pg.exemple.internal',
      secretMode: 'existing',
      secretId: 'sec_sftp',
    };
    expect(issues(values)).toMatchObject({ secretId: 'connections.errors.secretHost' });
    expect(issues({ ...values, secretId: 'sec_pg' })).toEqual({});
    expect(issues({ ...values, secretId: 'sec_pg', port: 5433 })).toMatchObject({
      secretId: 'connections.errors.secretHost',
    });
    expect(formDestination({ ...values, port: 5433 })).toBe('pg.exemple.internal:5433');
  });

  it('un secret créé ici exige un nom valide, une valeur et une destination', () => {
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

  it('les champs suivent le type ; la définition ne montre ni le type ni la création d’un secret', () => {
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

describe('connexions — hdfs kerbérisé, ancien mode (ADR 0105, lot H1 ; déprécié par ADR 0114 K2)', () => {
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

  it('par défaut : le sélecteur d’identité, l’ancien mode replié ; sans identité, ni secret ni KDC', () => {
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
    // « Ancien mode » déplié : les champs dépréciés, plus le sélecteur.
    const legacy = visible({ ...connectionDefaults('hdfs'), kerberosLegacy: true });
    expect(legacy).toContain('kerberosPrincipal');
    expect(legacy).not.toContain('kerberosIdentity');
  });

  it('avec principal : KDC exigés, keytab en secret, listes découpées, pas d’utilisateur', () => {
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
    // Une keytab ne sert qu'à Kerberos, et Kerberos n'accepte qu'une keytab (label graal.systems/kerberos-keytab).
    expect(failures({ ...kerberized, secretId: 'sec_mdp' })).toMatchObject({
      secretId: 'connections.errors.notKeytab',
    });
    const created = toConnectionPayload(
      { ...kerberized, secretMode: 'new', secretName: 'LAC_KEYTAB', secretValue: 'BQIAAA==' },
      'prj',
    );
    expect(created.secret?.labels).toEqual({
      'graal.systems/project': 'prj',
      'lowcode-host': 'nn.lac.internal:9870',
      'graal.systems/kerberos-keytab': 'true',
    });
    expect(failures({ ...kerberized, kerberosPrincipal: 'sans-realm' })).toMatchObject({
      kerberosPrincipal: 'connections.errors.principal',
    });
    expect(failures({ ...kerberized, kerberosKdcs: 'a,b,c,d,e,f' })).toMatchObject({
      kerberosKdcs: 'connections.errors.hosts',
    });
    expect(failures({ ...kerberized, datanodes: 'dn1;rm -rf' })).toMatchObject({
      datanodes: 'connections.errors.hosts',
    });
  });

  it('relue puis réécrite : aucune opération ; retirer Kerberos retire ses champs', () => {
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
    // Relue, une connexion de l'ancien mode s'ouvre dépliée (`kerberosLegacy`).
    expect(connectionValues(read)).toMatchObject({ kerberosLegacy: true, kerberosIdentity: 'none' });
    const simple = toConnectionEditPayload(read, { ...connectionValues(read), kerberosPrincipal: '' });
    expect(simple).not.toHaveProperty('kerberos_principal');
    expect(simple).not.toHaveProperty('kerberos_kdcs');
    expect(simple).not.toHaveProperty('secret_id');
  });
});

describe('connexions — métastore Hive (ADR 0106, lot H2a)', () => {
  it('ni utilisateur ni chemin ; Kerberos comme hdfs, sans datanodes ni port RPC', () => {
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

describe('connexions — définition en JSON Patch', () => {
  const original = {
    id: 'cnx_pg',
    name: 'pg',
    type: 'postgresql',
    project_id: 'prj',
    host: 'pg.exemple.internal',
    port: 5432,
    database: 'conso',
    secret_id: 'sec_pg',
    ssl_mode: 'require' as const,
    owner: 'usr',
  };

  it('sans modification, aucune opération', () => {
    expect(toJsonPatch(original, toConnectionEditPayload(original, connectionValues(original)))).toEqual([]);
  });

  it('un champ changé est remplacé, un champ vidé retiré, les champs serveur gardés', () => {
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

  it('hive_version : relue telle quelle, retirée quand on revient au défaut', () => {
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

describe('connexions — chemins de l’explorateur', () => {
  it('un dossier se liste, un objet se prévisualise', () => {
    expect(isFolder('')).toBe(true);
    expect(isFolder('normales/')).toBe(true);
    expect(isFolder('normales/a.csv')).toBe(false);
  });

  it('enfant d’un dossier : chemin complet, barre finale pour un dossier', () => {
    expect(childObject('', { name: 'normales/', kind: 'directory' })).toBe('normales/');
    expect(childObject('', { name: 'normales', kind: 'directory' })).toBe('normales/');
    expect(childObject('normales/', { name: 'a.csv', kind: 'file' })).toBe('normales/a.csv');
    expect(childObject('', { name: 'public.regions', kind: 'table' })).toBe('public.regions');
  });

  it('fil : chaque dossier parent, puis l’objet', () => {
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

describe('connexions — identité Kerberos (ADR 0114, lot K2)', () => {
  const catalogs: ConnectionCatalogs = {
    ...CATALOGS,
    identities: [{ value: 'kid_svc', label: 'svc-graal — svc-graal@AD.EXEMPLE.FR' }],
  };
  const failures = (values: Record<string, unknown>) => {
    const result = connectionSchema(t, catalogs, 'create').safeParse(values);
    return result.success
      ? {}
      : Object.fromEntries(result.error.issues.map((i) => [i.path.join('.'), i.message]));
  };
  const hdfs = { ...connectionDefaults('hdfs'), name: 'hdfs-ad', host: 'nn.ad.exemple.fr' };

  it('une identité choisie : `kerberos_identity_id`, ni secret, ni principal, ni utilisateur', () => {
    const values = {
      ...hdfs,
      username: 'ignore',
      kerberosIdentity: 'kid_svc',
      kerberosServicePrincipal: 'nn/_HOST@AD.EXEMPLE.FR',
    };
    expect(failures(values)).toEqual({});
    expect(toConnectionPayload(values, 'prj')).toEqual({
      connection: {
        name: 'hdfs-ad',
        type: 'hdfs',
        host: 'nn.ad.exemple.fr',
        kerberos_identity_id: 'kid_svc',
        kerberos_service_principal: 'nn/_HOST@AD.EXEMPLE.FR',
      },
    });
    const visible = connectionFields(t, catalogs, 'create')
      .filter((field) => field.visibleWhen?.(values) ?? true)
      .map((field) => field.name);
    expect(visible).toEqual(expect.arrayContaining(['kerberosIdentity', 'kerberosServicePrincipal']));
    for (const hidden of ['username', 'secretMode', 'kerberosPrincipal', 'kerberosKdcs'])
      expect(visible).not.toContain(hidden);
  });

  it('une identité inconnue du projet est refusée avant l’envoi', () => {
    expect(failures({ ...hdfs, kerberosIdentity: 'kid_autre' })).toMatchObject({
      kerberosIdentity: 'required',
    });
  });

  it('Kafka : déclarable avec Kerberos seulement (identité ou ancien mode), sans chemin ni utilisateur', () => {
    const kafka = { ...connectionDefaults('kafka'), name: 'kafka-ad', host: 'broker.ad.exemple.fr' };
    expect(failures(kafka)).toMatchObject({ kerberosIdentity: 'kerberosK2.connection.identityKafkaHelp' });
    expect(failures({ ...kafka, kerberosIdentity: 'kid_svc' })).toEqual({});
    expect(
      toConnectionPayload({ ...kafka, kerberosIdentity: 'kid_svc', path: '/x' }, 'prj').connection,
    ).toEqual({
      name: 'kafka-ad',
      type: 'kafka',
      host: 'broker.ad.exemple.fr',
      kerberos_identity_id: 'kid_svc',
    });
    expect(failures({ ...kafka, kerberosLegacy: true })).toMatchObject({ kerberosPrincipal: 'required' });
  });

  it('passer de l’ancien mode à une identité retire principal, KDC et keytab en JSON Patch', () => {
    const read = {
      id: 'cnx_hive',
      name: 'hive-ad',
      type: 'hive-metastore',
      host: 'hms.ad.exemple.fr',
      secret_id: 'krb-hive-keytab',
      kerberos_principal: 'svc-hive@AD.EXEMPLE.FR',
      kerberos_kdcs: ['dc1.ad.exemple.fr'],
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

  it('une connexion du KDC géré (ancien mode) garde `kerberos_managed` à la relecture', () => {
    const read = { id: 'cnx', name: 'hdfs-kdc', type: 'hdfs', host: 'nn', kerberos_managed: true };
    expect(connectionValues(read)).toMatchObject({ kerberosLegacy: true, kerberosManaged: true });
    expect(toJsonPatch(read, toConnectionEditPayload(read, connectionValues(read)))).toEqual([]);
  });
});
