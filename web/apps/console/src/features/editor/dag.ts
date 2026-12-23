// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import { connectorTask, isConnectorNode } from './connectors';
import type { GraalNode } from './graph-flow';
import { NODE_TYPES } from './node-types';
import { prepareTask } from './prepare';

/**
 * Conversion of the canvas (xyflow nodes, `metadata.flow`) into the **DAG of the low-code service**
 * (`lowcode/src/etl/dag/schemas/dag.py`: `{id, tasks: [{id, type, dependency, params}]}`).
 *
 * Why here and not in the backend: `POST /code?download&source=etl&destination=<language>`
 * (`code` module, `EtlInterpreter`) passes the file as is to the low-code service — it translates
 * nothing. A low-code job does the same: `LowCodeOptions.definition` (an object in the contract, a
 * `JsonNode` in the backend) is this DAG, copied by the `low-code.yaml.ftl` template to this same
 * `/code`. The legacy did the conversion in `low-code-ui`.
 *
 * Aligned with the engine's schema, re-read in `lowcode/src/etl/dag/` (2026-09-28):
 *   - task discriminant = `TaskType` (`schemas/enums.py`): **`aggregation`**, not `agg`.
 *     The console emitted `agg`: 422 `union_tag_invalid` on the demo DAG (review of 27/09);
 *   - each read carries its **`structure`** (`[{name, type}]`, `schemas/params.py#FileParams`):
 *     without it, `SchemaVisitor` (`visitors/visitor_schema.py`) fails on the join and
 *     the aggregation (`'NoneType' object is not iterable`, 400);
 *   - column types belong to **`SparkTypes`** (`visitors/enums.py`): `int32`,
 *     `int64`, `str`, `bool`, `double` — the PySpark/Pandas visitors do `SparkTypes(type)` and
 *     raise on any other value. We accept the usual names (`string`, `long`, `DoubleType`…)
 *     and map them to these five values.
 *
 * And what the engine does not check yet, but would break the generated code, is checked here,
 * naming the node:
 *   - task ids become variable names (`df_<id>`): `filter-2` would produce
 *     invalid Python, we map them to `[A-Za-z_][A-Za-z0-9_]*`;
 *   - columns are identifiers (`df.column` in the PySpark code);
 *   - the columns cited by a filter, a join or an aggregation exist in the propagated
 *     schema (same rule as `SchemaVisitor`, which would answer 422);
 *   - a filter value contains no apostrophe, backslash or line
 *     break: the engine inserts it between apostrophes **without escaping** (`schemas/operators.py`,
 *     review CW-03, workstream C2-b). To be removed when the engine escapes its literals.
 *
 * What is covered: the nodes of the demo path (act 3) — S3 read (csv/parquet), filter,
 * join, aggregation, Parquet write — and, since 2026-09-28, the preparation boxes
 * (`prepare.ts`: sort, deduplication, rename, drop, select, union, limit,
 * sample, computed column, cast, nulls, pivot, unpivot, window, explode, text,
 * date). Since lot L07 (2026-10-11), the engine's connectors and the quality checks
 * (`connectors.ts`, `quality.ts`): SQL read and write (five DBMSs, password as
 * `${secret:<id>}`), SFTP, HDFS, REST API, SAS, JSON, Iceberg, PostgreSQL CDC, `expect`.
 *
 * S3 credentials are never in the graph: the exported code carries environment
 * variables (`${AWS_ACCESS_KEY_ID}`…) — that is what makes it runnable outside graal.
 *
 * Proof against the real engine: `scripts/lowcode-dag-check.py` on `fixtures/*.dag.json`.
 */
