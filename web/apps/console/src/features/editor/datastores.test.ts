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
 * Managed store boxes (ADR 0120 §4): one reference pipeline per engine (`datastores-pipeline.ts`) rendered by
 * `toDag` into `fixtures/<engine>.dag.json`, replayed against the REAL engine by `scripts/lowcode-dag-check.py`
 * (pydantic, `SchemaVisitor`, PySpark and Pandas). If `toDag` changes: regenerate the fixtures, then rerun the
 * script.
 */
describe('managed stores in low-code (ADR 0120)', () => {
  it.each(Object.keys(FIXTURES) as (keyof typeof FIXTURES)[])(
    'the %s pipeline is exactly the fixture replayed against the engine, and respects its schema',
    (engine) => {
      const graph = DATASTORE_PIPELINES[engine];
      const dag = toDag(engine, graph.nodes, graph.edges);
      expect(dag).toEqual(FIXTURES[engine]);
      expect(validateJsonSchema(dag, SCHEMA).join('\n')).toBe('');
    },
  );

  // Qdrant goes through a conversion (`cast`), which `fromDag` does not import yet (preparation box): the other
  // three pipelines only carry connector and export boxes.
  it.each(['neo4j', 'milvus', 'opensearch'] as const)('toDag(fromDag(%s)) gives the same DAG', (engine) => {
    const graph = fromDag(FIXTURES[engine]);
    expect(toDag(engine, graph.nodes, graph.edges)).toEqual(FIXTURES[engine]);
  });

  it('the connector only carries the id of a connection: no host, no secret', () => {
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

  it('each block describes all its parameters', () => {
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

describe('vector column type', () => {
  it('is declared in the structure of a store, not of a file', () => {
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

describe('explicit refusals, before the engine', () => {
  it('a connection that is not a UUID (a host, for example)', () => {
    const nodes = [
      node('src', 'readQdrant', {
        connection: 'qdrant.example:6333',
        collection: 'docs',
        structure: 'id:str',
      }),
    ];
    expect(reason(() => toDag('x', nodes, []))).toBe('src:badConnection');
  });

  it('a read without structure (the engine does not read the store schema)', () => {
    const nodes = [
      node('src', 'readMilvus', { connection: QDRANT_CONNECTION, collection: 'docs', structure: '' }),
    ];
    expect(reason(() => toDag('x', nodes, []))).toBe('src:missingStructure');
  });

  it('Milvus: 16,384 rows at most', () => {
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

  it('a vector write whose column is not a vector', () => {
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

  it('Neo4j: the merge key is not a property to set', () => {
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

  it('OpenSearch: upsert requires the id column', () => {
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

describe('project connection', () => {
  it('a Qdrant block accepts the managed connection of a Qdrant store, and keeps only its id', () => {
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
