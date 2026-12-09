---
title: Data and SQL
description: 'Buckets, layered catalog, Apache Iceberg tables on your S3, a SQL warehouse with Trino, and managed stores: graph, vectors, search.'
---

The principle fits in one sentence: **your files stay on your object storage**. graal Data Platform catalogs them and makes them queryable; it does not host them and does not
copy them elsewhere.

## Buckets and explorer

Each project has buckets on the S3-compatible storage you provide. The explorer serves the two
everyday gestures: dropping a dataset, and looking at what a run has just produced.

Jobs write there in **Parquet** by default. It is an open format, readable by Spark, Pandas, DuckDB
and Trino without conversion.

## Catalog: layers, databases, tables, fields

The catalog is organised in four levels:

1. **layer** — the refining stage (raw, cleaned, exposed, per your own convention);
2. **database** — the logical grouping inside a layer;
3. **table** — the dataset itself, backed by files in the bucket;
4. **field** — the columns, their type and their description.

It is not just a directory: it is what makes it possible to know **what you have** and **who may
touch it**, project by project. Knowledge of the data does not stay in the head of whoever dropped
it.

Rights are set per layer, per database and per table, with the same roles and assignments as the
rest of the platform (see [roles and permissions](/en/docs/data-platform/roles-and-permissions)).

## Apache Iceberg tables

Tables use the **Apache Iceberg** format, on your object storage: transactions, schema evolution
and time travel, in a format the whole ecosystem reads.

The Iceberg catalog is a **standard REST catalog**, backed by the Data Platform's PostgreSQL
database, with one namespace per tenant. Trino, Spark, Flink, Dask and PyIceberg all read it, by
table name. When a job writes a table, its fields appear in the catalog with no manual entry. The
details are in [The data catalog](/en/docs/data-platform/catalog).

### Read and write a table by name from a job

A job gets its tenant's `graal` Iceberg catalog with nothing to configure: no S3 path, no key, no
catalog address. The run carries a token valid for that run only, and storage access is signed by
the platform. The default schema is the tenant's.

```python
# Spark (spark job, PySpark)
df = spark.table("sales")
df.groupBy("region").count().writeTo("sales_by_region").append()
```

```python
# Python, notebook, Ray: the graal module is provided to the run
import graal
df = graal.read_table("sales")                   # pandas
graal.write_table(df, "sales_clean")             # creates the table on first call

# Dask: one partition per file, read by the workers
ddf = graal.read_table_dask("sales")
```

```java
// Flink: the catalog is provided to the run as SQL
tEnv.executeSql(Files.readString(Path.of(System.getenv("GRAAL_FLINK_CATALOG_SQL"))));
tEnv.useCatalog("graal");
tEnv.executeSql("SELECT count(*) FROM sales").print();
```

## SQL warehouse: Trino

The warehouse queries your tables in SQL with **Trino**: an engine **dedicated to your
organization**, which you instantiate on one of your infrastructures (a `trino` warehouse,
`POST /datawarehouses` with an `infrastructure_id`; without it, `501 feature_disabled`). A catalog table becomes queryable with no copy and no prior loading, and
Trino joins your Iceberg tables with your existing databases.

Queries run from the console's SQL editor, from a notebook, or from your BI tool through Trino's
standard **JDBC** access. Existing Hive-format Parquet or ORC tables are read on the same catalog.

### A query, through the API

```bash
curl -s -X POST "$GRAAL_API/datawarehouses/$WAREHOUSE_ID/queries" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.query+json' \
  -d '{"sql":"SELECT region, count(*) AS n FROM ventes GROUP BY region","limit":100}'
# → {"columns":[{"name":"region","type":"varchar"},{"name":"n","type":"bigint"}],
#    "rows":[["Bretagne",2],…],"truncated":false,"page":0,…}
```

The operation accepts **one read statement** only (`SELECT`, `WITH`, `VALUES`, `SHOW`, `DESCRIBE`,
`EXPLAIN` without `ANALYZE`); `limit` is the page size, `page` starts at 0 and `truncated` says more
rows follow. The full walkthrough, from a CSV file to the query, is in the guide
[Ingest a CSV and query it in SQL](/en/docs/data-platform/guides/csv-to-sql).

## Managed stores: graph, vectors, search

Next to the lakehouse, the platform deploys **managed non-SQL stores**, attached to a project:
**Neo4j** (graph), **Qdrant** and **Milvus** (vectors), **OpenSearch** (search). A store is created on
an infrastructure private to the tenant, with a replication bounded by the policy the platform
administrator sets; the project receives a **managed connection**, with no secret to copy, and
low-code jobs read and write there. A store stops and restarts on its volumes, and is also driven by
the MCP tools `list_datastores`, `create_datastore`, `scale_datastore`, `start_datastore` and
`stop_datastore`.

## Lineage

The catalog tells where each table comes from: lineage is followed **at column level**, from the
job that produced it to the sources it read. The site's [Lakehouse and SQL](/en/platform/lakehouse)
page also presents AI-generated dataset documentation.

## Go further

- [Ingest a CSV and query it in SQL](/en/docs/data-platform/guides/csv-to-sql) — the step-by-step guide
- [A Spark or PySpark job](/en/docs/data-platform/guides/spark-job)
- [Capabilities overview](/en/docs/data-platform/scope)
- [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows)
- [Machine learning](/en/docs/data-platform/ml)
