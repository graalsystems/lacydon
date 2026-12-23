// SPDX-License-Identifier: Apache-2.0
import type { ContractCatalogTable } from './catalog-api';

/**
 * "Copy a snippet" code snippets of a catalog table — the ONLY place that knows the
 * names of the engines and of the Python module `graal`. A name that changes is fixed here, and
 * `catalog-snippets.test.ts` freezes the text of each snippet.
 *
 * Sources (read on 2026-10-19, `cat-engines` worktree, being written):
 *   - Spark: `templates/catalog.spark.sh.ftl` — the Spark catalog is called `graal`
 *     (`spark.sql.catalog.graal`), `spark.table("graal.<namespace>.<table>")`;
 *   - Python: `templates/graal_catalog.py` — `graal.read_table`, `graal.read_table_dask`,
 *     `graal.load_table` (pyiceberg table, `scan().to_duckdb(...)`), `schema.table` names accepted;
 *   - Trino: `qualified_name` of `Table1` (`iceberg.t_<tenant>.<table>`), returned by the server.
 *
 * The snippets only apply to a table known to the engine (`engine` filled in): a table
 * declared by hand has no engine-side name, the screen says so instead of inventing a path.
 */

/** Name of the runs' Iceberg catalog (Spark, Flink, PyIceberg): `CATALOG_NAME` of `graal_catalog.py`. */
export const ENGINE_CATALOG = 'graal';
/** Rows of the preview prefilled in the SQL editor. */
export const QUERY_LIMIT = 100;

export const SNIPPET_KINDS = ['trino', 'spark', 'python', 'dask', 'duckdb', 'jdbc'] as const;
export type SnippetKind = (typeof SNIPPET_KINDS)[number];

/** The names of a table as seen by the engines, or `undefined` without an engine reference. */
export type EngineNames = {
  /** `iceberg.t_energie_demo.conso`: what one types in Trino. */
  qualified: string;
  /** Catalogue Trino (`iceberg`). */
  trinoCatalog: string;
  /** Iceberg namespace = Trino schema (`t_energie_demo`). */
  namespace: string;
  table: string;
};

const SQL_IDENTIFIER = /^[a-z_][a-z0-9_]*$/u;

/** A SQL identifier in double quotes when it is not "simple" (hyphen, capital…). */
const quoteIdentifier = (part: string) =>
  SQL_IDENTIFIER.test(part) ? part : `"${part.replace(/"/gu, '""')}"`;

/** A Python string in double quotes. */
const pyString = (value: string) => JSON.stringify(value);

export function engineNames(table: ContractCatalogTable | undefined): EngineNames | undefined {
  const engine = table?.engine;
  if (!engine?.namespace || !engine.name) return undefined;
  const trinoCatalog = engine.catalog || 'iceberg';
  return {
    qualified:
      table?.qualified_name || [trinoCatalog, engine.namespace, engine.name].map(quoteIdentifier).join('.'),
    trinoCatalog,
    namespace: engine.namespace,
    table: engine.name,
  };
}

/** The prefilled query of "Query in the SQL editor". */
export const selectStatement = (names: EngineNames, limit = QUERY_LIMIT) =>
  `SELECT * FROM ${names.qualified} LIMIT ${limit}`;

/** The `schema.table` name that the `graal` module resolves in the tenant's catalog. */
const helperName = (names: EngineNames) => `${names.namespace}.${names.table}`;

export function snippet(kind: SnippetKind, names: EngineNames): string {
  switch (kind) {
    case 'trino':
      return `${selectStatement(names)};`;
    case 'spark':
      return [
        `df = spark.table(${pyString(`${ENGINE_CATALOG}.${names.namespace}.${names.table}`)})`,
        'df.show(20)',
      ].join('\n');
    case 'python':
      return ['import graal', '', `df = graal.read_table(${pyString(helperName(names))})`, 'df.head()'].join(
        '\n',
      );
    case 'dask':
      return [
        'import graal',
        '',
        `ddf = graal.read_table_dask(${pyString(helperName(names))})`,
        'ddf.head()',
      ].join('\n');
    case 'duckdb':
      return [
        'import graal',
        '',
        `con = graal.load_table(${pyString(helperName(names))}).scan().to_duckdb(table_name=${pyString(names.table)})`,
        `con.sql(${pyString(`SELECT * FROM ${quoteIdentifier(names.table)} LIMIT ${QUERY_LIMIT}`)}).show()`,
      ].join('\n');
    case 'jdbc':
      // Trino is not exposed outside the platform (catalog analysis 2026-10-19, defect 13):
      // the host remains to be provided, the snippet does not invent it.
      return [
        `jdbc:trino://<trino-host>:443/${names.trinoCatalog}/${names.namespace}?SSL=true`,
        '',
        `${selectStatement(names)};`,
      ].join('\n');
  }
}

/** Display language of a snippet (label of the code block). */
export const SNIPPET_LANGUAGE: Record<SnippetKind, 'sql' | 'python' | 'jdbc'> = {
  trino: 'sql',
  spark: 'python',
  python: 'python',
  dask: 'python',
  duckdb: 'python',
  jdbc: 'jdbc',
};

/** The "notebook" snippet: the one a Python session cell runs as is. */
export const notebookSnippet = (names: EngineNames) => snippet('python', names);
