// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import { describe, expect, it } from 'vitest';
import { db, resetDb } from '@/mocks/db';
import { validateJsonSchema, type JsonSchema } from '@/test/json-schema';
import { DagConversionError, parseCondition, parseStructure, SPARK_TYPES, taskIds, toDag } from './dag';
import act3 from './fixtures/acte3.dag.json';
import mockConsumption from './fixtures/mock-conso.dag.json';
import lowcodeSchema from './fixtures/lowcode-dag.schema.json';
import { toEdges, toNodes, type GraalNode } from './graph-flow';
import { NODE_TYPES, type NodeParams, type NodeTypeId } from './node-types';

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

/** The pipeline of act 3: consumption ⋈ temperature by region and day, aggregated, written as Parquet. */
const DEMO = {
  nodes: [
    node('conso', 'readS3', {
      path: 's3://energie-demo/raw/eco2mix/',
      format: 'parquet',
      structure: 'code_insee_region:str, date:str, consommation:double, eolien:str, nature:str',
    }),
    node('temperature', 'readS3', {
      path: 's3://energie-demo/raw/temperature/',
      format: 'csv',
      structure: 'code_insee_region:string, date:string, tmoy:DoubleType',
    }),
    node('filter', 'filter', { condition: "eolien != 'ND' and nature == 'Données définitives'" }),
    node('join', 'join', { on: 'code_insee_region, date', how: 'inner' }),
    node('agregat', 'aggregate', {
      groupBy: 'code_insee_region, date',
      aggregations: 'mean(consommation), mean(tmoy)',
    }),
    node('curated', 'writeParquet', {
      path: 's3://energie-demo/curated/conso_temp_daily',
      partitionBy: 'code_insee_region',
      mode: 'overwrite',
    }),
  ],
  edges: [
    edge('conso', 'filter'),
    edge('filter', 'join'),
    edge('temperature', 'join'),
    edge('join', 'agregat'),
    edge('agregat', 'curated'),
  ],
};

const SCHEMA = lowcodeSchema as JsonSchema;

