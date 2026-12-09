// SPDX-License-Identifier: Apache-2.0
/**
 * Identifiant d'une table d'entrepôt, tel que `GET /datawarehouses/{id}/tables` le nomme :
 * `schéma.table` quand l'entrepôt n'a pas de schéma déclaré (base PostgreSQL gérée : raw, staging,
 * marts), le nom seul sinon. La première `.` sépare le schéma ; un nom sans point n'a pas de schéma.
 */
export type TableRef = { schema?: string; table: string };

export function parseTableName(name: string): TableRef {
  const dot = name.indexOf('.');
  if (dot <= 0 || dot === name.length - 1) return { table: name };
  return { schema: name.slice(0, dot), table: name.slice(dot + 1) };
}

/** Un identifiant cité selon le moteur : backticks (MySQL, MariaDB), crochets (SQL Server), sinon guillemets. */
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

/** `SELECT * FROM <schéma>.<table> LIMIT 100` : la requête que « Requêter » préremplit. */
export function selectAllSql(ref: TableRef, engine: string | undefined, limit = 100): string {
  const from = qualifiedName(ref, engine);
  // SQL Server n'a pas de LIMIT : TOP.
  return engine === 'sqlserver'
    ? `SELECT TOP ${limit} * FROM ${from}`
    : `SELECT * FROM ${from} LIMIT ${limit}`;
}
