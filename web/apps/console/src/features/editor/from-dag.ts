// SPDX-License-Identifier: Apache-2.0
import type { Edge } from '@xyflow/react';
import type { GraalNode } from './graph-flow';
import { connectorNodeOf, fileFormatNodeOf } from './from-dag-connectors';
import { NODE_TYPES, type NodeParams, type NodeTypeId } from './node-types';

/**
 * L'inverse de `toDag` : un DAG du moteur low-code (`{id, tasks: [{id, type, dependency, params}]}`)
 * → les nœuds et arêtes du canevas, pour ouvrir dans l'éditeur le DAG que rend un gabarit
 * (`POST /renders/{name}/versions/{version}`, #54).
 *
 * Le canevas ne range que des paramètres TEXTE (`metadata.flow`, `NodeParams`) : chaque tâche est
 * réécrite dans la syntaxe que `toDag` relit (`code_insee_region:str, …`, `mean(consommation)`,
 * `eolien != 'ND' and …`, `s3://bucket/chemin`). `toDag(fromDag(dag))` rend donc le même DAG — c'est
 * ce que `from-dag.test.ts` vérifie sur les DAG de référence et sur les deux gabarits livrés.
 *
 * Couvert : les tâches des gabarits et du chemin de démo — `read` (fichier S3 ou local, CSV ou
 * Parquet), `filter`, `join`, `aggregation`, `write` (Parquet) — et, depuis le lot L07, les
 * connecteurs et `expect` (`from-dag-connectors.ts` : SQL, SFTP, HDFS, API REST, SAS et JSON sur S3
 * ou en local, Iceberg, CDC). Une autre tâche (préparation…) arrête l'import en la NOMMANT : on
 * n'ouvre pas un canevas à moitié faux.
 *
 * Les identifiants S3 ne passent jamais dans le canevas : ils sont des références
 * (`${AWS_ACCESS_KEY_ID}`…) que `toDag` remet d'office ; une valeur littérale est refusée.
 */
export type DagImportProblem =
  'notADag' | 'unsupportedTask' | 'badConnector' | 'literalCredentials' | 'badParams' | 'unknownDependency';

export class DagImportError extends Error {
  readonly taskId: string;
  readonly reason: DagImportProblem;
  readonly detail: string;
  constructor(taskId: string, reason: DagImportProblem, detail = '') {
    super(`${taskId}: ${reason}${detail ? ` (${detail})` : ''}`);
    this.name = 'DagImportError';
    this.taskId = taskId;
    this.reason = reason;
    this.detail = detail;
  }
}

type Json = Record<string, unknown>;
const asRecord = (value: unknown): Json =>
  typeof value === 'object' && value !== null && !Array.isArray(value) ? (value as Json) : {};
const asStrings = (value: unknown): string[] =>
  Array.isArray(value) ? value.filter((item): item is string => typeof item === 'string') : [];

const REFERENCES: Record<string, string> = {
  access_key: '${AWS_ACCESS_KEY_ID}',
  secret_key: '${AWS_SECRET_ACCESS_KEY}',
  endpoint: '${AWS_ENDPOINT_URL}',
};

/** `{type: 'file', connector, object}` → `s3://bucket/chemin` ou `/chemin`. */
function pathOf(taskId: string, params: Json): string {
  const connector = asRecord(params['connector']);
  const path = String(asRecord(params['object'])['path'] ?? '');
  if (connector['type'] === 'local') return path;
  if (connector['type'] !== 's3') throw new DagImportError(taskId, 'badConnector', String(connector['type']));
  const options = asRecord(connector['options']);
  for (const [key, reference] of Object.entries(REFERENCES))
    if (key in options && options[key] !== reference)
      throw new DagImportError(taskId, 'literalCredentials', key);
  const bucket = options['bucket'];
  if (typeof bucket !== 'string' || !bucket) throw new DagImportError(taskId, 'badConnector', 'bucket');
  return `s3://${bucket}/${path}`;
}

/** Une valeur de filtre, entre apostrophes (`unquote` les retire à la relecture). */
const quoted = (value: unknown) => `'${String(value)}'`;

const OPERATORS: Record<string, string> = {
  equal: '==',
  not_equal: '!=',
  greater: '>',
  greater_or_equal: '>=',
  less: '<',
  less_or_equal: '<=',
};

function clause(taskId: string, condition: Json): string {
  const type = String(condition['type'] ?? '');
  const left = condition['left'];
  if (typeof left !== 'string') throw new DagImportError(taskId, 'badParams', type);
  if (type === 'not_null') return `${left} is not null`;
  if (type === 'in') return `${left} in (${asStrings(condition['right']).map(quoted).join(', ')})`;
  if (type === 'like') return `${left} like ${quoted(condition['right'])}`;
  const operator = OPERATORS[type];
  if (!operator) throw new DagImportError(taskId, 'badParams', type);
  return `${left} ${operator} ${quoted(condition['right'])}`;
}

/** Un arbre de filtre (relationnels reliés par `and`) → la condition texte que relit `parseCondition`. */
export function conditionOf(taskId: string, params: Json): string {
  if (params['type'] === 'and')
    return (Array.isArray(params['conditions']) ? params['conditions'] : [])
      .map((item) => clause(taskId, asRecord(item)))
      .join(' and ');
  return clause(taskId, params);
}