describe('toDag — aligned with the low-code engine schema', () => {
  it('converts the demo pipeline into a low-code DAG, in topological order', () => {
    const dag = toDag('conso-regionale', DEMO.nodes, DEMO.edges);
    expect(dag.id).toBe('conso-regionale');
    // `aggregation`, not `agg`: it is the engine's `TaskType.AGG` (422 otherwise, review of 27/09).
    expect(dag.tasks.map((task) => `${task.id}:${task.type}`)).toEqual([
      'conso:read',
      'temperature:read',
      'filter:filter',
      'join:join',
      'agregat:aggregation',
      'curated:write',
    ]);
    expect(dag.tasks[0]!.params).toEqual({
      type: 'file',
      connector: {
        type: 's3',
        options: {
          bucket: 'energie-demo',
          access_key: '${AWS_ACCESS_KEY_ID}',
          secret_key: '${AWS_SECRET_ACCESS_KEY}',
          endpoint: '${AWS_ENDPOINT_URL}',
        },
      },
      // The structure of the reads (400 otherwise, `SchemaVisitor`), in `SparkTypes`.
      structure: [
        { name: 'code_insee_region', type: 'str' },
        { name: 'date', type: 'str' },
        { name: 'consommation', type: 'double' },
        { name: 'eolien', type: 'str' },
        { name: 'nature', type: 'str' },
      ],
      object: { type: 'parquet', path: 'raw/eco2mix/' },
    });
    // Usual names are mapped to `SparkTypes`: string → str, DoubleType → double.
    expect(dag.tasks[1]!.params['structure']).toEqual([
      { name: 'code_insee_region', type: 'str' },
      { name: 'date', type: 'str' },
      { name: 'tmoy', type: 'double' },
    ]);
    expect(dag.tasks[3]).toEqual({
      id: 'join',
      type: 'join',
      dependency: ['filter', 'temperature'],
      params: {
        join_type: 'inner',
        columns: [
          { left: 'code_insee_region', right: 'code_insee_region' },
          { left: 'date', right: 'date' },
        ],
      },
    });
    expect(dag.tasks[4]!.params).toEqual({
      group_columns: ['code_insee_region', 'date'],
      aggregations: [
        { type: 'mean', columns: ['consommation'] },
        { type: 'mean', columns: ['tmoy'] },
      ],
    });
    expect(dag.tasks[5]!.params).toMatchObject({
      object: {
        type: 'parquet',
        mode: 'overwrite',
        partition_by: ['code_insee_region'],
        path: 'curated/conso_temp_daily',
      },
    });
    // No credential in the graph: the exported code reads environment variables.
    expect(JSON.stringify(dag)).not.toMatch(/AKIA|secret[^_]/u);
  });

  it('each emitted column type belongs to SparkTypes', () => {
    const dag = toDag('conso-regionale', DEMO.nodes, DEMO.edges);
    const types = dag.tasks.flatMap((task) =>
      ((task.params['structure'] as { type: string }[] | undefined) ?? []).map((item) => item.type),
    );
    expect(types.length).toBeGreaterThan(0);
    expect(types.every((type) => (SPARK_TYPES as readonly string[]).includes(type))).toBe(true);
  });

  /**
   * DAG set shared console ↔ engine: these files are the ones `scripts/lowcode-dag-check.py`
   * runs through the REAL engine (pydantic, `SchemaVisitor`, PySpark and Pandas generation,
   * `ast.parse`). If `toDag` changes, this test breaks until the fixtures — hence the Python proof —
   * have been replayed.
   */
  it('the demo DAG is exactly the fixture replayed against the engine', () => {
    expect(toDag('conso-regionale', DEMO.nodes, DEMO.edges)).toEqual(act3);
  });

  it('the graph served by the mocks (gph_conso) gives the fixture replayed against the engine', () => {
    resetDb();
    const graph = db.graph('gph_conso');
    expect(toDag(graph!.name, toNodes(graph), toEdges(graph))).toEqual(mockConsumption);
  });

  it.each([
    ['acte3', act3],
    ['mock-conso', mockConsumption],
  ])('fixture %s respects the engine’s pydantic schema (JSON Schema snapshot)', (_name, dag) => {
    expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
  });

  it('the validator refuses the old DAG (tag “agg”, invented key)', () => {
    const dag = toDag('conso-regionale', DEMO.nodes, DEMO.edges);
    const legacy = {
      ...dag,
      tasks: dag.tasks.map((task) => (task.type === 'aggregation' ? { ...task, type: 'agg' } : task)),
    };
    expect(validateJsonSchema(legacy, SCHEMA).join('\n')).toMatch(/"agg" not in/u);
    const typo = {
      ...dag,
      tasks: dag.tasks.map((task) =>
        task.type === 'write' ? { ...task, params: { ...task.params, partitionBy: ['x'] } } : task,
      ),
    };
    expect(validateJsonSchema(typo, SCHEMA).join('\n')).toMatch(/partitionBy: property unknown/u);
  });

  it('names the node that cannot be exported', () => {
    // A type unknown to the registry (graph written by a future version, or by an agent).
    const nodes = [
      node('src', 'readS3', { path: 's3://b/a', structure: 'x:str' }),
      {
        ...node('mystere', 'filter', {}),
        data: { ...node('mystere', 'filter', {}).data, nodeType: 'mystere' as NodeTypeId },
      },
      node('out', 'writeParquet', { path: 's3://b/k' }),
    ];
    const edges = [edge('src', 'mystere'), edge('mystere', 'out')];
    expect(() => toDag('x', nodes, edges)).toThrow(DagConversionError);
    try {
      toDag('x', nodes, edges);
    } catch (error) {
      expect((error as DagConversionError).nodeId).toBe('mystere');
      expect((error as DagConversionError).reason).toBe('unsupportedNode');
    }
  });

  it('the SQL read of a graph from before lot L07 (“path” field only) is refused naming the node', () => {
    const nodes = [
      node('src', 'readSql', { path: 'meteo.normales_saisonnieres' }),
      node('out', 'writeParquet', { path: 's3://b/k' }),
    ];
    expect(() => toDag('x', nodes, [edge('src', 'out')])).toThrow(DagConversionError);
    try {
      toDag('x', nodes, [edge('src', 'out')]);
    } catch (error) {
      expect((error as DagConversionError).nodeId).toBe('src');
      expect((error as DagConversionError).reason).toBe('missingParam');
    }
  });

  it('refuses a join without its two inputs and a write without an input', () => {
    const join = node('j', 'join', { on: 'a' });
    expect(() => toDag('x', [node('a', 'readS3', { path: 's3://b/k' }), join], [edge('a', 'j')])).toThrow(
      /missingInput/u,
    );
    expect(() => toDag('x', [node('w', 'writeParquet', { path: 's3://b/k' })], [])).toThrow(/missingInput/u);
  });

  it('refuses a path that is neither S3 nor local', () => {
    expect(() => toDag('x', [node('a', 'readS3', { path: 'https://example' })], [])).toThrow(/badPath/u);
  });

  it('requires the structure of reads upstream of a join or an aggregation', () => {
    const nodes = [
      node('a', 'readS3', { path: 's3://b/a' }),
      node('g', 'aggregate', { groupBy: 'x', aggregations: 'sum(y)' }),
      node('w', 'writeParquet', { path: 's3://b/out' }),
    ];
    const edges = [edge('a', 'g'), edge('g', 'w')];
    expect(() => toDag('x', nodes, edges)).toThrow(/g: missingStructure/u);
    // Read → filter → write does not need it: the engine accepts it without a structure.
    const simple = toDag(
      'x',
      [
        node('a', 'readS3', { path: 's3://b/a' }),
        node('f', 'filter', { condition: 'x > 1' }),
        node('w', 'writeParquet', { path: 's3://b/out' }),
      ],
      [edge('a', 'f'), edge('f', 'w')],
    );
    expect(simple.tasks[0]!.params).not.toHaveProperty('structure');
  });

  it('refuses a column absent from the data reaching the node, and names it', () => {
    const nodes = [
      node('a', 'readS3', { path: 's3://b/a', structure: 'region:str, conso:double' }),
      node('g', 'aggregate', { groupBy: 'region', aggregations: 'sum(consommation)' }),
      node('w', 'writeParquet', { path: 's3://b/out' }),
    ];
    try {
      toDag('x', nodes, [edge('a', 'g'), edge('g', 'w')]);
      expect.unreachable();
    } catch (error) {
      expect(error).toBeInstanceOf(DagConversionError);
      expect((error as DagConversionError).reason).toBe('unknownColumn');
      expect((error as DagConversionError).detail).toBe('consommation');
    }
  });

  it('propagates the aggregation schema like the engine (groups, then function_column)', () => {
    const nodes = [
      node('a', 'readS3', { path: 's3://b/a', structure: 'region:str, conso:double' }),
      node('g', 'aggregate', { groupBy: 'region', aggregations: 'sum(conso)' }),
      node('w', 'writeParquet', { path: 's3://b/out', partitionBy: 'sum_conso' }),
    ];
    expect(() => toDag('x', nodes, [edge('a', 'g'), edge('g', 'w')])).not.toThrow();
    nodes[2] = node('w', 'writeParquet', { path: 's3://b/out', partitionBy: 'conso' });
    expect(() => toDag('x', nodes, [edge('a', 'g'), edge('g', 'w')])).toThrow(/unknownColumn/u);
  });

  it('turns task ids into valid and unique Python variable names', () => {
    const ids = taskIds(['filter', 'filter-2', 'filter_2', '3d']);
    expect([...ids.values()]).toEqual(['filter', 'filter_2', 'filter_2_2', 't_3d']);
    const dag = toDag(
      'x',
      [
        node('read-s3', 'readS3', { path: 's3://b/a' }),
        node('filter-2', 'filter', { condition: 'x > 1' }),
        node('write', 'writeParquet', { path: 's3://b/out' }),
      ],
      [edge('read-s3', 'filter-2'), edge('filter-2', 'write')],
    );
    expect(dag.tasks.map((task) => [task.id, task.dependency])).toEqual([
      ['read_s3', []],
      ['filter_2', ['read_s3']],
      ['write', ['filter_2']],
    ]);
  });
});

