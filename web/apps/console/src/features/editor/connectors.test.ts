// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import { describe, expect, it } from 'vitest';
import { validateJsonSchema, type JsonSchema } from '@/test/json-schema';
import { CONNECTOR_NODES } from './connectors';
import { CONNECTORS_PIPELINE, SFTP_FINGERPRINT } from './connectors-pipeline';
import { DagConversionError, toDag, type LowCodeDag } from './dag';
import connecteurs from './fixtures/connecteurs.dag.json';
import lowcodeSchema from './fixtures/lowcode-dag.schema.json';
import type { GraalNode } from './graph-flow';
import { NODE_TYPES, type NodeParams, type NodeTypeId } from './node-types';

const SCHEMA = lowcodeSchema as JsonSchema;

const node = (id: string, nodeType: NodeTypeId, params: NodeParams): GraalNode => ({
  id,
  type: 'graal',
  position: { x: 0, y: 0 },
  data: {
    label: id,
    nodeType,
    kind: NODE_TYPES[nodeType].kind,
    params: { ...NODE_TYPES[nodeType].defaults, ...params },
  },
});
const edge = (source: string, target: string): Edge => ({ id: `${source}-${target}`, source, target });

/** Une source suivie d'une écriture JSON locale : assez pour convertir une boîte de source seule. */
const source = (nodeType: NodeTypeId, params: NodeParams) =>
  toDag(
    'x',
    [node('src', nodeType, params), node('out', 'writeJson', { path: '/out/x' })],
    [edge('src', 'out')],
  );

/** Une lecture locale typée suivie de la boîte de destination ou de transformation étudiée. */
const after = (nodeType: NodeTypeId, params: NodeParams, structure = 'id:int64, nom:str') => {
  const nodes = [node('src', 'readJson', { path: '/in/x', structure }), node('t', nodeType, params)];
  const edges = [edge('src', 't')];
  if (NODE_TYPES[nodeType].kind !== 'sink') {
    nodes.push(node('out', 'writeJson', { path: '/out/x' }));
    edges.push(edge('t', 'out'));
  }
  return toDag('x', nodes, edges);
};

const paramsOf = (dag: LowCodeDag, id: string) => dag.tasks.find((task) => task.id === id)!.params;

/** La raison et le détail d'un refus, `['accepté']` sinon. */
const refusal = (run: () => unknown): string[] => {
  try {
    run();
  } catch (error) {
    if (error instanceof DagConversionError) return [error.nodeId, error.reason, error.detail];
    throw error;
  }
  return ['accepté'];
};

const SQL: NodeParams = {
  dbms: 'postgresql',
  host: 'pg.exemple.internal',
  database: 'conso',
  table: 'mesures',
  user: 'lecteur',
  password: '${secret:pg-conso}',
};
const SFTP: NodeParams = {
  host: 'sftp.exemple.fr',
  user: 'graal',
  password: '${secret:sftp}',
  hostKey: SFTP_FINGERPRINT,
  path: '/depot/x.csv',
};

