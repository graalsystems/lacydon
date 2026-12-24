// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import { describe, expect, it } from 'vitest';
import { validateJsonSchema, type JsonSchema } from '@/test/json-schema';
import { CONNECTOR_NODES } from './connectors';
import { CONNECTORS_PIPELINE, SFTP_FINGERPRINT } from './connectors-pipeline';
import { DagConversionError, toDag, type LowCodeDag } from './dag';
import connectors from './fixtures/connectors.dag.json';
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

/** A source followed by a local JSON write: enough to convert a source box alone. */
const source = (nodeType: NodeTypeId, params: NodeParams) =>
  toDag(
    'x',
    [node('src', nodeType, params), node('out', 'writeJson', { path: '/out/x' })],
    [edge('src', 'out')],
  );

/** A typed local read followed by the destination or transformation box under study. */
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

/** The reason and detail of a refusal, `['accepté']` otherwise. */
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
  host: 'pg.example.internal',
  database: 'conso',
  table: 'measurements',
  user: 'reader',
  password: '${secret:pg-conso}',
};
const SFTP: NodeParams = {
  host: 'sftp.example.com',
  user: 'graal',
  password: '${secret:sftp}',
  hostKey: SFTP_FINGERPRINT,
  path: '/depot/x.csv',
};

describe('connector blocks (lot L07) — palette and conversion to the engine', () => {
  it('each connector and the expect task have their block, its translation and its fields', () => {
    // 22 with the eight managed store boxes (ADR 0120: read and write per engine).
    expect(CONNECTOR_NODES).toHaveLength(22);
    const t = (key: string) => key;
    for (const id of CONNECTOR_NODES) {
      const fields = NODE_TYPES[id].fields(t);
      expect(fields.map((field) => field.name).sort()).toEqual(Object.keys(NODE_TYPES[id].defaults).sort());
    }
  });

  /**
   * `fixtures/connectors.dag.json` is replayed against the REAL engine by
   * `scripts/lowcode-dag-check.py` (see `dag.test.ts`). If `toDag` changes: regenerate the fixture
   * (the `JSON.stringify(dag, null, 2)` of this DAG), then rerun the script.
   */
  it('the connector pipeline is exactly the fixture replayed against the engine', () => {
    expect(toDag('connectors', CONNECTORS_PIPELINE.nodes, CONNECTORS_PIPELINE.edges)).toEqual(connectors);
  });

  it('the fixture respects the engine’s pydantic schema (JSON Schema snapshot)', () => {
    expect(validateJsonSchema(connectors, SCHEMA).join('\n')).toBe('');
  });

  it('the fixture goes through each new form of the engine', () => {
    const dag = connectors as LowCodeDag;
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
    // The engine's seven checks.
    const checks = dag.tasks
      .filter((task) => task.type === 'expect')
      .flatMap((task) => (task.params['checks'] as { check: string }[]).map((check) => check.check));
    expect(new Set(checks)).toEqual(
      new Set(['not_null', 'unique', 'between', 'regex', 'row_count', 'freshness', 'in_set']),
    );
  });

  it('no clear-text secret: each secret field is a ${secret:<id>} reference', () => {
    const secrets: string[] = [];
    const walk = (value: unknown, key = '') => {
      if (Array.isArray(value)) value.forEach((item) => walk(item));
      else if (typeof value === 'object' && value !== null)
        Object.entries(value).forEach(([name, item]) => walk(item, name));
      else if (['password', 'private_key', 'token'].includes(key)) secrets.push(String(value));
    };
    walk(connectors);
    expect(secrets.length).toBeGreaterThanOrEqual(8);
    expect(secrets.every((value) => /^\$\{secret:[a-z0-9][a-z0-9-]{0,63}\}$/u.test(value))).toBe(true);
  });
});

