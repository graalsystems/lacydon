// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import { describe, expect, it } from 'vitest';
import { validateJsonSchema, type JsonSchema } from '@/test/json-schema';
import { DagConversionError, toDag } from './dag';
import preparation from './fixtures/preparation.dag.json';
import lowcodeSchema from './fixtures/lowcode-dag.schema.json';
import type { GraalNode } from './graph-flow';
import { NODE_TYPE_IDS, NODE_TYPES, type NodeParams, type NodeTypeId } from './node-types';
import { parseExpression } from './prepare';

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

const STRUCTURE = 'region:str, ville:str, mois:str, product:str, qte:double, price:double, tags:str';
const read = (id: string) =>
  node(id, 'readS3', { path: 's3://ventes/raw/', format: 'csv', structure: STRUCTURE });
const write = (id: string, path: string) =>
  node(id, 'writeParquet', { path: `s3://ventes/${path}`, mode: 'overwrite' });

/** A pipeline that goes through EVERY preparation box, in both directions of the chain. */
const PIPELINE: { nodes: GraalNode[]; edges: Edge[] } = (() => {
  const chain: GraalNode[] = [
    read('ventes'),
    node('no-nulls', 'dropNull', { columns: 'qte', how: 'any' }),
    node('tags', 'fillNull', { values: "tags = 'none'" }),
    node('amount', 'compute', { output: 'amount', expression: 'qte * (price + 1)' }),
    node('entier', 'cast', { casts: 'qte:int64' }),
    node('majuscules', 'string', { column: 'region', operation: 'upper', output: '' }),
    node('annee', 'datePart', { column: 'mois', part: 'year', output: 'annee' }),
    // Lot "functions" (2026-10-27).
    node('initiale', 'regex', {
      column: 'ville',
      operation: 'extract',
      pattern: '^([A-Z])[a-z]+',
      group: '1',
      output: 'initiale',
    }),
    node('mask', 'regex', { column: 'tags', operation: 'replace', pattern: '[0-9]', replacement: '#' }),
    node('mois-iso', 'dateParse', { column: 'mois', dateFormat: 'YYYY-MM-DD', output: 'mois_iso' }),
    node('gamme', 'bin', { column: 'price', edges: '0, 1.5, 10', labels: 'bas, haut', output: 'gamme' }),
    node('precedent', 'window', {
      function: 'lag',
      partitionBy: 'region',
      orderBy: 'mois',
      column: 'price',
      output: 'price_precedent',
    }),
    node('glissant', 'window', {
      function: 'rolling_mean',
      partitionBy: 'region',
      orderBy: 'mois',
      column: 'qte',
      size: '3',
      output: 'qte_average',
    }),
    node('rank', 'window', {
      function: 'row_number',
      partitionBy: 'region',
      orderBy: 'mois desc',
      output: 'rank',
    }),
    node('eclate', 'explode', { column: 'tags', separator: '|' }),
    node('tri', 'sort', { sortBy: 'region, rank desc' }),
    node('uniques', 'distinct', { columns: '' }),
    node('commune', 'rename', { oldName: 'ville', newName: 'commune' }),
    node('last', 'deduplicate', { keys: 'commune', orderBy: 'mois desc, rank' }),
    node('no-tags', 'drop', { columns: 'tags' }),
    node('columns', 'select', { columns: 'region, commune, annee, amount, rank' }),
    node('first', 'limit', { n: '1000' }),
    node('tirage', 'sample', { fraction: '0.5', seed: '7' }),
    write('output', 'prepare/ventes'),
  ];
  const branch: GraalNode[] = [
    read('others'),
    node('all', 'union', { distinct: 'true' }),
    node('croise', 'pivot', {
      index: 'region',
      pivotColumn: 'product',
      valueColumn: 'qte',
      aggregation: 'sum',
      pivotValues: 'apple, pear',
    }),
    write('output-pivot', 'prepare/pivot'),
    node('long', 'unpivot', {
      idColumns: 'ville',
      valueColumns: 'qte, price',
      variableColumn: 'measure',
      valueColumn: 'value',
    }),
    write('output-long', 'prepare/long'),
  ];
  const edges = chain.slice(1).map((item, index) => edge(chain[index]!.id, item.id));
  edges.push(
    edge('ventes', 'all'),
    edge('others', 'all'),
    edge('all', 'croise'),
    edge('croise', 'output-pivot'),
    edge('others', 'long'),
    edge('long', 'output-long'),
  );
  return { nodes: [...chain, ...branch], edges };
})();