function paramsOf(taskId: string, type: string, params: Json): { node: NodeTypeId; params: NodeParams } {
  const connector = connectorNodeOf(taskId, type, params);
  if (connector) return connector;
  // JSON et SAS sur S3 ou en local : leur boîte, le chemin lu comme celui des autres fichiers.
  const fileFormat =
    params['type'] === 'file' ? fileFormatNodeOf(type, asRecord(params['object'])) : undefined;
  if (fileFormat) {
    const structure = Array.isArray(params['structure'])
      ? params['structure']
          .map((column) => asRecord(column))
          .map((column) => `${String(column['name'])}:${String(column['type'])}`)
          .join(', ')
      : '';
    return {
      node: fileFormat.node,
      params: {
        path: pathOf(taskId, params),
        ...fileFormat.params,
        ...(type === 'read' ? { structure } : {}),
      },
    };
  }
  switch (type) {
    case 'read': {
      if (params['type'] !== 'file') throw new DagImportError(taskId, 'badConnector', String(params['type']));
      const object = asRecord(params['object']);
      const structure = Array.isArray(params['structure'])
        ? params['structure']
            .map((column) => asRecord(column))
            .map((column) => `${String(column['name'])}:${String(column['type'])}`)
            .join(', ')
        : '';
      return {
        node: 'readS3',
        params: {
          path: pathOf(taskId, params),
          format: object['type'] === 'parquet' ? 'parquet' : 'csv',
          structure,
        },
      };
    }
    case 'filter':
      return { node: 'filter', params: { condition: conditionOf(taskId, params) } };
    case 'join': {
      const columns = (Array.isArray(params['columns']) ? params['columns'] : []).map((item) => {
        const pair = asRecord(item);
        return pair['left'] === pair['right']
          ? String(pair['left'])
          : `${String(pair['left'])} = ${String(pair['right'])}`;
      });
      return {
        node: 'join',
        params: { on: columns.join(', '), how: String(params['join_type'] ?? 'inner') },
      };
    }
    case 'aggregation': {
      const aggregations = (Array.isArray(params['aggregations']) ? params['aggregations'] : []).flatMap(
        (item) => {
          const aggregation = asRecord(item);
          return asStrings(aggregation['columns']).map((name) => `${String(aggregation['type'])}(${name})`);
        },
      );
      return {
        node: 'aggregate',
        params: {
          groupBy: asStrings(params['group_columns']).join(', '),
          aggregations: aggregations.join(', '),
        },
      };
    }
    case 'write': {
      const object = asRecord(params['object']);
      if (params['type'] !== 'file' || object['type'] !== 'parquet')
        throw new DagImportError(
          taskId,
          'unsupportedTask',
          `write ${String(object['type'] ?? params['type'])}`,
        );
      return {
        node: 'writeParquet',
        params: {
          path: pathOf(taskId, params),
          partitionBy: asStrings(object['partition_by']).join(', '),
          mode: object['mode'] === 'append' ? 'append' : 'overwrite',
        },
      };
    }
    default:
      throw new DagImportError(taskId, 'unsupportedTask', type);
  }
}

/** Colonnes par profondeur : chaque tâche une colonne plus loin que sa dépendance la plus profonde. */
function depths(tasks: { id: string; dependency: string[] }[]): Map<string, number> {
  const result = new Map<string, number>();
  const visit = (id: string, trail: Set<string>): number => {
    const known = result.get(id);
    if (known !== undefined) return known;
    if (trail.has(id)) return 0; // cycle : le moteur le nommera à la vérification
    const task = tasks.find((item) => item.id === id);
    trail.add(id);
    const depth =
      task && task.dependency.length > 0
        ? 1 + Math.max(...task.dependency.map((dep) => visit(dep, trail)))
        : 0;
    trail.delete(id);
    result.set(id, depth);
    return depth;
  };
  tasks.forEach((task) => visit(task.id, new Set()));
  return result;
}

export const COLUMN_GAP = 300;
export const ROW_GAP = 150;

export function fromDag(dag: unknown): { nodes: GraalNode[]; edges: Edge[] } {
  const raw = asRecord(dag)['tasks'];
  if (!Array.isArray(raw) || raw.length === 0) throw new DagImportError('', 'notADag');
  const tasks = raw.map((item, index) => {
    const task = asRecord(item);
    const id = typeof task['id'] === 'string' && task['id'] ? task['id'] : `task_${index}`;
    return {
      id,
      type: String(task['type'] ?? ''),
      dependency: asStrings(task['dependency']),
      params: asRecord(task['params']),
    };
  });
  const ids = new Set(tasks.map((task) => task.id));
  for (const task of tasks) {
    const missing = task.dependency.find((dependency) => !ids.has(dependency));
    if (missing) throw new DagImportError(task.id, 'unknownDependency', missing);
  }
  const depth = depths(tasks);
  const rows = new Map<number, number>();
  const nodes = tasks.map((task): GraalNode => {
    const { node, params } = paramsOf(task.id, task.type, task.params);
    const column = depth.get(task.id) ?? 0;
    const row = rows.get(column) ?? 0;
    rows.set(column, row + 1);
    return {
      id: task.id,
      type: 'graal',
      position: { x: 80 + column * COLUMN_GAP, y: 80 + row * ROW_GAP },
      data: {
        label: task.id,
        nodeType: node,
        kind: NODE_TYPES[node].kind,
        params: { ...NODE_TYPES[node].defaults, ...params },
      },
    };
  });
  const edges = tasks.flatMap((task) =>
    task.dependency.map((dependency, index): Edge => ({
      id: `e-${dependency}-${task.id}-${index}`,
      source: dependency,
      target: task.id,
      type: 'smoothstep',
    })),
  );
  return { nodes, edges };
}
