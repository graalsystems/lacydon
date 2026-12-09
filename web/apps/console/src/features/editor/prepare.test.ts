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

const STRUCTURE = 'region:str, ville:str, mois:str, produit:str, qte:double, prix:double, tags:str';
const read = (id: string) =>
  node(id, 'readS3', { path: 's3://ventes/brut/', format: 'csv', structure: STRUCTURE });
const write = (id: string, path: string) =>
  node(id, 'writeParquet', { path: `s3://ventes/${path}`, mode: 'overwrite' });

/** Un pipeline qui passe par CHAQUE boîte de préparation, dans les deux sens de la chaîne. */
const PIPELINE: { nodes: GraalNode[]; edges: Edge[] } = (() => {
  const chain: GraalNode[] = [
    read('ventes'),
    node('sans-nulls', 'dropNull', { columns: 'qte', how: 'any' }),
    node('tags', 'fillNull', { values: "tags = 'aucun'" }),
    node('montant', 'compute', { output: 'montant', expression: 'qte * (prix + 1)' }),
    node('entier', 'cast', { casts: 'qte:int64' }),
    node('majuscules', 'string', { column: 'region', operation: 'upper', output: '' }),
    node('annee', 'datePart', { column: 'mois', part: 'year', output: 'annee' }),
    // Lot « fonctions » (2026-10-27).
    node('initiale', 'regex', {
      column: 'ville',
      operation: 'extract',
      pattern: '^([A-Z])[a-z]+',
      group: '1',
      output: 'initiale',
    }),
    node('masque', 'regex', { column: 'tags', operation: 'replace', pattern: '[0-9]', replacement: '#' }),
    node('mois-iso', 'dateParse', { column: 'mois', dateFormat: 'YYYY-MM-DD', output: 'mois_iso' }),
    node('gamme', 'bin', { column: 'prix', edges: '0, 1.5, 10', labels: 'bas, haut', output: 'gamme' }),
    node('precedent', 'window', {
      function: 'lag',
      partitionBy: 'region',
      orderBy: 'mois',
      column: 'prix',
      output: 'prix_precedent',
    }),
    node('glissant', 'window', {
      function: 'rolling_mean',
      partitionBy: 'region',
      orderBy: 'mois',
      column: 'qte',
      size: '3',
      output: 'qte_moyenne',
    }),
    node('rang', 'window', {
      function: 'row_number',
      partitionBy: 'region',
      orderBy: 'mois desc',
      output: 'rang',
    }),
    node('eclate', 'explode', { column: 'tags', separator: '|' }),
    node('tri', 'sort', { sortBy: 'region, rang desc' }),
    node('uniques', 'distinct', { columns: '' }),
    node('commune', 'rename', { oldName: 'ville', newName: 'commune' }),
    node('dernier', 'deduplicate', { keys: 'commune', orderBy: 'mois desc, rang' }),
    node('sans-tags', 'drop', { columns: 'tags' }),
    node('colonnes', 'select', { columns: 'region, commune, annee, montant, rang' }),
    node('premiers', 'limit', { n: '1000' }),
    node('tirage', 'sample', { fraction: '0.5', seed: '7' }),
    write('sortie', 'prepare/ventes'),
  ];
  const branch: GraalNode[] = [
    read('autres'),
    node('toutes', 'union', { distinct: 'true' }),
    node('croise', 'pivot', {
      index: 'region',
      pivotColumn: 'produit',
      valueColumn: 'qte',
      aggregation: 'sum',
      pivotValues: 'pomme, poire',
    }),
    write('sortie-pivot', 'prepare/pivot'),
    node('long', 'unpivot', {
      idColumns: 'ville',
      valueColumns: 'qte, prix',
      variableColumn: 'mesure',
      valueColumn: 'valeur',
    }),
    write('sortie-long', 'prepare/long'),
  ];
  const edges = chain.slice(1).map((item, index) => edge(chain[index]!.id, item.id));
  edges.push(
    edge('ventes', 'toutes'),
    edge('autres', 'toutes'),
    edge('toutes', 'croise'),
    edge('croise', 'sortie-pivot'),
    edge('autres', 'long'),
    edge('long', 'sortie-long'),
  );
  return { nodes: [...chain, ...branch], edges };
})();

const SCHEMA = lowcodeSchema as JsonSchema;

