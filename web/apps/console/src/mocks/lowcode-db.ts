// SPDX-License-Identifier: Apache-2.0
/**
 * The mock's low-code template gallery — a copy of the two templates SHIPPED with graal-api
 * (`backend/app/src/main/resources/lowcode/templates/<name>/<version>/{metadata,template}.json`,
 * 2026-10-06), plus a version 0.9.0 of `average-per-group-s3` (without partitioning) so that the
 * version choice has something to show. Rendering follows `LowCodeManager#fill`: it is done in
 * the JSON TREE — a whole `"{{ name }}"` value is replaced by the typed value (an array stays
 * an array), never by text substitution.
 */
export type TemplateParameter = {
  name: string;
  type: 'string' | 'integer' | 'number' | 'boolean' | 'array' | 'object';
  description?: string;
  example?: unknown;
};
export type MockTemplate = {
  name: string;
  version: string;
  description: string;
  parameters: TemplateParameter[];
  template: unknown;
};

const S3 = (bucket: string) => ({
  type: 's3',
  options: {
    bucket,
    access_key: '${AWS_ACCESS_KEY_ID}',
    secret_key: '${AWS_SECRET_ACCESS_KEY}',
    endpoint: '${AWS_ENDPOINT_URL}',
  },
});

const COMMON: TemplateParameter[] = [
  {
    name: 'bucket',
    type: 'string',
    description:
      'Bucket that holds the input and receives the output (its keys and endpoint come from the bucket, never from the DAG).',
    example: 'energie-demo',
  },
  {
    name: 'input_path',
    type: 'string',
    description: 'Prefix of the Parquet dataset to read.',
    example: 'raw/eco2mix/',
  },
  {
    name: 'structure',
    type: 'array',
    description:
      'Columns of the input, as [{"name": …, "type": …}] (types of the low-code engine: str, int32, int64, double, bool…).',
    example: [
      { name: 'code_insee_region', type: 'str' },
      { name: 'date', type: 'str' },
      { name: 'consommation', type: 'double' },
    ],
  },
];

const read = {
  id: 'read',
  type: 'read',
  dependency: [],
  params: {
    type: 'file',
    connector: S3('{{ bucket }}'),
    structure: '{{ structure }}',
    object: { type: 'parquet', path: '{{ input_path }}' },
  },
};

const FILTER: MockTemplate = {
  name: 'filter-parquet-s3',
  version: '1.0.0',
  description:
    'Read a Parquet dataset from a bucket, keep the rows where a column equals a value, write the result as Parquet in the same bucket.',
  parameters: [
    ...COMMON,
    {
      name: 'column',
      type: 'string',
      description: 'Column compared to the value.',
      example: 'code_insee_region',
    },
    { name: 'value', type: 'string', description: 'Value the column must equal.', example: '11' },
    {
      name: 'output_path',
      type: 'string',
      description: 'Prefix where the filtered dataset is written (overwritten).',
      example: 'curated/eco2mix_ile_de_france',
    },
  ],
  template: {
    id: 'filter-parquet-s3',
    tasks: [
      read,
      {
        id: 'filter',
        type: 'filter',
        dependency: ['read'],
        params: { type: 'and', conditions: [{ type: 'equal', left: '{{ column }}', right: '{{ value }}' }] },
      },
      {
        id: 'write',
        type: 'write',
        dependency: ['filter'],
        params: {
          type: 'file',
          connector: S3('{{ bucket }}'),
          object: { type: 'parquet', mode: 'overwrite', path: '{{ output_path }}' },
        },
      },
    ],
  },
};

const meanParameters: TemplateParameter[] = [
  ...COMMON,
  {
    name: 'group_column',
    type: 'string',
    description: 'Column whose values define the groups.',
    example: 'code_insee_region',
  },
  {
    name: 'measure_column',
    type: 'string',
    description: 'Numeric column averaged within each group.',
    example: 'consommation',
  },
  {
    name: 'output_path',
    type: 'string',
    description: 'Prefix where the aggregated dataset is written (overwritten).',
    example: 'curated/average_consumption_by_region',
  },
];

const meanTemplate = (partitioned: boolean) => ({
  id: 'average-per-group-s3',
  tasks: [
    read,
    {
      id: 'average',
      type: 'aggregation',
      dependency: ['read'],
      params: {
        group_columns: ['{{ group_column }}'],
        aggregations: [{ type: 'mean', columns: ['{{ measure_column }}'] }],
      },
    },
    {
      id: 'write',
      type: 'write',
      dependency: ['average'],
      params: {
        type: 'file',
        connector: S3('{{ bucket }}'),
        object: {
          type: 'parquet',
          mode: 'overwrite',
          ...(partitioned ? { partition_by: ['{{ group_column }}'] } : {}),
          path: '{{ output_path }}',
        },
      },
    },
  ],
});

const MEAN: MockTemplate = {
  name: 'average-per-group-s3',
  version: '1.0.0',
  description:
    'Read a Parquet dataset from a bucket, compute the mean of a measure for each value of a grouping column, write the result as Parquet partitioned by that column.',
  parameters: meanParameters,
  template: meanTemplate(true),
};