const SCHEMA = lowcodeSchema as JsonSchema;

describe('preparation blocks — palette and conversion to the engine', () => {
  it('the palette carries 49 blocks, of which 21 for preparation, 12 connectors (lot L07) and 8 for managed stores (ADR 0120), each with its fields', () => {
    expect(NODE_TYPE_IDS).toHaveLength(49);
    const t = (key: string) => key;
    for (const id of NODE_TYPE_IDS) {
      const fields = NODE_TYPES[id].fields(t);
      // Each default parameter has its field, and vice versa.
      expect(fields.map((field) => field.name).sort()).toEqual(Object.keys(NODE_TYPES[id].defaults).sort());
    }
  });

  /**
   * `fixtures/preparation.dag.json` is replayed against the REAL engine by
   * `scripts/lowcode-dag-check.py` (see `dag.test.ts`). If `toDag` changes: regenerate the fixture
   * (the `JSON.stringify(dag, null, 2)` of this DAG), then rerun the script.
   */
  it('the preparation pipeline is exactly the fixture replayed against the engine', () => {
    const dag = toDag('preparation', PIPELINE.nodes, PIPELINE.edges);
    expect(dag).toEqual(preparation);
  });

  it('the fixture respects the engine’s pydantic schema (JSON Schema snapshot)', () => {
    expect(validateJsonSchema(preparation, SCHEMA).join('\n')).toBe('');
  });

  it('emits the engine tasks, without a refused node', () => {
    const types = new Set(
      toDag('preparation', PIPELINE.nodes, PIPELINE.edges).tasks.map((task) => task.type),
    );
    for (const type of [
      'order',
      'distinct',
      'rename',
      'drop',
      'select',
      'union',
      'limit',
      'sample',
      'compute',
      'cast',
      'fill_null',
      'drop_null',
      'pivot',
      'unpivot',
      'window',
      'explode',
      'string',
      'date_part',
      'deduplicate',
      'regex',
      'date_parse',
      'bin',
    ])
      expect(types).toContain(type);
  });

  it('propagates the schema: a column removed upstream is refused downstream, and named', () => {
    const nodes = [
      read('a'),
      node('d', 'drop', { columns: 'price' }),
      node('c', 'compute', { output: 'x', expression: 'price * 2' }),
    ];
    expect(() => toDag('x', nodes, [edge('a', 'd'), edge('d', 'c')])).toThrow(/c: unknownColumn \(price\)/u);
  });

  it('refuses what the engine would refuse, naming the node', () => {
    const cases: [NodeTypeId, NodeParams, RegExp][] = [
      ['compute', { output: 'x', expression: 'region + 1' }, /badType \(region\)/u],
      ['compute', { output: 'x', expression: 'qte * (' }, /badExpression/u],
      ['compute', { output: 'x', expression: '__import__("os")' }, /badExpression|badColumn/u],
      ['cast', { casts: 'price:date' }, /badType/u],
      ['fillNull', { values: "qte = 'zéro'" }, /badValue/u],
      [
        'pivot',
        { index: 'region', pivotColumn: 'qte', valueColumn: 'price', pivotValues: 'a' },
        /badType \(qte\)/u,
      ],
      ['unpivot', { idColumns: 'ville', valueColumns: 'region, price' }, /badType/u],
      [
        'window',
        { function: 'cumulative_sum', orderBy: 'mois', column: 'ville', output: 'c' },
        /badType \(ville\)/u,
      ],
      ['window', { orderBy: 'mois sideways', output: 'r' }, /badOrder/u],
      ['explode', { column: 'price', separator: ',' }, /badType \(price\)/u],
      ['string', { column: 'qte' }, /badType \(qte\)/u],
      ['datePart', { column: 'price', output: 'a' }, /badType \(price\)/u],
      // Lot "functions" (2026-10-27)
      ['deduplicate', { keys: 'ville', orderBy: 'ville desc' }, /badOrder \(ville\)/u],
      ['deduplicate', { keys: '', orderBy: 'mois' }, /missingParam \(keys\)/u],
      [
        'window',
        { function: 'rolling_sum', orderBy: 'mois', column: 'qte', size: '0', output: 's' },
        /badNumber/u,
      ],
      [
        'window',
        { function: 'rolling_mean', orderBy: 'mois', column: 'ville', size: '2', output: 'm' },
        /badType \(ville\)/u,
      ],
      ['window', { function: 'lag', orderBy: 'mois', column: '', output: 'p' }, /missingParam \(column\)/u],
      ['regex', { column: 'ville', pattern: '(\\w+)' }, /badPattern/u],
      ['regex', { column: 'ville', pattern: 'a(?=b)' }, /badPattern/u],
      ['regex', { column: 'ville', pattern: '(a)\\1' }, /badPattern/u],
      ['regex', { column: 'ville', pattern: '(a)', group: '2' }, /badNumber \(2\)/u],
      ['regex', { column: 'ville', operation: 'replace', pattern: 'a', replacement: '$1' }, /badValue/u],
      ['regex', { column: 'price', pattern: 'a' }, /badType \(price\)/u],
      ['dateParse', { column: 'mois', dateFormat: '%d/%m/%Y' }, /badValue/u],
      ['dateParse', { column: 'qte', dateFormat: 'DD/MM/YYYY' }, /badType \(qte\)/u],
      ['bin', { column: 'price', edges: '2, 1', labels: 'a', output: 'b' }, /badBins/u],
      ['bin', { column: 'price', edges: '0, 1, 2', labels: 'a', output: 'b' }, /badBins/u],
      ['bin', { column: 'ville', edges: '0, 1', labels: 'a', output: 'b' }, /badType \(ville\)/u],
      ['limit', { n: '-1' }, /badNumber/u],
      ['sample', { fraction: '2' }, /badNumber/u],
      ['select', { columns: '' }, /missingParam \(columns\)/u],
      ['sort', { sortBy: 'absent' }, /unknownColumn \(absent\)/u],
    ];
    for (const [type, params, expected] of cases)
      expect(() => toDag('x', [read('a'), node('n', type, params)], [edge('a', 'n')]), type).toThrow(
        expected,
      );
  });

  it('requires the structure upstream, like the engine', () => {
    const nodes = [node('a', 'readS3', { path: 's3://b/k' }), node('s', 'select', { columns: 'x' })];
    expect(() => toDag('x', nodes, [edge('a', 's')])).toThrow(/s: missingStructure/u);
  });

  it('a union requires two inputs with the same columns', () => {
    const union = node('u', 'union', {});
    expect(() => toDag('x', [read('a'), union], [edge('a', 'u')])).toThrow(/u: missingInput/u);
    const narrow = node('b', 'readS3', { path: 's3://b/k', structure: 'region:str' });
    try {
      toDag('x', [read('a'), narrow, union], [edge('a', 'u'), edge('b', 'u')]);
      expect.unreachable();
    } catch (error) {
      expect((error as DagConversionError).reason).toBe('badUnion');
    }
  });
});

describe('parseExpression', () => {
  it('respects priorities and parentheses', () => {
    expect(parseExpression('n', 'a + b * 2')).toEqual({
      type: 'add',
      left: { type: 'column', name: 'a' },
      right: { type: 'multiply', left: { type: 'column', name: 'b' }, right: { type: 'literal', value: 2 } },
    });
    expect(parseExpression('n', '(a - 1.5) / -2')).toEqual({
      type: 'divide',
      left: { type: 'subtract', left: { type: 'column', name: 'a' }, right: { type: 'literal', value: 1.5 } },
      right: { type: 'literal', value: -2 },
    });
  });

  it('refuses anything that is not arithmetic', () => {
    for (const source of ['', 'a +', 'a b', 'f(a)', "'text'", 'a ; b', 'a.b'])
      expect(() => parseExpression('n', source), source).toThrow(DagConversionError);
  });
});
