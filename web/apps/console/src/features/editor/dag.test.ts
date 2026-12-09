// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import { describe, expect, it } from 'vitest';
import { db, resetDb } from '@/mocks/db';
import { validateJsonSchema, type JsonSchema } from '@/test/json-schema';
import { DagConversionError, parseCondition, parseStructure, SPARK_TYPES, taskIds, toDag } from './dag';
import acte3 from './fixtures/acte3.dag.json';
import mockConso from './fixtures/mock-conso.dag.json';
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

/** Le pipeline de l'acte 3 : consommation ⋈ température par région et jour, agrégé, écrit en Parquet. */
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
    node('filtre', 'filter', { condition: "eolien != 'ND' and nature == 'Données définitives'" }),
    node('jointure', 'join', { on: 'code_insee_region, date', how: 'inner' }),
    node('agregat', 'aggregate', {
      groupBy: 'code_insee_region, date',
      aggregations: 'mean(consommation), mean(tmoy)',
    }),
    node('curated', 'writeParquet', {
      path: 's3://energie-demo/curated/conso_temp_quotidien',
      partitionBy: 'code_insee_region',
      mode: 'overwrite',
    }),
  ],
  edges: [
    edge('conso', 'filtre'),
    edge('filtre', 'jointure'),
    edge('temperature', 'jointure'),
    edge('jointure', 'agregat'),
    edge('agregat', 'curated'),
  ],
};

const SCHEMA = lowcodeSchema as JsonSchema;

