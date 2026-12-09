// SPDX-License-Identifier: Apache-2.0
import { describe, expect, it } from 'vitest';
import { validateJsonSchema, type JsonSchema } from '@/test/json-schema';
import { DagConversionError, parseStructure, toDag, type LowCodeDag } from './dag';
import { DATASTORE_PIPELINES, QDRANT_CONNECTION } from './datastores-pipeline';
import { acceptsConnection, prefillFromConnection } from './connection-prefill';
import { fromDag } from './from-dag';
import milvus from './fixtures/milvus.dag.json';
import neo4j from './fixtures/neo4j.dag.json';
import opensearch from './fixtures/opensearch.dag.json';
import qdrant from './fixtures/qdrant.dag.json';
import lowcodeSchema from './fixtures/lowcode-dag.schema.json';
import { NODE_TYPES, type NodeParams, type NodeTypeId } from './node-types';
import type { GraalNode } from './graph-flow';

const SCHEMA = lowcodeSchema as unknown as JsonSchema;
const FIXTURES = { neo4j, qdrant, milvus, opensearch } as const;

/**
 * Boîtes des magasins gérés (ADR 0120 §4) : un pipeline de référence par moteur (`datastores-pipeline.ts`) rendu par
 * `toDag` en `fixtures/<moteur>.dag.json`, rejoué contre le VRAI moteur par `scripts/lowcode-dag-check.py`
 * (pydantic, `SchemaVisitor`, PySpark et Pandas). Si `toDag` change : régénérer les fixtures, puis rejouer le script.
 */