describe('parseStructure', () => {
  it('reads “column:type” and maps types to SparkTypes', () => {
    expect(parseStructure('a', 'id:long, nom:string, active:boolean, n:integer, v:float')).toEqual([
      { name: 'id', type: 'int64' },
      { name: 'nom', type: 'str' },
      { name: 'active', type: 'bool' },
      { name: 'n', type: 'int32' },
      { name: 'v', type: 'double' },
    ]);
    expect(parseStructure('a', '')).toBeUndefined();
  });

  it('refuses a type unknown to the engine, a malformed pair, a duplicate and an invalid name', () => {
    expect(() => parseStructure('a', 'day:date')).toThrow(/badStructure \(date\)/u);
    expect(() => parseStructure('a', 'day')).toThrow(/badStructure/u);
    expect(() => parseStructure('a', 'x:str, x:int')).toThrow(/badStructure \(x\)/u);
    expect(() => parseStructure('a', 'code insee:str')).toThrow(/badColumn/u);
  });
});

describe('parseCondition', () => {
  it('reads relational operators and combines them with “and”', () => {
    expect(parseCondition('f', "eolien != 'ND'")).toEqual({ type: 'not_equal', left: 'eolien', right: 'ND' });
    expect(parseCondition('f', 'consommation >= 1000 and tmoy < 5')).toEqual({
      type: 'and',
      conditions: [
        { type: 'greater_or_equal', left: 'consommation', right: '1000' },
        { type: 'less', left: 'tmoy', right: '5' },
      ],
    });
    expect(parseCondition('f', "region in ('Bretagne', 'Occitanie')")).toEqual({
      type: 'in',
      left: 'region',
      right: ['Bretagne', 'Occitanie'],
    });
    expect(parseCondition('f', 'eolien is not null')).toEqual({ type: 'not_null', left: 'eolien' });
  });

  it('does not split on an “and” inside a quoted value', () => {
    expect(parseCondition('f', "filiere == 'eolien and solaire'")).toEqual({
      type: 'equal',
      left: 'filiere',
      right: 'eolien and solaire',
    });
  });

  it('refuses an empty or unreadable condition', () => {
    expect(() => parseCondition('f', '')).toThrow(/badCondition/u);
    expect(() => parseCondition('f', 'n importe quoi')).toThrow(/badCondition/u);
  });

  it('refuses a value that the engine would insert without escaping (injection, CW-03)', () => {
    expect(() => parseCondition('f', `region == "Côte d'Azur"`)).toThrow(/badLiteral/u);
    expect(() => parseCondition('f', `col == "x') ; __import__('os').system('id') ; ('"`)).toThrow(
      /badLiteral/u,
    );
    expect(() => parseCondition('f', "df.col == 'x'")).toThrow(/badColumn/u);
  });
});