describe('boîtes de connecteurs (lot L07) — palette et conversion vers le moteur', () => {
  it('chaque connecteur et la tâche expect ont leur boîte, sa traduction et ses champs', () => {
    // 22 avec les huit boîtes des magasins gérés (ADR 0120 : lecture et écriture par moteur).
    expect(CONNECTOR_NODES).toHaveLength(22);
    const t = (key: string) => key;
    for (const id of CONNECTOR_NODES) {
      const fields = NODE_TYPES[id].fields(t);
      expect(fields.map((field) => field.name).sort()).toEqual(Object.keys(NODE_TYPES[id].defaults).sort());
    }
  });

  /**
   * `fixtures/connecteurs.dag.json` est rejouée contre le VRAI moteur par
   * `scripts/lowcode-dag-check.py` (voir `dag.test.ts`). Si `toDag` change : régénérer la fixture
   * (le `JSON.stringify(dag, null, 2)` de ce DAG), puis rejouer le script.
   */
  it('le pipeline des connecteurs est exactement la fixture rejouée contre le moteur', () => {
    expect(toDag('connecteurs', CONNECTORS_PIPELINE.nodes, CONNECTORS_PIPELINE.edges)).toEqual(connecteurs);
  });

  it('la fixture respecte le schéma pydantic du moteur (instantané JSON Schema)', () => {
    expect(validateJsonSchema(connecteurs, SCHEMA).join('\n')).toBe('');
  });

  it('la fixture passe par chaque forme nouvelle du moteur', () => {
    const dag = connecteurs as LowCodeDag;
    const shapes = new Set(
      dag.tasks.map((task) => {
        const params = task.params as {
          type?: string;
          connector?: { type?: string };
          object?: { type?: string };
        };
        return task.type === 'expect'
          ? 'expect'
          : `${task.type}:${params.type}:${params.connector?.type ?? ''}:${params.object?.type ?? ''}`;
      }),
    );
    for (const shape of [
      'read:sql:sql:jdbc',
      'write:sql:sql:jdbc',
      'read:file:sftp:csv',
      'read:file:sftp:sas7bdat',
      'write:file:sftp:json',
      'write:file:sftp:csv',
      'read:file:hdfs:json',
      'write:file:hdfs:parquet',
      'read:http:http:',
      'read:file:s3:sas7bdat',
      'read:file:local:json',
      'write:file:s3:json',
      'write:file:local:json',
      'read:iceberg:iceberg:',
      'write:iceberg:iceberg:iceberg',
      'read:cdc:postgresql_cdc:',
      'expect',
    ])
      expect(shapes).toContain(shape);
    // Les sept contrôles du moteur.
    const checks = dag.tasks
      .filter((task) => task.type === 'expect')
      .flatMap((task) => (task.params['checks'] as { check: string }[]).map((check) => check.check));
    expect(new Set(checks)).toEqual(
      new Set(['not_null', 'unique', 'between', 'regex', 'row_count', 'freshness', 'in_set']),
    );
  });

  it('aucun secret en clair : chaque champ secret est une référence ${secret:<id>}', () => {
    const secrets: string[] = [];
    const walk = (value: unknown, key = '') => {
      if (Array.isArray(value)) value.forEach((item) => walk(item));
      else if (typeof value === 'object' && value !== null)
        Object.entries(value).forEach(([name, item]) => walk(item, name));
      else if (['password', 'private_key', 'token'].includes(key)) secrets.push(String(value));
    };
    walk(connecteurs);
    expect(secrets.length).toBeGreaterThanOrEqual(8);
    expect(secrets.every((value) => /^\$\{secret:[a-z0-9][a-z0-9-]{0,63}\}$/u.test(value))).toBe(true);
  });
});

describe('lecture et écriture SQL — cinq SGBD', () => {
  it.each(['postgresql', 'mysql', 'mariadb', 'sqlserver', 'oracle'])(
    '%s : url <sgbd>://<hôte>, port et schéma facultatifs, ssl_mode omis par défaut',
    (dbms) => {
      const object = paramsOf(source('readSql', { ...SQL, dbms }), 'src')['object'];
      expect(object).toEqual({
        type: 'jdbc',
        url: `${dbms}://pg.exemple.internal`,
        db: 'conso',
        table: 'mesures',
        user: 'lecteur',
        password: '${secret:pg-conso}',
      });
    },
  );

  it('port en chaîne (forme du moteur), schéma et TLS quand ils sont donnés ; écriture : mode', () => {
    const dag = after('writeTable', {
      ...SQL,
      port: '6432',
      schema: 'curated',
      sslMode: 'verify',
      mode: 'append',
    });
    expect(paramsOf(dag, 't')).toEqual({
      type: 'sql',
      connector: { type: 'sql' },
      object: {
        type: 'jdbc',
        url: 'postgresql://pg.exemple.internal',
        port: '6432',
        db: 'conso',
        schema_db: 'curated',
        table: 'mesures',
        user: 'lecteur',
        password: '${secret:pg-conso}',
        ssl_mode: 'verify',
        mode: 'append',
      },
    });
    expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
  });

  it('un mot de passe en clair est refusé en nommant le CHAMP, jamais la valeur', () => {
    const [nodeId, reason, detail] = refusal(() => source('readSql', { ...SQL, password: 'hunter2' }));
    expect([nodeId, reason, detail]).toEqual(['src', 'badSecret', 'password']);
    try {
      source('readSql', { ...SQL, password: 'hunter2' });
    } catch (error) {
      expect(String((error as Error).message)).not.toContain('hunter2');
    }
  });

  it('refuse un hôte, un port, une base, une table hors des formes fermées du moteur', () => {
    expect(refusal(() => source('readSql', { ...SQL, host: 'pg/../x' }))).toEqual([
      'src',
      'badHost',
      'pg/../x',
    ]);
    expect(refusal(() => source('readSql', { ...SQL, port: '70000' }))).toEqual(['src', 'badPort', '70000']);
    expect(refusal(() => source('readSql', { ...SQL, database: 'a;b' }))).toEqual([
      'src',
      'badIdentifier',
      'a;b',
    ]);
    expect(refusal(() => source('readSql', { ...SQL, table: 'x; drop' }))).toEqual([
      'src',
      'badIdentifier',
      'x; drop',
    ]);
    expect(refusal(() => source('readSql', { ...SQL, table: '' }))).toEqual(['src', 'missingParam', 'table']);
  });
});

