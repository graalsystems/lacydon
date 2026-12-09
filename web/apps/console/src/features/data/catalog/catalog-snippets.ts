// SPDX-License-Identifier: Apache-2.0
import type { ContractCatalogTable } from './catalog-api';

/**
 * Extraits de code « Copier un extrait » d'une table du catalogue — SEUL endroit qui connaît les
 * noms des moteurs et du module Python `graal`. Un nom qui change se corrige ici, et
 * `catalog-snippets.test.ts` fige le texte de chaque extrait.
 *
 * Sources (lecture, 2026-10-19, worktree `cat-moteurs`, en cours d'écriture) :
 *   - Spark : `templates/catalog.spark.sh.ftl` — le catalogue Spark s'appelle `graal`
 *     (`spark.sql.catalog.graal`), `spark.table("graal.<namespace>.<table>")` ;
 *   - Python : `templates/graal_catalog.py` — `graal.read_table`, `graal.read_table_dask`,
 *     `graal.load_table` (table pyiceberg, `scan().to_duckdb(...)`), noms `schema.table` acceptés ;
 *   - Trino : `qualified_name` de `Table1` (`iceberg.t_<locataire>.<table>`), rendu par le serveur.
 *
 * Les extraits ne valent que pour une table connue du moteur (`engine` renseigné) : une table
 * déclarée à la main n'a pas de nom côté moteur, l'écran le dit au lieu d'inventer un chemin.
 */

/** Nom du catalogue Iceberg des runs (Spark, Flink, PyIceberg) : `CATALOG_NAME` de `graal_catalog.py`. */
export const ENGINE_CATALOG = 'graal';
/** Lignes de l'aperçu prérempli dans l'éditeur SQL. */
export const QUERY_LIMIT = 100;

export const SNIPPET_KINDS = ['trino', 'spark', 'python', 'dask', 'duckdb', 'jdbc'] as const;
export type SnippetKind = (typeof SNIPPET_KINDS)[number];

/** Les noms d'une table vus des moteurs, ou `undefined` sans référence moteur. */
export type EngineNames = {
  /** `iceberg.t_energie_demo.conso` : ce qu'on tape dans Trino. */
  qualified: string;
  /** Catalogue Trino (`iceberg`). */
  trinoCatalog: string;
  /** Namespace Iceberg = schéma Trino (`t_energie_demo`). */
  namespace: string;
  table: string;
};

const SQL_IDENTIFIER = /^[a-z_][a-z0-9_]*$/u;

/** Un identifiant SQL entre guillemets doubles quand il n'est pas « simple » (tiret, majuscule…). */
const quoteIdentifier = (part: string) =>
  SQL_IDENTIFIER.test(part) ? part : `"${part.replace(/"/gu, '""')}"`;

/** Une chaîne Python entre guillemets doubles. */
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

/** La requête préremplie de « Requêter dans l'éditeur SQL ». */
export const selectStatement = (names: EngineNames, limit = QUERY_LIMIT) =>
  `SELECT * FROM ${names.qualified} LIMIT ${limit}`;

/** Le nom `schema.table` que le module `graal` résout dans le catalogue du locataire. */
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
      // Trino n'est pas exposé hors de la plateforme (analyse catalogue 2026-10-19, défaut 13) :
      // l'hôte reste à fournir, l'extrait ne l'invente pas.
      return [
        `jdbc:trino://<trino-host>:443/${names.trinoCatalog}/${names.namespace}?SSL=true`,
        '',
        `${selectStatement(names)};`,
      ].join('\n');
  }
}

/** Langage d'affichage d'un extrait (libellé du bloc de code). */
export const SNIPPET_LANGUAGE: Record<SnippetKind, 'sql' | 'python' | 'jdbc'> = {
  trino: 'sql',
  spark: 'python',
  python: 'python',
  dask: 'python',
  duckdb: 'python',
  jdbc: 'jdbc',
};

/** L'extrait « notebook » : celui qu'une cellule de session Python exécute tel quel. */
export const notebookSnippet = (names: EngineNames) => snippet('python', names);
