---
title: The data catalog
description: An Iceberg catalog addressed by name in Spark, Flink, Dask and Python, a table page, governance, a glossary and MCP tools for agents.
---

The Data Platform catalog tells you **which data exists, who owns it and who may read it**. It is built on
the Apache Iceberg tables in your object storage: a table created by a job, by Trino or by another tool
appears in the catalog, and the catalog copies no data. Buckets, SQL and Iceberg are described in
[Data and SQL](/en/docs/data-platform/data-and-sql).

## One table, one name, every engine

Every job receives an Iceberg catalog named **`graal`**, already configured, whose namespace is your
organization's. A table is designated by its name, with no address, token or storage key in the code:

| Engine                      | Read a table                                               |
| --------------------------- | ---------------------------------------------------------- |
| Spark, local or distributed | `spark.table("sales")`                                     |
| Python, notebook jobs, dbt  | `graal.read_table("sales")`                                |
| Dask                        | `graal.read_table_dask("sales")` (read by the workers)     |
| Flink                       | `graal` catalog declared by a SQL file provided to the job |
| Ray                         | `graal.load_table("sales").scan().to_ray()`                |

The run token, which exists only for the duration of the run, opens the catalog; no storage key is placed in
the run's pods. Trino reads the same tables: what Spark writes, Trino reads back, and the other way round.

## The catalog follows Iceberg

The catalog synchronizes with the real Iceberg tables:

- at the end of every run, on demand (the "Resynchronize" button in the console or `synchronize_catalog`
  for an agent) and on a periodic schedule;
- a table created outside a job, for example by a Trino query, joins the catalog;
- a table removed from the engine is marked **dropped** and keeps its description, owner and tags if it comes
  back;
- columns, their types (nested ones included) and the name to use in Trino are kept up to date; the
  description, owner, tags, glossary terms and certification entered by your teams are never overwritten.

**Renames.** A renamed Iceberg table or column keeps its governance: the description, owner, tags, glossary
terms, classification and the rights given on the table follow the new name. A table is recognized by its
Iceberg identifier, a column by its field id, also when only the case of its name changes.

When the old name is used again, as when a table is replaced by renaming (dbt does it at each run), the
governance stays with the name, and the renamed table or column keeps its classifications. This holds for a
name the catalog still has, and for 24 hours after a rename; after that, the name is a new, empty one.
Whenever the synchronization runs, a rename does not remove a classification.

The limits:

- the catalog learns a new name at the next synchronization (end of a run, manual request, every 15 minutes
  by default); until then it does not know it;
- a copy (`CREATE TABLE AS`) is another table and inherits nothing;
- a table registered under two names, and tables published from a Hive metastore, are matched by name;
- the lineage already recorded keeps the former name.

## The table page

A table page has eight tabs:

| Tab        | What it shows                                                                            |
| ---------- | ---------------------------------------------------------------------------------------- |
| Overview   | description, owner, stewards, tags, certification, quality                               |
| Schema     | columns, types, classification and tags of each column                                   |
| Preview    | a few real rows, read by Trino **under your rights**                                     |
| Statistics | rows, files, size, partitioning; per column, nulls, minimum, maximum and distinct values |
| History    | the table's versions (snapshots): date, operation, volume changed                        |
| Lineage    | where the table comes from, down to the column                                           |
| Usage      | who queries the table                                                                    |
| Definition | location, format, Iceberg properties                                                     |

From the page, the console offers to open the table in the SQL editor or in a notebook, and to copy a code
snippet for Trino, Spark, Python, Dask, DuckDB or JDBC.

## Governance

- **Owner and stewards**: a person or a group from your directory.
- **Tags** on tables and columns.
- **Certification**: a table is certified or marked deprecated; the platform records who did it and when.
- **Column classification**: public, internal, confidential, sensitive or personal data.
- **Glossary**: business terms, attached to tables and columns, with the linked assets one click away.
- **Faceted search**: by layer, format, tag, owner, certification, quality, classification or column name.
  Results respect your rights: a table you cannot read appears neither in the list nor in the
  counts.

## Rights by layer, database and table

Catalog rights are given with the platform's roles (see
[roles and permissions](/en/docs/data-platform/roles-and-permissions)) on the whole organization, on a layer,
on a database or on a single table. A right on a table is the union of those four levels; nothing takes a
right away.

- Lists and searches show what you can read. A layer or a database appears when you can read it or something
  inside it.
- Editing or deleting a table takes the edit right on the table or above it; creating a table takes the right
  on its database or above.
- The owner of a layer can share the layer, one of its databases or one of its tables.
- In SQL, on your organization's dedicated warehouse, a query runs when you can read **every** table it names.
  Without the right on the whole organization, write tables as `iceberg.schema.table`: `SHOW TABLES` gives
  the three parts.
- Jobs, `CREATE TABLE AS`, Spark, Python, notebooks and low-code pipelines read the whole lake or nothing:
  they require the catalog read right on the organization.

Every change is recorded in the audit log.

Search also works through the API, with the same facets (`search`, `layer`, `format`, `tag`,
`owner`, `certification`, `quality`, `classification`, `column`):

```bash
# tables with a column classified as personal data, in the "expose" layer
curl -s "$GRAAL_API/tables?classification=pii&layer=expose&limit=50" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT"
```

Classification values: `public`, `internal`, `confidential`, `sensitive`, `pii` (personal data).

## For agents: the MCP server

Agents get ten more catalog tools, on top of `list_catalog`, `get_table`, `search_catalog` and
`set_table_description`: preview, statistics, version history, the glossary, and governance writes (owner,
tags, classification, certification, synchronization). An agent's path runs from search to query:
`search_catalog`, `get_table`, `preview_table`, then `query_sql` with the table's qualified name. See
[AI agents (MCP)](/en/docs/data-platform/mcp).

## A standard Iceberg REST catalog

The Iceberg catalog is a **standard REST catalog**, [Apache Polaris](https://polaris.apache.org/),
backed by the platform's PostgreSQL database. For each request it provides **storage credentials limited to
the table** concerned: there is no storage key shared between organizations. Rights by database and by table
are checked by the platform, in the catalog pages, the API and the SQL queries of the dedicated warehouse. An engine that speaks the Iceberg REST protocol connects to it with the same
table names.

## Going further

- [Ingest a CSV and query it in SQL](/en/docs/data-platform/guides/csv-to-sql) — a table created by a job, found in the catalog
- [Data and SQL](/en/docs/data-platform/data-and-sql)
- [AI agents (MCP)](/en/docs/data-platform/mcp)
- [Security and governance](/en/docs/data-platform/security)