describe('toDag — aligné sur le schéma du moteur low-code', () => {
  it('convertit le pipeline de démo en DAG low-code, en ordre topologique', () => {
    const dag = toDag('conso-regionale', DEMO.nodes, DEMO.edges);
    expect(dag.id).toBe('conso-regionale');
    // `aggregation`, pas `agg` : c'est le `TaskType.AGG` du moteur (422 sinon, revue du 27/09).
    expect(dag.tasks.map((task) => `${task.id}:${task.type}`)).toEqual([
      'conso:read',
      'temperature:read',
      'filtre:filter',
      'jointure:join',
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
      // La structure des lectures (400 sinon, `SchemaVisitor`), aux types `SparkTypes`.
      structure: [
        { name: 'code_insee_region', type: 'str' },
        { name: 'date', type: 'str' },
        { name: 'consommation', type: 'double' },
        { name: 'eolien', type: 'str' },
        { name: 'nature', type: 'str' },
      ],
      object: { type: 'parquet', path: 'raw/eco2mix/' },
    });
    // Les noms usuels sont ramenés aux `SparkTypes` : string → str, DoubleType → double.
    expect(dag.tasks[1]!.params['structure']).toEqual([
      { name: 'code_insee_region', type: 'str' },
      { name: 'date', type: 'str' },
      { name: 'tmoy', type: 'double' },
    ]);
    expect(dag.tasks[3]).toEqual({
      id: 'jointure',
      type: 'join',
      dependency: ['filtre', 'temperature'],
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
        path: 'curated/conso_temp_quotidien',
      },
    });
    // Aucun identifiant dans le graphe : le code exporté lit des variables d'environnement.
    expect(JSON.stringify(dag)).not.toMatch(/AKIA|secret[^_]/u);
  });

  it('chaque type de colonne émis appartient à SparkTypes', () => {
    const dag = toDag('conso-regionale', DEMO.nodes, DEMO.edges);
    const types = dag.tasks.flatMap((task) =>
      ((task.params['structure'] as { type: string }[] | undefined) ?? []).map((item) => item.type),
    );
    expect(types.length).toBeGreaterThan(0);
    expect(types.every((type) => (SPARK_TYPES as readonly string[]).includes(type))).toBe(true);
  });

  /**
   * Jeu de DAG partagé console ↔ moteur : ces fichiers sont ceux que `scripts/lowcode-dag-check.py`
   * fait passer dans le VRAI moteur (pydantic, `SchemaVisitor`, génération PySpark et Pandas,
   * `ast.parse`). Si `toDag` change, ce test casse tant que les fixtures — donc la preuve Python —
   * n'ont pas été rejouées.
   */
  it('le DAG de démo est exactement la fixture rejouée contre le moteur', () => {
    expect(toDag('conso-regionale', DEMO.nodes, DEMO.edges)).toEqual(acte3);
  });

  it('le graphe servi par les mocks (gph_conso) donne la fixture rejouée contre le moteur', () => {
    resetDb();
    const graph = db.graph('gph_conso');
    expect(toDag(graph!.name, toNodes(graph), toEdges(graph))).toEqual(mockConso);
  });

  it.each([
    ['acte3', acte3],
    ['mock-conso', mockConso],
  ])('la fixture %s respecte le schéma pydantic du moteur (instantané JSON Schema)', (_name, dag) => {
    expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
  });

  it('le validateur refuse l’ancien DAG (tag « agg », clé inventée)', () => {
    const dag = toDag('conso-regionale', DEMO.nodes, DEMO.edges);
    const legacy = {
      ...dag,
      tasks: dag.tasks.map((task) => (task.type === 'aggregation' ? { ...task, type: 'agg' } : task)),
    };
    expect(validateJsonSchema(legacy, SCHEMA).join('\n')).toMatch(/"agg" hors de/u);
    const typo = {
      ...dag,
      tasks: dag.tasks.map((task) =>
        task.type === 'write' ? { ...task, params: { ...task.params, partitionBy: ['x'] } } : task,
      ),
    };
    expect(validateJsonSchema(typo, SCHEMA).join('\n')).toMatch(/partitionBy : propriété inconnue/u);
  });

  it('nomme le nœud qui ne peut pas être exporté', () => {
    // Un type inconnu du registre (graphe écrit par une version future, ou par un agent).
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

  it('la lecture SQL d’un graphe d’avant le lot L07 (champ « path » seul) est refusée en nommant le nœud', () => {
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

  it('refuse une jointure sans ses deux entrées et une écriture sans entrée', () => {
    const join = node('j', 'join', { on: 'a' });
    expect(() => toDag('x', [node('a', 'readS3', { path: 's3://b/k' }), join], [edge('a', 'j')])).toThrow(
      /missingInput/u,
    );
    expect(() => toDag('x', [node('w', 'writeParquet', { path: 's3://b/k' })], [])).toThrow(/missingInput/u);
  });

  it('refuse un chemin qui n’est ni S3 ni local', () => {
    expect(() => toDag('x', [node('a', 'readS3', { path: 'https://exemple' })], [])).toThrow(/badPath/u);
  });

  it('exige la structure des lectures en amont d’une jointure ou d’une agrégation', () => {
    const nodes = [
      node('a', 'readS3', { path: 's3://b/a' }),
      node('g', 'aggregate', { groupBy: 'x', aggregations: 'sum(y)' }),
      node('w', 'writeParquet', { path: 's3://b/out' }),
    ];
    const edges = [edge('a', 'g'), edge('g', 'w')];
    expect(() => toDag('x', nodes, edges)).toThrow(/g: missingStructure/u);
    // Lecture → filtre → écriture n'en a pas besoin : le moteur l'accepte sans structure.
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

  it('refuse une colonne absente des données qui arrivent au nœud, et la nomme', () => {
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

  it('propage le schéma de l’agrégation comme le moteur (groupes, puis fonction_colonne)', () => {
    const nodes = [
      node('a', 'readS3', { path: 's3://b/a', structure: 'region:str, conso:double' }),
      node('g', 'aggregate', { groupBy: 'region', aggregations: 'sum(conso)' }),
      node('w', 'writeParquet', { path: 's3://b/out', partitionBy: 'sum_conso' }),
    ];
    expect(() => toDag('x', nodes, [edge('a', 'g'), edge('g', 'w')])).not.toThrow();
    nodes[2] = node('w', 'writeParquet', { path: 's3://b/out', partitionBy: 'conso' });
    expect(() => toDag('x', nodes, [edge('a', 'g'), edge('g', 'w')])).toThrow(/unknownColumn/u);
  });

  it('ramène les identifiants de tâche à des noms de variable Python valides et uniques', () => {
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
  it('lit « colonne:type » et ramène les types aux SparkTypes', () => {
    expect(parseStructure('a', 'id:long, nom:string, actif:boolean, n:integer, v:float')).toEqual([
      { name: 'id', type: 'int64' },
      { name: 'nom', type: 'str' },
      { name: 'actif', type: 'bool' },
      { name: 'n', type: 'int32' },
      { name: 'v', type: 'double' },
    ]);
    expect(parseStructure('a', '')).toBeUndefined();
  });

  it('refuse un type inconnu du moteur, une paire mal formée, un doublon et un nom invalide', () => {
    expect(() => parseStructure('a', 'jour:date')).toThrow(/badStructure \(date\)/u);
    expect(() => parseStructure('a', 'jour')).toThrow(/badStructure/u);
    expect(() => parseStructure('a', 'x:str, x:int')).toThrow(/badStructure \(x\)/u);
    expect(() => parseStructure('a', 'code insee:str')).toThrow(/badColumn/u);
  });
});

describe('parseCondition', () => {
  it('lit les opérateurs relationnels et les combine en « and »', () => {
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

  it('ne coupe pas sur un « and » à l’intérieur d’une valeur entre guillemets', () => {
    expect(parseCondition('f', "filiere == 'eolien and solaire'")).toEqual({
      type: 'equal',
      left: 'filiere',
      right: 'eolien and solaire',
    });
  });

  it('refuse une condition vide ou illisible', () => {
    expect(() => parseCondition('f', '')).toThrow(/badCondition/u);
    expect(() => parseCondition('f', 'n importe quoi')).toThrow(/badCondition/u);
  });

  it('refuse une valeur que le moteur insérerait sans échappement (injection, CW-03)', () => {
    expect(() => parseCondition('f', `region == "Côte d'Azur"`)).toThrow(/badLiteral/u);
    expect(() => parseCondition('f', `col == "x') ; __import__('os').system('id') ; ('"`)).toThrow(
      /badLiteral/u,
    );
    expect(() => parseCondition('f', "df.col == 'x'")).toThrow(/badColumn/u);
  });
});