export type DagProblem =
  | 'unsupportedNode'
  | 'badCondition'
  | 'badJoin'
  | 'badAggregation'
  | 'badPath'
  | 'badStructure'
  | 'badColumn'
  | 'badLiteral'
  | 'missingStructure'
  | 'unknownColumn'
  | 'missingInput'
  | 'tooManyInputs'
  // Preparation nodes (2026-09-28)
  | 'badNumber'
  | 'badOrder'
  | 'badExpression'
  | 'badValue'
  | 'missingParam'
  | 'badType'
  | 'badUnion'
  // Connectors and quality checks (lot L07, 2026-10-11)
  | 'badHost'
  | 'badPort'
  | 'badSecret'
  | 'badHostKey'
  | 'badIdentifier'
  | 'badUrl'
  | 'badQuery'
  | 'badCheck'
  | 'badSetting'
  // Lot "functions" (2026-10-27)
  | 'badPattern'
  | 'badBins'
  // Managed stores (ADR 0120): the connection id is not a UUID.
  | 'badConnection';

export class DagConversionError extends Error {
  readonly nodeId: string;
  readonly reason: DagProblem;
  /** What is at fault, when it is worth naming (a column, a type). */
  readonly detail: string;
  constructor(nodeId: string, reason: DagProblem, detail = '') {
    super(`${nodeId}: ${reason}${detail ? ` (${detail})` : ''}`);
    this.name = 'DagConversionError';
    this.nodeId = nodeId;
    this.reason = reason;
    this.detail = detail;
  }
}

/** The engine's `TaskType` (`schemas/enums.py`) — the values this converter emits. */
export type LowCodeTaskType =
  | 'read'
  | 'filter'
  | 'join'
  | 'aggregation'
  | 'write'
  | 'order'
  | 'distinct'
  | 'rename'
  | 'drop'
  | 'select'
  | 'union'
  | 'limit'
  | 'sample'
  | 'compute'
  | 'cast'
  | 'fill_null'
  | 'drop_null'
  | 'pivot'
  | 'unpivot'
  | 'window'
  | 'explode'
  | 'string'
  | 'date_part'
  | 'expect'
  | 'deduplicate'
  | 'regex'
  | 'date_parse'
  | 'bin';

/** The engine's `SparkTypes` (`visitors/enums.py`), by value. */
export const SPARK_TYPES = ['int32', 'int64', 'str', 'bool', 'double'] as const;
export type SparkType = (typeof SPARK_TYPES)[number];

/**
 * Column types of a `structure`: the `SparkTypes`, plus **`vector`** (ADR 0120 §4, 2026-11-14: fixed-dimension
 * list of float32, `etl/dag/schemas/column_types.py`). A vector is READ from a store (Qdrant, Milvus,
 * OpenSearch) or obtained by a cast; a file or SQL database read carries none (the file visitors
 * only know the `SparkTypes`): `parseStructure` rejects it without `{ vector: true }`.
 */
export const COLUMN_TYPES = [...SPARK_TYPES, 'vector'] as const;
export type ColumnType = (typeof COLUMN_TYPES)[number];

export type LowCodeColumn = { name: string; type: ColumnType };

export type LowCodeTask = {
  id: string;
  type: LowCodeTaskType;
  dependency: string[];
  params: Record<string, unknown>;
};
export type LowCodeDag = { id: string; tasks: LowCodeTask[] };

/**
 * Usual names → `SparkTypes`. Dates and timestamps have no type in the engine: they are read
 * as `str`, which the console says in the field help rather than converting them silently.
 */
const TYPE_ALIASES: Record<string, SparkType> = {
  str: 'str',
  string: 'str',
  stringtype: 'str',
  text: 'str',
  varchar: 'str',
  int32: 'int32',
  int: 'int32',
  integer: 'int32',
  integertype: 'int32',
  int64: 'int64',
  long: 'int64',
  bigint: 'int64',
  longtype: 'int64',
  double: 'double',
  float: 'double',
  float64: 'double',
  doubletype: 'double',
  bool: 'bool',
  boolean: 'bool',
  booleantype: 'bool',
};

export const toSparkType = (value: string): SparkType | undefined => TYPE_ALIASES[value.trim().toLowerCase()];