describe('SFTP et HDFS', () => {
  it('SFTP : empreinte obligatoire, exactement un de mot de passe et clé privée', () => {
    expect(refusal(() => source('readSftp', { ...SFTP, hostKey: '' }))).toEqual([
      'src',
      'missingParam',
      'hostKey',
    ]);
    expect(refusal(() => source('readSftp', { ...SFTP, hostKey: 'SHA256:court' }))).toEqual([
      'src',
      'badHostKey',
      '',
    ]);
    expect(refusal(() => source('readSftp', { ...SFTP, password: '' }))).toEqual([
      'src',
      'missingParam',
      'password',
    ]);
    expect(refusal(() => source('readSftp', { ...SFTP, privateKey: '${secret:cle}' }))).toEqual([
      'src',
      'badSecret',
      'privateKey',
    ]);
    expect(refusal(() => source('readSftp', { ...SFTP, password: '', privateKey: 'BEGIN' }))).toEqual([
      'src',
      'badSecret',
      'privateKey',
    ]);
  });

  it('un chemin distant ne porte ni « .. », ni schéma, ni « ? »', () => {
    for (const path of ['/depot/../etc/passwd', 'sftp://ailleurs/x', '/x?y', '/x#y'])
      expect(refusal(() => source('readSftp', { ...SFTP, path }))[1]).toBe('badPath');
  });

  it('formats lus et écrits : JSON (lines), SAS (encodage), Parquet, CSV avec en-tête', () => {
    expect(
      paramsOf(source('readSftp', { ...SFTP, format: 'sas7bdat', encoding: 'cp1252' }), 'src')['object'],
    ).toEqual({
      type: 'sas7bdat',
      path: '/depot/x.csv',
      encoding: 'cp1252',
    });
    expect(
      paramsOf(
        after('writeHdfs', { namenode: 'nn.exemple', path: '/out', format: 'json', lines: 'false' }),
        't',
      ),
    ).toEqual({
      type: 'file',
      connector: { type: 'hdfs', options: { namenode: 'nn.exemple', http_port: 9870, rpc_port: 8020 } },
      object: { type: 'json', path: '/out', lines: false },
    });
    // Kerberos (ADR 0105, lot H1) : le run porte le ticket, le nom d'utilisateur n'est pas envoyé.
    expect(
      paramsOf(
        after('writeHdfs', {
          namenode: 'nn.exemple',
          path: '/out',
          format: 'parquet',
          kerberos: 'true',
          user: 'ignore',
          servicePrincipal: 'nn/_HOST@EXEMPLE.FR',
        }),
        't',
      )['connector'],
    ).toEqual({
      type: 'hdfs',
      options: {
        namenode: 'nn.exemple',
        http_port: 9870,
        rpc_port: 8020,
        kerberos: true,
        service_principal: 'nn/_HOST@EXEMPLE.FR',
      },
    });
    expect(
      refusal(() =>
        after('writeHdfs', { namenode: 'nn', path: '/o', kerberos: 'true', servicePrincipal: 'nn\n@X' }),
      ),
    ).toEqual(['t', 'badSetting', 'servicePrincipal']);
    // `sas7bdat` se lit seulement.
    expect(refusal(() => after('writeSftp', { ...SFTP, format: 'sas7bdat' }))).toEqual([
      't',
      'badSetting',
      'format',
    ]);
  });
});