describe('magasins gérés dans le low-code (ADR 0120)', () => {
  it.each(Object.keys(FIXTURES) as (keyof typeof FIXTURES)[])(
    'le pipeline %s est exactement la fixture rejouée contre le moteur, et respecte son schéma',
    (engine) => {
      const graph = DATASTORE_PIPELINES[engine];
      const dag = toDag(engine, graph.nodes, graph.edges);
      expect(dag).toEqual(FIXTURES[engine]);
      expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
    },
  );

  // Qdrant passe par une conversion (`cast`), que `fromDag` n'importe pas encore (boîte de préparation) : les trois
  // autres pipelines ne portent que des boîtes de connecteurs et d'export.
  it.each(['neo4j', 'milvus', 'opensearch'] as const)('toDag(fromDag(%s)) rend le même DAG', (engine) => {
    const graph = fromDag(FIXTURES[engine]);
    expect(toDag(engine, graph.nodes, graph.edges)).toEqual(FIXTURES[engine]);
  });

  it('le connecteur ne porte que l’id d’une connexion : ni hôte, ni secret', () => {
    for (const dag of Object.values(FIXTURES) as LowCodeDag[]) {
      for (const task of dag.tasks) {
        const connector = (
          task.params as { connector?: { type?: string; options?: Record<string, unknown> } }
        ).connector;
        if (!connector || !['neo4j', 'qdrant', 'milvus', 'opensearch'].includes(connector.type ?? ''))
          continue;
        expect(Object.keys(connector.options ?? {})).toEqual(['connection']);
      }
    }
    expect(JSON.stringify(FIXTURES)).not.toMatch(/password|\$\{secret:|https?:\/\//u);
  });

  it('chaque boîte décrit tous ses paramètres', () => {
    const t = (key: string) => key;
    for (const id of Object.keys(NODE_TYPES) as NodeTypeId[]) {
      if (!/Neo4j|Qdrant|Milvus|OpenSearch/u.test(id)) continue;
      expect(
        NODE_TYPES[id]
          .fields(t)
          .map((field) => field.name)
          .sort(),
        id,
      ).toEqual(Object.keys(NODE_TYPES[id].defaults).sort());
    }
  });
});

describe('type de colonne vector', () => {
  it('se déclare dans la structure d’un magasin, pas d’un fichier', () => {
    expect(parseStructure('n', 'id:str, emb:vector', { vector: true })).toEqual([
      { name: 'id', type: 'str' },
      { name: 'emb', type: 'vector' },
    ]);
    expect(() => parseStructure('n', 'emb:vector')).toThrow(DagConversionError);
  });
});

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
const edge = (source: string, target: string) => ({ id: `${source}-${target}`, source, target });

function reason(build: () => unknown): string | undefined {
  try {
    build();
  } catch (error) {
    return error instanceof DagConversionError ? `${error.nodeId}:${error.reason}` : String(error);
  }
  return undefined;
}

describe('refus nommés, avant le moteur', () => {
  it('une connexion qui n’est pas un UUID (un hôte, par exemple)', () => {
    const nodes = [
      node('src', 'readQdrant', {
        connection: 'qdrant.exemple:6333',
        collection: 'docs',
        structure: 'id:str',
      }),
    ];
    expect(reason(() => toDag('x', nodes, []))).toBe('src:badConnection');
  });

  it('une lecture sans structure (le moteur ne lit pas le schéma du magasin)', () => {
    const nodes = [
      node('src', 'readMilvus', { connection: QDRANT_CONNECTION, collection: 'docs', structure: '' }),
    ];
    expect(reason(() => toDag('x', nodes, []))).toBe('src:missingStructure');
  });

  it('Milvus : 16 384 lignes au plus', () => {
    const nodes = [
      node('src', 'readMilvus', {
        connection: QDRANT_CONNECTION,
        collection: 'docs',
        limit: '20000',
        structure: 'id:str',
      }),
    ];
    expect(reason(() => toDag('x', nodes, []))).toBe('src:badNumber');
  });

  it('une écriture vectorielle dont la colonne n’est pas un vecteur', () => {
    const nodes = [
      node('src', 'readS3', { path: 's3://b/a.csv', structure: 'id:str, emb:str' }),
      node('out', 'writeQdrant', {
        connection: QDRANT_CONNECTION,
        collection: 'docs',
        vectorColumn: 'emb',
        dimension: '3',
      }),
    ];
    expect(reason(() => toDag('x', nodes, [edge('src', 'out')]))).toBe('out:badType');
  });

  it('Neo4j : la clé de fusion n’est pas une propriété à poser', () => {
    const nodes = [
      node('src', 'readS3', { path: 's3://b/a.csv', structure: 'id:int64, nom:str' }),
      node('out', 'writeNeo4j', {
        connection: QDRANT_CONNECTION,
        label: 'P',
        key: 'id',
        properties: 'id, nom',
      }),
    ];
    expect(reason(() => toDag('x', nodes, [edge('src', 'out')]))).toBe('out:badColumn');
  });

  it('OpenSearch : upsert exige la colonne de l’identifiant', () => {
    const nodes = [
      node('src', 'readS3', { path: 's3://b/a.csv', structure: 'id:str' }),
      node('out', 'writeOpenSearch', {
        connection: QDRANT_CONNECTION,
        indexName: 'docs',
        writeMode: 'upsert',
      }),
    ];
    expect(reason(() => toDag('x', nodes, [edge('src', 'out')]))).toBe('out:missingParam');
  });
});

describe('connexion du projet', () => {
  it('une boîte Qdrant accepte la connexion gérée d’un magasin Qdrant, et n’en garde que l’id', () => {
    const connection = {
      id: QDRANT_CONNECTION,
      name: 'embeddings-docs',
      type: 'qdrant',
      host: 'ds.svc',
      secret_id: 's',
    };
    expect(acceptsConnection('readQdrant', connection)).toBe(true);
    expect(acceptsConnection('readNeo4j', connection)).toBe(false);
    expect(prefillFromConnection('writeQdrant', connection, { collection: 'docs' })).toEqual({
      collection: 'docs',
      connection: QDRANT_CONNECTION,
    });
  });
});