describe('boîtes de préparation — palette et conversion vers le moteur', () => {
  it('la palette porte 49 boîtes, dont 21 de préparation, 12 de connecteurs (lot L07) et 8 de magasins gérés (ADR 0120), chacune avec ses champs', () => {
    expect(NODE_TYPE_IDS).toHaveLength(49);
    const t = (key: string) => key;
    for (const id of NODE_TYPE_IDS) {
      const fields = NODE_TYPES[id].fields(t);
      // Chaque paramètre par défaut a son champ, et réciproquement.
      expect(fields.map((field) => field.name).sort()).toEqual(Object.keys(NODE_TYPES[id].defaults).sort());
    }
  });

  /**
   * `fixtures/preparation.dag.json` est rejouée contre le VRAI moteur par
   * `scripts/lowcode-dag-check.py` (voir `dag.test.ts`). Si `toDag` change : régénérer la fixture
   * (le `JSON.stringify(dag, null, 2)` de ce DAG), puis rejouer le script.
   */
  it('le pipeline de préparation est exactement la fixture rejouée contre le moteur', () => {
    const dag = toDag('preparation', PIPELINE.nodes, PIPELINE.edges);
    expect(dag).toEqual(preparation);
  });

  it('la fixture respecte le schéma pydantic du moteur (instantané JSON Schema)', () => {
    expect(validateJsonSchema(preparation, SCHEMA).join('\n')).toBe('');
  });

  it('émet les tâches du moteur, sans nœud refusé', () => {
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

  it('propage le schéma : une colonne supprimée plus haut est refusée plus bas, et nommée', () => {
    const nodes = [
      read('a'),
      node('d', 'drop', { columns: 'prix' }),
      node('c', 'compute', { output: 'x', expression: 'prix * 2' }),
    ];
    expect(() => toDag('x', nodes, [edge('a', 'd'), edge('d', 'c')])).toThrow(/c: unknownColumn \(prix\)/u);
  });

  it('refuse ce que le moteur refuserait, en nommant le nœud', () => {
    const cases: [NodeTypeId, NodeParams, RegExp][] = [
      ['compute', { output: 'x', expression: 'region + 1' }, /badType \(region\)/u],
      ['compute', { output: 'x', expression: 'qte * (' }, /badExpression/u],
      ['compute', { output: 'x', expression: '__import__("os")' }, /badExpression|badColumn/u],
      ['cast', { casts: 'prix:date' }, /badType/u],
      ['fillNull', { values: "qte = 'zéro'" }, /badValue/u],
      [
        'pivot',
        { index: 'region', pivotColumn: 'qte', valueColumn: 'prix', pivotValues: 'a' },
        /badType \(qte\)/u,
      ],
      ['unpivot', { idColumns: 'ville', valueColumns: 'region, prix' }, /badType/u],
      [
        'window',
        { function: 'cumulative_sum', orderBy: 'mois', column: 'ville', output: 'c' },
        /badType \(ville\)/u,
      ],
      ['window', { orderBy: 'mois sideways', output: 'r' }, /badOrder/u],
      ['explode', { column: 'prix', separator: ',' }, /badType \(prix\)/u],
      ['string', { column: 'qte' }, /badType \(qte\)/u],
      ['datePart', { column: 'prix', output: 'a' }, /badType \(prix\)/u],
      // Lot « fonctions » (2026-10-27)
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
      ['regex', { column: 'prix', pattern: 'a' }, /badType \(prix\)/u],
      ['dateParse', { column: 'mois', dateFormat: '%d/%m/%Y' }, /badValue/u],
      ['dateParse', { column: 'qte', dateFormat: 'DD/MM/YYYY' }, /badType \(qte\)/u],
      ['bin', { column: 'prix', edges: '2, 1', labels: 'a', output: 'b' }, /badBins/u],
      ['bin', { column: 'prix', edges: '0, 1, 2', labels: 'a', output: 'b' }, /badBins/u],
      ['bin', { column: 'ville', edges: '0, 1', labels: 'a', output: 'b' }, /badType \(ville\)/u],
      ['limit', { n: '-1' }, /badNumber/u],
      ['sample', { fraction: '2' }, /badNumber/u],
      ['select', { columns: '' }, /missingParam \(columns\)/u],
      ['sort', { sortBy: 'absente' }, /unknownColumn \(absente\)/u],
    ];
    for (const [type, params, expected] of cases)
      expect(() => toDag('x', [read('a'), node('n', type, params)], [edge('a', 'n')]), type).toThrow(
        expected,
      );
  });

  it('exige la structure en amont, comme le moteur', () => {
    const nodes = [node('a', 'readS3', { path: 's3://b/k' }), node('s', 'select', { columns: 'x' })];
    expect(() => toDag('x', nodes, [edge('a', 's')])).toThrow(/s: missingStructure/u);
  });

  it('une union exige deux entrées aux mêmes colonnes', () => {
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
  it('respecte les priorités et les parenthèses', () => {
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

  it('refuse tout ce qui n’est pas de l’arithmétique', () => {
    for (const source of ['', 'a +', 'a b', 'f(a)', "'texte'", 'a ; b', 'a.b'])
      expect(() => parseExpression('n', source), source).toThrow(DagConversionError);
  });
});