describe('API REST', () => {
  const HTTP: NodeParams = { baseUrl: 'https://api.exemple.fr', path: '/v1/mesures' };

  it('forme minimale : pas d’authentification, pas de pagination, 100 pages au plus', () => {
    expect(paramsOf(source('readHttp', HTTP), 'src')).toEqual({
      type: 'http',
      connector: { type: 'http', options: { base_url: 'https://api.exemple.fr', auth: { type: 'none' } } },
      object: { path: '/v1/mesures', pagination: { type: 'none' }, max_pages: 100 },
    });
  });

  it.each([
    [
      'page',
      { pageParam: 'p', pageStart: '0', sizeParam: 'n', pageSize: '50' },
      { type: 'page', param: 'p', start: 0, size_param: 'n', size: 50 },
    ],
    [
      'cursor',
      { pageParam: 'apres', cursorPath: 'meta.suivant' },
      { type: 'cursor', param: 'apres', cursor_path: 'meta.suivant' },
    ],
    ['link', {}, { type: 'link' }],
  ])('pagination %s', (pagination, extra, expected) => {
    const dag = source('readHttp', { ...HTTP, pagination, ...extra });
    expect((paramsOf(dag, 'src')['object'] as Record<string, unknown>)['pagination']).toEqual(expected);
    expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
  });

  it.each([
    [
      'basic',
      { user: 'api', password: '${secret:api-pass}' },
      { type: 'basic', username: 'api', password: '${secret:api-pass}' },
    ],
    [
      'header',
      { header: 'X-Api-Key', token: '${secret:api-cle}' },
      { type: 'header', header: 'X-Api-Key', token: '${secret:api-cle}' },
    ],
  ])('authentification %s, secret par référence', (auth, extra, expected) => {
    const dag = source('readHttp', { ...HTTP, auth, ...extra });
    const options = (paramsOf(dag, 'src')['connector'] as { options: Record<string, unknown> }).options;
    expect(options['auth']).toEqual(expected);
    expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
  });

  it('refuse une base_url avec chemin, un chemin « .. », un en-tête de transport, un jeton en clair', () => {
    expect(refusal(() => source('readHttp', { ...HTTP, baseUrl: 'https://api.exemple.fr/v1' }))[1]).toBe(
      'badUrl',
    );
    expect(refusal(() => source('readHttp', { ...HTTP, baseUrl: 'https://u:p@api.exemple.fr' }))[1]).toBe(
      'badUrl',
    );
    expect(refusal(() => source('readHttp', { ...HTTP, path: '/v1/../admin' }))[1]).toBe('badPath');
    expect(
      refusal(() => source('readHttp', { ...HTTP, auth: 'header', header: 'Host', token: '${secret:x}' }))[1],
    ).toBe('badSetting');
    expect(refusal(() => source('readHttp', { ...HTTP, auth: 'bearer', token: 'eyJhbGciOi' }))).toEqual([
      'src',
      'badSecret',
      'token',
    ]);
    expect(refusal(() => source('readHttp', { ...HTTP, query: 'a=1&a=2' }))[1]).toBe('badQuery');
  });
});

describe('Iceberg, CDC, contrôles qualité', () => {
  it('Iceberg : `merge` exige des clés connues du schéma ; ailleurs, aucune clé n’est émise', () => {
    expect(refusal(() => after('writeIceberg', { table: 't', mode: 'merge', keys: '' }))).toEqual([
      't',
      'missingParam',
      'keys',
    ]);
    expect(refusal(() => after('writeIceberg', { table: 't', mode: 'merge', keys: 'absente' }))).toEqual([
      't',
      'unknownColumn',
      'absente',
    ]);
    expect(
      paramsOf(after('writeIceberg', { table: 't', mode: 'append', keys: 'id' }), 't')['object'],
    ).toEqual({
      type: 'iceberg',
      mode: 'append',
    });
    expect(refusal(() => after('writeIceberg', { table: 'a-b' }))).toEqual(['t', 'badIdentifier', 'a-b']);
  });

  it('CDC : le schéma propagé porte les colonnes du changement (_op, _lsn, _commit_ts, _table)', () => {
    const nodes = [
      node('cdc', 'readCdc', {
        host: 'pg.exemple.internal',
        database: 'conso',
        user: 'repl',
        password: '${secret:repl}',
        table: 'public.clients',
        structure: 'id:int64',
      }),
      node('q', 'expect', { checks: "in_set(_op, 'c', 'u', 'd')\nnot_null(_lsn)" }),
      node('w', 'writeIceberg', { table: 'clients', mode: 'merge', keys: 'id' }),
    ];
    const dag = toDag('x', nodes, [edge('cdc', 'q'), edge('q', 'w')]);
    expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
    expect(
      refusal(() =>
        toDag(
          'x',
          [
            {
              ...nodes[0]!,
              data: { ...nodes[0]!.data, params: { ...nodes[0]!.data.params, table: 'a.b.c' } },
            },
          ],
          [],
        ),
      ),
    ).toEqual(['cdc', 'badIdentifier', 'a.b.c']);
  });

  it('expect : passe-plat, colonnes citées vérifiées quand le schéma est connu', () => {
    const dag = after('expect', { checks: 'not_null(id)\nunique(id, nom)' });
    expect(paramsOf(dag, 't')).toEqual({
      checks: [
        { check: 'not_null', column: 'id' },
        { check: 'unique', columns: ['id', 'nom'] },
      ],
    });
    expect(refusal(() => after('expect', { checks: 'not_null(absente)' }))).toEqual([
      't',
      'unknownColumn',
      'absente',
    ]);
    expect(refusal(() => after('expect', { checks: '' }))).toEqual(['t', 'missingParam', 'checks']);
  });
});
