// SPDX-License-Identifier: Apache-2.0
/**
 * Identifier of a warehouse table, as `GET /datawarehouses/{id}/tables` names it:
 * `schema.table` when the warehouse has no declared schema (managed PostgreSQL database: raw, staging,
 * marts), the name alone otherwise. The first `.` separates the schema; a name without a dot has no schema.
 */
export type TableRef = { schema?: string; table: string };

export function parseTableName(name: string): TableRef {
  const dot = name.indexOf('.');
  if (dot <= 0 || dot === name.length - 1) return { table: name };
  return { schema: name.slice(0, dot), table: name.slice(dot + 1) };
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
  const parts = ref.schema ? [ref.schema, ref.table] : [ref.table];
  return parts.map((part) => quoteIdentifier(part, engine)).join('.');
}

/** `SELECT * FROM <schema>.<table> LIMIT 100`: the query that "Query" prefills. */
export function selectAllSql(ref: TableRef, engine: string | undefined, limit = 100): string {
  const from = qualifiedName(ref, engine);
  // SQL Server has no LIMIT: TOP.
  return engine === 'sqlserver'
    ? `SELECT TOP ${limit} * FROM ${from}`
    : `SELECT * FROM ${from} LIMIT ${limit}`;
}