const MEAN_OLD: MockTemplate = {
  ...MEAN,
  version: '0.9.0',
  description:
    'Read a Parquet dataset from a bucket, compute the mean of a measure for each value of a grouping column, write the result as Parquet.',
  template: meanTemplate(false),
};

export const TEMPLATES: MockTemplate[] = [FILTER, MEAN_OLD, MEAN];

/** Order of the versions of `LowCodeManager.VERSIONS`: by numeric segments. */
export const compareVersions = (a: string, b: string) => {
  const left = a.split('.');
  const right = b.split('.');
  for (let index = 0; index < Math.max(left.length, right.length); index += 1) {
    const x = Number(left[index] ?? 0);
    const y = Number(right[index] ?? 0);
    if (x !== y) return x - y;
  }
  return 0;
};

const PLACEHOLDER = /^\{\{\s*([A-Za-z_][A-Za-z0-9_]*)\s*\}\}$/u;

const typeOk = (parameter: TemplateParameter, value: unknown) => {
  switch (parameter.type) {
    case 'string':
      return typeof value === 'string';
    case 'integer':
      return Number.isInteger(value);
    case 'number':
      return typeof value === 'number';
    case 'boolean':
      return typeof value === 'boolean';
    case 'array':
      return Array.isArray(value);
    case 'object':
      return typeof value === 'object' && value !== null && !Array.isArray(value);
  }
};

/** The rendering, or the reason for refusal (400 `TEMPLATE_INVALID_VALUES` in the backend). */
export function renderTemplate(
  template: MockTemplate,
  values: unknown,
): { dag: unknown } | { problem: string } {
  if (typeof values !== 'object' || values === null || Array.isArray(values))
    return { problem: 'the values must be an object' };
  const given = values as Record<string, unknown>;
  for (const parameter of template.parameters) {
    if (!(parameter.name in given)) return { problem: `missing value: ${parameter.name}` };
    if (!typeOk(parameter, given[parameter.name]))
      return { problem: `${parameter.name} must be of type ${parameter.type}` };
  }
  const unknown = Object.keys(given).find((key) => !template.parameters.some((p) => p.name === key));
  if (unknown) return { problem: `unknown value: ${unknown}` };
  const fill = (node: unknown): unknown => {
    if (typeof node === 'string') {
      const match = PLACEHOLDER.exec(node);
      return match ? given[match[1]!] : node;
    }
    if (Array.isArray(node)) return node.map(fill);
    if (typeof node === 'object' && node !== null)
      return Object.fromEntries(Object.entries(node).map(([key, value]) => [key, fill(value)]));
    return node;
  };
  return { dag: fill(template.template) };
}

type Task = { id?: unknown; type?: unknown; dependency?: unknown; params?: Record<string, unknown> };
type Column = { name: string; type: string };

/**
 * The report of the engine's `verify`: `[schema per task, frameworks]` (`full_dag_check`). The mock
 * computes an approximation of it for the template tasks; a read without `structure` or an
 * unknown column is refused with 400, like `SchemaVisitor`.
 */
export function verifyDag(dag: unknown): { report: unknown } | { problem: string } {
  const tasks = (dag as { tasks?: unknown } | null)?.tasks;
  if (!Array.isArray(tasks) || tasks.length === 0) return { problem: 'the DAG has no task' };
  const schemas: Record<string, Column[]> = {};
  for (const raw of tasks as Task[]) {
    const id = String(raw.id ?? '');
    const params = raw.params ?? {};
    const inputs = Array.isArray(raw.dependency) ? (raw.dependency as string[]) : [];
    const input = schemas[inputs[0] ?? ''] ?? [];
    switch (raw.type) {
      case 'read': {
        const structure = params['structure'];
        if (!Array.isArray(structure)) return { problem: `task ${id}: a read needs its structure` };
        schemas[id] = structure as Column[];
        break;
      }
      case 'aggregation': {
        const groups = (params['group_columns'] as string[] | undefined) ?? [];
        const aggregations =
          (params['aggregations'] as { type: string; columns: string[] }[] | undefined) ?? [];
        const missing = [...groups, ...aggregations.flatMap((item) => item.columns)].find(
          (name) => !input.some((column) => column.name === name),
        );
        if (missing) return { problem: `task ${id}: unknown column ${missing}` };
        schemas[id] = [
          ...input.filter((column) => groups.includes(column.name)),
          ...aggregations.flatMap((item) =>
            input
              .filter((column) => item.columns.includes(column.name))
              .map((column) => ({ name: `${item.type}_${column.name}`, type: column.type })),
          ),
        ];
        break;
      }
      case 'filter': {
        const lefts = (node: Record<string, unknown>): string[] =>
          Array.isArray(node['conditions'])
            ? (node['conditions'] as Record<string, unknown>[]).flatMap(lefts)
            : typeof node['left'] === 'string'
              ? [node['left']]
              : [];
        const missing = lefts(params).find((name) => !input.some((column) => column.name === name));
        if (missing) return { problem: `task ${id}: unknown column ${missing}` };
        schemas[id] = input;
        break;
      }
      default:
        schemas[id] = input;
    }
  }
  return { report: [schemas, ['pandas', 'pyspark']] };
}