/** A column type, `vector` included (alias: `embedding`). */
export const toColumnType = (value: string): ColumnType | undefined => {
  const name = value.trim().toLowerCase();
  return name === 'vector' || name === 'embedding' ? 'vector' : toSparkType(name);
};

const S3_CREDENTIALS = {
  access_key: '${AWS_ACCESS_KEY_ID}',
  secret_key: '${AWS_SECRET_ACCESS_KEY}',
  endpoint: '${AWS_ENDPOINT_URL}',
} as const;

/** A column is an identifier (`df.column` in the PySpark code) — Unicode letters allowed. */
const COLUMN = /^[\p{L}_][\p{L}\p{N}_]*$/u;
/** What the engine inserts between apostrophes without escaping (see the header). */
const UNSAFE_LITERAL = /['\\\n\r]/u;

export const list = (value: string | undefined): string[] =>
  (value ?? '')
    .split(',')
    .map((item) => item.trim())
    .filter(Boolean);

export const unquote = (value: string): string => value.trim().replace(/^(['"])(.*)\1$/u, '$2');

export function column(nodeId: string, name: string): string {
  if (!COLUMN.test(name)) throw new DagConversionError(nodeId, 'badColumn', name);
  return name;
}

function literal(nodeId: string, value: string): string {
  if (UNSAFE_LITERAL.test(value)) throw new DagConversionError(nodeId, 'badLiteral', value);
  return value;
}

/**
 * `code_insee_region:str, consommation:double` → `[{name, type}]` in `SparkTypes` format; `emb:vector` only
 * with `{ vector: true }` (read from a vector or search store, ADR 0120).
 */
export function parseStructure(
  nodeId: string,
  value: string | undefined,
  options: { vector?: boolean } = {},
): LowCodeColumn[] | undefined {
  const pairs = list(value);
  if (pairs.length === 0) return undefined;
  const seen = new Set<string>();
  return pairs.map((pair) => {
    const [rawName, rawType, ...rest] = pair.split(':').map((part) => part.trim());
    if (!rawName || !rawType || rest.length > 0) throw new DagConversionError(nodeId, 'badStructure', pair);
    const name = column(nodeId, rawName);
    const type = options.vector ? toColumnType(rawType) : toSparkType(rawType);
    if (!type) throw new DagConversionError(nodeId, 'badStructure', rawType);
    if (seen.has(name)) throw new DagConversionError(nodeId, 'badStructure', name);
    seen.add(name);
    return { name, type };
  });
}

export function fileParams(
  nodeId: string,
  path: string | undefined,
  object: Record<string, unknown>,
  structure?: LowCodeColumn[],
) {
  const value = (path ?? '').trim();
  const shape = structure ? { structure } : {};
  const s3 = /^s3a?:\/\/([^/]+)\/(.+)$/u.exec(value);
  if (s3) {
    return {
      type: 'file',
      connector: { type: 's3', options: { bucket: s3[1], ...S3_CREDENTIALS } },
      ...shape,
      object: { ...object, path: s3[2] },
    };
  }
  if (value.startsWith('/'))
    return { type: 'file', connector: { type: 'local' }, ...shape, object: { ...object, path: value } };
  throw new DagConversionError(nodeId, 'badPath', value);
}

/** `eolien != 'ND' and libelle_region == 'Bretagne'` → relational filters of the low-code engine. */
const RELATIONAL: [RegExp, string][] = [
  [/^(.+?)\s+is\s+not\s+null$/iu, 'not_null'],
  [/^(.+?)\s+in\s*\((.+)\)$/iu, 'in'],
  [/^(.+?)\s+like\s+(.+)$/iu, 'like'],
  [/^(.+?)\s*>=\s*(.+)$/u, 'greater_or_equal'],
  [/^(.+?)\s*<=\s*(.+)$/u, 'less_or_equal'],
  [/^(.+?)\s*!=\s*(.+)$/u, 'not_equal'],
  [/^(.+?)\s*==?\s*(.+)$/u, 'equal'],
  [/^(.+?)\s*>\s*(.+)$/u, 'greater'],
  [/^(.+?)\s*<\s*(.+)$/u, 'less'],
];

/** A quoted value may contain "and": we only split outside quotes. */
function clausesOf(condition: string): string[] {
  const clauses: string[] = [];
  let current = '';
  let quote: string | null = null;
  const words = condition.split(/(\s+and\s+)/iu);
  for (const word of words) {
    if (quote === null && /^\s+and\s+$/iu.test(word)) {
      clauses.push(current);
      current = '';
      continue;
    }
    current += word;
    for (const char of word) {
      if (quote === null && (char === "'" || char === '"')) quote = char;
      else if (char === quote) quote = null;
    }
  }
  clauses.push(current);
  return clauses.map((clause) => clause.trim()).filter(Boolean);
}

export function parseCondition(nodeId: string, condition: string | undefined): Record<string, unknown> {
  const clauses = clausesOf(condition ?? '');
  if (clauses.length === 0) throw new DagConversionError(nodeId, 'badCondition');
  const conditions = clauses.map((clause) => {
    for (const [pattern, type] of RELATIONAL) {
      const match = pattern.exec(clause);
      if (!match) continue;
      const left = unquote(match[1] ?? '');
      if (!left) break;
      column(nodeId, left);
      if (type === 'not_null') return { type, left };
      const right = match[2] ?? '';
      if (type === 'in')
        return { type, left, right: list(right).map((item) => literal(nodeId, unquote(item))) };
      return { type, left, right: literal(nodeId, unquote(right)) };
    }
    throw new DagConversionError(nodeId, 'badCondition', clause);
  });
  return conditions.length === 1 ? conditions[0]! : { type: 'and', conditions };
}

/** `code_insee_region, date` ou `a = b, c = d` → `[{left, right}]`. */
function joinColumns(nodeId: string, on: string | undefined): { left: string; right: string }[] {
  const columns = list(on).map((pair) => {
    const [left, right] = pair.split('=').map((part) => part.trim());
    return { left: left ?? '', right: right || (left ?? '') };
  });
  if (columns.length === 0 || columns.some((item) => !item.left))
    throw new DagConversionError(nodeId, 'badJoin');
  for (const item of columns) {
    column(nodeId, item.left);
    column(nodeId, item.right);
  }
  return columns;
}

/** The engine's `AggregationType`, and the synonyms the console accepts. */
const AGGREGATIONS: Record<string, string> = {
  count: 'count',
  sum: 'sum',
  min: 'min',
  max: 'max',
  mean: 'mean',
  avg: 'mean',
};

/** `mean(consommation), sum(eolien)` → `[{type: 'mean', columns: ['consommation']}, …]`. */
function aggregations(nodeId: string, value: string | undefined): { type: string; columns: string[] }[] {
  const items = (value ?? '')
    .split(/,(?![^(]*\))/u)
    .map((item) => item.trim())
    .filter(Boolean)
    .map((item) => {
      const match = /^(\w+)\s*\(\s*([^)]+?)\s*\)$/u.exec(item);
      const type = match ? AGGREGATIONS[(match[1] ?? '').toLowerCase()] : undefined;
      if (!match || !type) throw new DagConversionError(nodeId, 'badAggregation', item);
      return { type, columns: list(match[2]).map((name) => column(nodeId, name)) };
    });
  if (items.length === 0) throw new DagConversionError(nodeId, 'badAggregation');
  return items;
}

/** Topological order (Kahn): the low-code engine checks that each dependency precedes its task. */
function ordered(nodes: GraalNode[], edges: Edge[]): GraalNode[] {
  const ids = new Set(nodes.map((node) => node.id));
  const incoming = new Map(nodes.map((node) => [node.id, 0]));
  for (const edge of edges) {
    if (ids.has(edge.source) && ids.has(edge.target))
      incoming.set(edge.target, (incoming.get(edge.target) ?? 0) + 1);
  }
  const queue = nodes.filter((node) => (incoming.get(node.id) ?? 0) === 0);
  const result: GraalNode[] = [];
  const done = new Set<string>();
  while (queue.length > 0) {
    const node = queue.shift()!;
    result.push(node);
    done.add(node.id);
    for (const edge of edges) {
      if (edge.source !== node.id) continue;
      const next = (incoming.get(edge.target) ?? 0) - 1;
      incoming.set(edge.target, next);
      if (next === 0) {
        const target = nodes.find((candidate) => candidate.id === edge.target);
        if (target && !done.has(target.id)) queue.push(target);
      }
    }
  }
  // A cycle would leave nodes aside: we return them anyway, the low-code engine will reject the DAG naming the
  // cycle.
  return [...result, ...nodes.filter((node) => !done.has(node.id))];
}

/**
 * Task id → valid Python variable name (`df_<id>` in the generated code), unique.
 * `filter-2` → `filter_2`; an id starting with a digit is prefixed.
 */
export function taskIds(nodeIds: string[]): Map<string, string> {
  const taken = new Set<string>();
  const result = new Map<string, string>();
  for (const id of nodeIds) {
    let base = id.replace(/[^A-Za-z0-9_]/gu, '_');
    if (!/^[A-Za-z_]/u.test(base)) base = `t_${base}`;
    let candidate = base;
    let index = 2;
    while (taken.has(candidate)) candidate = `${base}_${index++}`;
    taken.add(candidate);
    result.set(id, candidate);
  }
  return result;
}

/** Propagated schema of a node: `undefined` = unknown (read without `structure`). */
export type Schema = LowCodeColumn[] | undefined;

export function requireColumns(nodeId: string, schema: Schema, names: string[]): LowCodeColumn[] {
  if (!schema) throw new DagConversionError(nodeId, 'missingStructure');
  const known = new Set(schema.map((item) => item.name));
  const missing = names.find((name) => !known.has(name));
  if (missing) throw new DagConversionError(nodeId, 'unknownColumn', missing);
  return schema;
}

export function toDag(graphName: string, nodes: GraalNode[], edges: Edge[]): LowCodeDag {
  const inputsOf = (id: string) => edges.filter((edge) => edge.target === id).map((edge) => edge.source);
  const sorted = ordered(nodes, edges);
  const ids = taskIds(sorted.map((node) => node.id));
  const idOf = (nodeId: string) => ids.get(nodeId) ?? nodeId;
  const schemas = new Map<string, Schema>();

  const tasks = sorted.map((node): LowCodeTask => {
    const params = node.data.params;
    const inputs = inputsOf(node.id);
    const single = (): string => {
      if (inputs.length === 0) throw new DagConversionError(node.id, 'missingInput');
      if (inputs.length > 1) throw new DagConversionError(node.id, 'tooManyInputs');
      return inputs[0]!;
    };
    const task = (type: LowCodeTaskType, dependency: string[], taskParams: Record<string, unknown>) => ({
      id: idOf(node.id),
      type,
      dependency: dependency.map(idOf),
      params: taskParams,
    });

    switch (node.data.nodeType) {
      case 'readS3': {
        const format = (params.format ?? 'csv').trim().toLowerCase() === 'parquet' ? 'parquet' : 'csv';
        const object = format === 'csv' ? { type: 'csv', header: true } : { type: 'parquet' };
        const structure = parseStructure(node.id, params.structure);
        schemas.set(node.id, structure);
        return task('read', [], fileParams(node.id, params.path, object, structure));
      }
      case 'filter': {
        const input = single();
        const condition = parseCondition(node.id, params.condition);
        const schema = schemas.get(input);
        if (schema) requireColumns(node.id, schema, leftColumns(condition));
        schemas.set(node.id, schema);
        return task('filter', [input], condition);
      }
      case 'join': {
        if (inputs.length < 2) throw new DagConversionError(node.id, 'missingInput');
        if (inputs.length > 2) throw new DagConversionError(node.id, 'tooManyInputs');
        const columns = joinColumns(node.id, params.on);
        const left = requireColumns(
          node.id,
          schemas.get(inputs[0]!),
          columns.map((item) => item.left),
        );
        const right = requireColumns(
          node.id,
          schemas.get(inputs[1]!),
          columns.map((item) => item.right),
        );
        // Same merge as `SchemaVisitor`: identical columns (name AND type) are only kept once.
        schemas.set(node.id, [
          ...left,
          ...right.filter(
            (item) => !left.some((other) => other.name === item.name && other.type === item.type),
          ),
        ]);
        return task('join', inputs, {
          join_type: (params.how ?? 'inner').trim().toLowerCase() || 'inner',
          columns,
        });
      }
      case 'aggregate': {
        const input = single();
        const groupColumns = list(params.groupBy).map((name) => column(node.id, name));
        const items = aggregations(node.id, params.aggregations);
        const schema = requireColumns(node.id, schemas.get(input), [
          ...groupColumns,
          ...items.flatMap((item) => item.columns),
        ]);
        // Same output schema as `SchemaVisitor`: groups, then `<function>_<column>`.
        schemas.set(node.id, [
          ...schema.filter((item) => groupColumns.includes(item.name)),
          ...items.flatMap((item) =>
            schema
              .filter((candidate) => item.columns.includes(candidate.name))
              .map((candidate) => ({ name: `${item.type}_${candidate.name}`, type: candidate.type })),
          ),
        ]);
        return task('aggregation', [input], { group_columns: groupColumns, aggregations: items });
      }
      case 'writeParquet': {
        const input = single();
        const partitionBy = list(params.partitionBy).map((name) => column(node.id, name));
        const schema = schemas.get(input);
        if (schema && partitionBy.length > 0) requireColumns(node.id, schema, partitionBy);
        schemas.set(node.id, schema);
        const mode = (params.mode ?? 'overwrite').trim().toLowerCase() === 'append' ? 'append' : 'overwrite';
        return task(
          'write',
          [input],
          fileParams(node.id, params.path, {
            type: 'parquet',
            mode,
            ...(partitionBy.length > 0 ? { partition_by: partitionBy } : {}),
          }),
        );
      }
      default: {
        // Connectors and quality checks (lot L07): `connectors.ts` returns the task and its schema.
        if (isConnectorNode(node.data.nodeType)) {
          const dependency = NODE_TYPES[node.data.nodeType].kind === 'source' ? [] : [single()];
          const built = connectorTask(
            node.id,
            node.data.nodeType,
            params,
            dependency[0] === undefined ? undefined : schemas.get(dependency[0]),
          );
          schemas.set(node.id, built.schema);
          return task(built.type, dependency, built.params);
        }
        // Preparation boxes: `prepare.ts` returns the task AND its output schema.
        const dependency = node.data.nodeType === 'union' ? inputs : [single()];
        if (node.data.nodeType === 'union' && inputs.length < 2)
          throw new DagConversionError(node.id, 'missingInput');
        const prepared = prepareTask(
          node.id,
          node.data.nodeType,
          params,
          dependency.map((input) => schemas.get(input)),
        );
        schemas.set(node.id, prepared.schema);
        return task(prepared.type, dependency, prepared.params);
      }
    }
  });
  return { id: graphName || 'pipeline', tasks };
}

/** Left-hand columns of a condition (nested filters under `and` included). */
function leftColumns(condition: Record<string, unknown>): string[] {
  if (Array.isArray(condition['conditions']))
    return (condition['conditions'] as Record<string, unknown>[]).flatMap(leftColumns);
  return typeof condition['left'] === 'string' ? [condition['left']] : [];
}
