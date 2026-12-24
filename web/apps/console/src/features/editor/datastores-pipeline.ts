// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import type { GraalNode } from './graph-flow';
import { NODE_TYPES, type NodeParams, type NodeTypeId } from './node-types';

/**
 * The reference pipelines of the managed store boxes (ADR 0120 §4): one per engine, each in read AND
 * write. `toDag` renders them into `fixtures/{neo4j,qdrant,milvus,opensearch}.dag.json`, frozen by
 * `datastores.test.ts`, replayed against the REAL engine by `scripts/lowcode-dag-check.py` (pydantic,
 * `SchemaVisitor`, PySpark and Pandas, `ast.parse`; Polars and DuckDB refuse and say so).
 *
 * The connector only carries the id (UUID) of a project connection: no host, no secret. Shared by the
 * tests: it is not an application module.
 */
export const QDRANT_CONNECTION = '0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061';
export const NEO4J_CONNECTION = '7f3a2b10-4c5d-4e6f-8a9b-0c1d2e3f4a5b';
export const MILVUS_CONNECTION = '3c9d5e21-8b7a-4f60-9e1d-2a4b6c8d0e1f';
export const OPENSEARCH_CONNECTION = 'a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d';

type Spec = [string, NodeTypeId, NodeParams][];

const node = (id: string, nodeType: NodeTypeId, params: NodeParams, index: number): GraalNode => ({
  id,
  type: 'graal',
  position: { x: 80 + (index % 2) * 320, y: 80 + Math.floor(index / 2) * 150 },
  data: {
    label: id,
    nodeType,
    kind: NODE_TYPES[nodeType].kind,
    params: { ...NODE_TYPES[nodeType].defaults, ...params },
  },
});

function pipeline(spec: Spec, links: [string, string][]): { nodes: GraalNode[]; edges: Edge[] } {
  return {
    nodes: spec.map(([id, type, params], index) => node(id, type, params, index)),
    edges: links.map(([source, target]) => ({ id: `${source}-${target}`, source, target })),
  };
}

/** Neo4j: nodes read then merged by key (constraint created); relationships read then written. */
export const NEO4J_PIPELINE = pipeline(
  [
    [
      'people',
      'readNeo4j',
      {
        connection: NEO4J_CONNECTION,
        label: 'Person',
        properties: 'id, nom',
        limit: '5000',
        structure: 'id:int64, nom:str',
      },
    ],
    [
      'fusion',
      'writeNeo4j',
      {
        connection: NEO4J_CONNECTION,
        database: 'graph',
        label: 'Person',
        key: 'id',
        properties: 'nom',
        batchSize: '200',
        createConstraint: 'true',
      },
    ],
    [
      'links',
      'readNeo4j',
      {
        connection: NEO4J_CONNECTION,
        neo4jMode: 'relationships',
        relationship: 'CONNAIT',
        fromLabel: 'Person',
        fromKey: 'id',
        toLabel: 'Person',
        toKey: 'id',
        properties: 'since',
        structure: 'source:int64, target:int64, since:int64',
      },
    ],
    [
      'relations',
      'writeNeo4j',
      {
        connection: NEO4J_CONNECTION,
        neo4jMode: 'relationships',
        relationship: 'CONNAIT',
        fromLabel: 'Person',
        fromKey: 'id',
        toLabel: 'Person',
        toKey: 'id',
        properties: 'since',
      },
    ],
  ],
  [
    ['people', 'fusion'],
    ['links', 'relations'],
  ],
);

/** Qdrant: a CSV whose `emb` column becomes a vector, written; a collection read back (vectors, filter). */
export const QDRANT_PIPELINE = pipeline(
  [
    [
      'notices',
      'readS3',
      { path: 's3://lac/raw/notices.csv', format: 'csv', structure: 'id:str, titre:str, emb:str' },
    ],
    ['vectors', 'cast', { casts: 'emb:vector' }],
    [
      'indexer',
      'writeQdrant',
      {
        connection: QDRANT_CONNECTION,
        collection: 'docs',
        idColumn: 'id',
        vectorColumn: 'emb',
        dimension: '384',
        distance: 'Dot',
        replicationFactor: '2',
        writeMode: 'overwrite',
        payload: 'titre',
      },
    ],
    [
      'collection',
      'readQdrant',
      {
        connection: QDRANT_CONNECTION,
        collection: 'docs',
        withVectors: 'true',
        fields: 'titre, lang',
        condition: "lang == 'fr' and titre is not null",
        limit: '1000',
        structure: 'id:str, titre:str, lang:str, vector:vector',
      },
    ],
    ['export', 'writeParquet', { path: 's3://lac/curated/docs-fr', mode: 'overwrite' }],
  ],
  [
    ['notices', 'vectors'],
    ['vectors', 'indexer'],
    ['collection', 'export'],
  ],
);

/** Milvus: vectors read from a Qdrant, inserted (HNSW index, L2); a collection read back (at most 16,384). */
export const MILVUS_PIPELINE = pipeline(
  [
    [
      'source',
      'readQdrant',
      {
        connection: QDRANT_CONNECTION,
        collection: 'source',
        withVectors: 'true',
        vectorColumn: 'emb',
        structure: 'id:str, titre:str, emb:vector',
      },
    ],
    [
      'inserer',
      'writeMilvus',
      {
        connection: MILVUS_CONNECTION,
        collection: 'docs',
        idColumn: 'id',
        vectorColumn: 'emb',
        dimension: '3',
        metric: 'L2',
        vectorIndex: 'HNSW',
        writeMode: 'insert',
        batchSize: '500',
      },
    ],
    [
      'collection',
      'readMilvus',
      {
        connection: MILVUS_CONNECTION,
        collection: 'docs',
        fields: 'id, titre',
        condition: "titre != 'brouillon'",
        limit: '16384',
        structure: 'id:str, titre:str',
      },
    ],
    ['export', 'writeParquet', { path: 's3://lac/curated/docs-milvus', mode: 'overwrite' }],
  ],
  [
    ['source', 'inserer'],
    ['collection', 'export'],
  ],
);

/** OpenSearch: an index read (fields, filter, `_id`); vectors indexed as `knn_vector`, as upsert. */
export const OPENSEARCH_PIPELINE = pipeline(
  [
    [
      'documents',
      'readOpenSearch',
      {
        connection: OPENSEARCH_CONNECTION,
        indexName: 'docs',
        fields: 'titre, meta.lang',
        condition: "titre != 'brouillon'",
        idColumn: 'doc_id',
        structure: 'doc_id:str, titre:str',
      },
    ],
    ['export', 'writeParquet', { path: 's3://lac/curated/docs-opensearch', mode: 'overwrite' }],
    [
      'source',
      'readQdrant',
      {
        connection: QDRANT_CONNECTION,
        collection: 'source',
        withVectors: 'true',
        vectorColumn: 'emb',
        structure: 'id:str, titre:str, emb:vector',
      },
    ],
    [
      'indexer',
      'writeOpenSearch',
      {
        connection: OPENSEARCH_CONNECTION,
        indexName: 'docs-vectors',
        idColumn: 'id',
        writeMode: 'upsert',
        vectorColumn: 'emb',
        dimension: '3',
      },
    ],
  ],
  [
    ['documents', 'export'],
    ['source', 'indexer'],
  ],
);

export const DATASTORE_PIPELINES = {
  neo4j: NEO4J_PIPELINE,
  qdrant: QDRANT_PIPELINE,
  milvus: MILVUS_PIPELINE,
  opensearch: OPENSEARCH_PIPELINE,
} as const;