describe('SQL read and write — five DBMS', () => {
  it.each(['postgresql', 'mysql', 'mariadb', 'sqlserver', 'oracle'])(
    '%s: url <dbms>://<host>, optional port and schema, ssl_mode omitted by default',
    (dbms) => {
      const object = paramsOf(source('readSql', { ...SQL, dbms }), 'src')['object'];
      expect(object).toEqual({
        type: 'jdbc',
        url: `${dbms}://pg.example.internal`,
        db: 'conso',
        table: 'measurements',
        user: 'reader',
        password: '${secret:pg-conso}',
      });
    },
  );

  it('port as a string (engine shape), schema and TLS when given; write: mode', () => {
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
        url: 'postgresql://pg.example.internal',
        port: '6432',
        db: 'conso',
        schema_db: 'curated',
        table: 'measurements',
        user: 'reader',
        password: '${secret:pg-conso}',
        ssl_mode: 'verify',
        mode: 'append',
      },
    });
    expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
  });

  it('a clear-text password is refused naming the FIELD, never the value', () => {
    const [nodeId, reason, detail] = refusal(() => source('readSql', { ...SQL, password: 'hunter2' }));
    expect([nodeId, reason, detail]).toEqual(['src', 'badSecret', 'password']);
    try {
      source('readSql', { ...SQL, password: 'hunter2' });
    } catch (error) {
      expect(String((error as Error).message)).not.toContain('hunter2');
    }
  });

  it('refuses a host, port, database, table outside the engine’s closed forms', () => {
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

describe('SFTP and HDFS', () => {
  it('SFTP: mandatory fingerprint, exactly one of password and private key', () => {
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
    expect(refusal(() => source('readSftp', { ...SFTP, privateKey: '${secret:key}' }))).toEqual([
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

  it('a remote path carries no “..”, scheme or “?”', () => {
    for (const path of ['/depot/../etc/passwd', 'sftp://elsewhere/x', '/x?y', '/x#y'])
      expect(refusal(() => source('readSftp', { ...SFTP, path }))[1]).toBe('badPath');
  });

  it('formats read and written: JSON (lines), SAS (encoding), Parquet, CSV with header', () => {
    expect(
      paramsOf(source('readSftp', { ...SFTP, format: 'sas7bdat', encoding: 'cp1252' }), 'src')['object'],
    ).toEqual({
      type: 'sas7bdat',
      path: '/depot/x.csv',
      encoding: 'cp1252',
    });
    expect(
      paramsOf(
        after('writeHdfs', { namenode: 'nn.example', path: '/out', format: 'json', lines: 'false' }),
        't',
      ),
    ).toEqual({
      type: 'file',
      connector: { type: 'hdfs', options: { namenode: 'nn.example', http_port: 9870, rpc_port: 8020 } },
      object: { type: 'json', path: '/out', lines: false },
    });
    // Kerberos (ADR 0105, lot H1): the run carries the ticket, the user name is not sent.
    expect(
      paramsOf(
        after('writeHdfs', {
          namenode: 'nn.example',
          path: '/out',
          format: 'parquet',
          kerberos: 'true',
          user: 'ignore',
          servicePrincipal: 'nn/_HOST@EXAMPLE.COM',
        }),
        't',
      )['connector'],
    ).toEqual({
      type: 'hdfs',
      options: {
        namenode: 'nn.example',
        http_port: 9870,
        rpc_port: 8020,
        kerberos: true,
        service_principal: 'nn/_HOST@EXAMPLE.COM',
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
  const HTTP: NodeParams = { baseUrl: 'https://api.example.com', path: '/v1/measurements' };

  it('minimal form: no authentication, no pagination, 100 pages at most', () => {
    expect(paramsOf(source('readHttp', HTTP), 'src')).toEqual({
      type: 'http',
      connector: { type: 'http', options: { base_url: 'https://api.example.com', auth: { type: 'none' } } },
      object: { path: '/v1/measurements', pagination: { type: 'none' }, max_pages: 100 },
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
      { pageParam: 'after', cursorPath: 'meta.next' },
      { type: 'cursor', param: 'after', cursor_path: 'meta.next' },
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
      { header: 'X-Api-Key', token: '${secret:api-key}' },
      { type: 'header', header: 'X-Api-Key', token: '${secret:api-key}' },
    ],
  ])('%s authentication, secret by reference', (auth, extra, expected) => {
    const dag = source('readHttp', { ...HTTP, auth, ...extra });
    const options = (paramsOf(dag, 'src')['connector'] as { options: Record<string, unknown> }).options;
    expect(options['auth']).toEqual(expected);
    expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
  });

  it('refuses a base_url with a path, a “..” path, a transport header, a clear-text token', () => {
    expect(refusal(() => source('readHttp', { ...HTTP, baseUrl: 'https://api.example.com/v1' }))[1]).toBe(
      'badUrl',
    );
    expect(refusal(() => source('readHttp', { ...HTTP, baseUrl: 'https://u:p@api.example.com' }))[1]).toBe(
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

describe('Iceberg, CDC, quality checks', () => {
  it('Iceberg: `merge` requires keys known to the schema; elsewhere, no key is emitted', () => {
    expect(refusal(() => after('writeIceberg', { table: 't', mode: 'merge', keys: '' }))).toEqual([
      't',
      'missingParam',
      'keys',
    ]);
    expect(refusal(() => after('writeIceberg', { table: 't', mode: 'merge', keys: 'absent' }))).toEqual([
      't',
      'unknownColumn',
      'absent',
    ]);
    expect(
      paramsOf(after('writeIceberg', { table: 't', mode: 'append', keys: 'id' }), 't')['object'],
    ).toEqual({
      type: 'iceberg',
      mode: 'append',
    });
    expect(refusal(() => after('writeIceberg', { table: 'a-b' }))).toEqual(['t', 'badIdentifier', 'a-b']);
  });

  it('CDC: the propagated schema carries the change columns (_op, _lsn, _commit_ts, _table)', () => {
    const nodes = [
      node('cdc', 'readCdc', {
        host: 'pg.example.internal',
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

  it('expect: pass-through, quoted columns checked when the schema is known', () => {
    const dag = after('expect', { checks: 'not_null(id)\nunique(id, nom)' });
    expect(paramsOf(dag, 't')).toEqual({
      checks: [
        { check: 'not_null', column: 'id' },
        { check: 'unique', columns: ['id', 'nom'] },
      ],
    });
    expect(refusal(() => after('expect', { checks: 'not_null(absent)' }))).toEqual([
      't',
      'unknownColumn',
      'absent',
    ]);
    expect(refusal(() => after('expect', { checks: '' }))).toEqual(['t', 'missingParam', 'checks']);
  });
});
