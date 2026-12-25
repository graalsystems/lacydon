// SPDX-License-Identifier: Apache-2.0
/**
 * Identifier of a warehouse table, as `GET /datawarehouses/{id}/tables` names it:
 * - `catalog.schema.table` for a table of the lake on a dedicated Trino, whose session starts in another catalog;
 * - `schema.table` when the warehouse has no declared schema (managed PostgreSQL database: raw, staging, marts);
 * - the name alone otherwise.
 * Each leading `.` separates one of them, only a Trino engine has the catalog; the rest is the table, dots included.
 */
export type TableRef = { catalog?: string; schema?: string; table: string };

export function parseTableName(name: string, engine?: string): TableRef {
  const dot = name.indexOf('.');
  if (dot <= 0 || dot === name.length - 1) return { table: name };
  const first = name.slice(0, dot);
  const rest = name.slice(dot + 1);
  if (engine === 'trino' && rest.includes('.')) {
    const { schema, table } = parseTableName(rest);
    if (schema) return { catalog: first, schema, table };
  }
  return { schema: first, table: rest };
}

/** The parts of the name, in the order SQL writes them. */
export function nameParts(ref: TableRef): string[] {
  return [ref.catalog, ref.schema, ref.table].filter((part): part is string => Boolean(part));
}

/**
 * An identifier quoted according to the engine: backticks (MySQL, MariaDB), brackets (SQL Server), otherwise
 * double quotes.
 */
export function quoteIdentifier(identifier: string, engine: string | undefined): string {
  switch (engine) {
    case 'mysql':
    case 'mariadb':
      return `\`${identifier.replace(/`/gu, '``')}\``;
    case 'sqlserver':
      return `[${identifier.replace(/\]/gu, ']]')}]`;
    default:
      return `"${identifier.replace(/"/gu, '""')}"`;
  }
}

export function qualifiedName(ref: TableRef, engine: string | undefined): string {
  return nameParts(ref)
    .map((part) => quoteIdentifier(part, engine))
    .join('.');
}

/** `SELECT * FROM <catalog>.<schema>.<table> LIMIT 100`: the query that "Query" prefills. */
export function selectAllSql(ref: TableRef, engine: string | undefined, limit = 100): string {
  const from = qualifiedName(ref, engine);
  // SQL Server has no LIMIT: TOP.
  return engine === 'sqlserver'
    ? `SELECT TOP ${limit} * FROM ${from}`
    : `SELECT * FROM ${from} LIMIT ${limit}`;
}
