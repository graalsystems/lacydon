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
rest of the platform (see [roles and permissions](/en/docs/data-platform/roles-and-permissions) and
[rights in the catalog](/en/docs/data-platform/catalog)). Jobs and notebooks are the exception: they read the
whole lake or nothing, with the catalog read right on the organization.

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

The page of the warehouse in the console stops the engine, starts it again, and restarts it; a restart
cuts the queries in progress.

Queries run from the console's SQL editor, from a notebook, or from your BI tool through Trino's
standard **JDBC** access. Existing Hive-format Parquet or ORC tables are read on the same catalog.

### A query, through the API

```bash
curl -s -X POST "$GRAAL_API/datawarehouses/$WAREHOUSE_ID/queries" \
  -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" \
  -H 'Content-Type: application/vnd.graal.systems.v1.query+json' \
  -d '{"sql":"SELECT region, count(*) AS n FROM sales GROUP BY region","limit":100}'
# → {"columns":[{"name":"region","type":"varchar"},{"name":"n","type":"bigint"}],
#    "rows":[["Bretagne",2],…],"truncated":false,"page":0,…}
```

The operation accepts **one read statement** only (`SELECT`, `WITH`, `VALUES`, `SHOW`, `DESCRIBE`,
`EXPLAIN` without `ANALYZE`); `limit` is the page size, `page` starts at 0 and `truncated` says more
rows follow. With rights on some databases or tables only, a query runs when you can read every table
it names, written `iceberg.schema.table`; a refusal says which one stopped it. The full walkthrough, from a CSV file to the query, is in the guide
[Ingest a CSV and query it in SQL](/en/docs/data-platform/guides/csv-to-sql).

## External databases: encryption

A SQL warehouse or a data connection can point to a database you already run: PostgreSQL, MySQL,
MariaDB, SQL Server or Oracle. `ssl_mode` says how graal-api talks to it: `disable` (in clear),
`require` (encrypted, the certificate is not checked) or `verify` (encrypted, and the certificate and
the name of the server are checked).

**Database migrations.** A `database-migration` job follows `ssl_mode` for PostgreSQL, MySQL, MariaDB,
Synapse, DB2 and Oracle; without it, it connects as before. A job with `require` or `verify` against a
server without TLS worked until now, in clear: it now fails.

The Liquibase image of the platform carries the drivers of PostgreSQL and MariaDB (the latter also serves
MySQL) and no other. For Oracle, Synapse or DB2, name an image of your own that carries the driver, for
instance one built from the platform's with the driver's jar added to `/opt/liquibase/lib`: the setting is
`api.runtimeImages.liquibase` in the Helm values (`GRAAL_RUNTIME_IMAGE_LIQUIBASE`). SQL Server has no
database migration at all.

**Oracle.** Without `ssl_mode`, the connection is in clear. With `require` or `verify`, it goes to a
TCPS port of your listener, often 2484: give that port, the default stays 1521. If TLS cannot be had,
the connection fails: it never falls back to clear text. The database field is the service name.

A low-code flow in Pandas that said `require` or `verify` against a clear port worked until now, in
clear. It now fails: give it the TCPS port.

What it does not do:

- There is no field for a private certificate authority. `verify` uses the trust store of the Java
  runtime of graal-api.
- No client certificate, no Oracle wallet.
- A job (Sqoop, database migration, a job bound to the connection) checks the certificate with its own
  trust store, also when the connection says `require`: a job cannot skip the check. With a
  self-signed certificate it fails.
- A low-code flow says it differently: in PySpark `require` still checks the certificate, and in Pandas
  `verify` needs a host name, not an IP address.
- A job that receives the connection as variables must use them: `_JDBC_URL` says `tcps`, and
  `_SSLMODE` says what is expected. Over TLS, `_URL` starts with `tcps://` instead of `oracle://`, so
  that a client which would connect in clear cannot use it as it is.

## Databases added by a module

An add-on module can declare a kind of database. It then appears in the choices of a new data connection and,
if the kind allows it, of a new external SQL warehouse.

- The **JDBC driver** may not come with the platform. Put the jar in the directory named by
  `GRAAL_DATAWAREHOUSE_DRIVERS_DIR` (default `/opt/graal/drivers`) and restart. The console says when a driver is
  missing. The licence of the driver is between you and its publisher.
- The destination rules, the secrets and the permissions are the same as for the other databases. The platform may
  also need a network rule to reach the port of the database.
- A kind can be marked **not verified**: it was never tried on a real system.
- A **run** that binds such a connection receives its JDBC address, user and password, not the driver: the job brings
  the driver (its image, or a library and the classpath setting of Spark or Java).
- The **low-code editor** does not offer these connections.
- Read-only queries are sent as read-only, but some drivers treat that as a hint: give the account read rights only.
- If the module is removed, its connections and warehouses can still be listed, read and deleted, not used.

## Managed stores: graph, vectors, search

Next to the lakehouse, the platform deploys **managed non-SQL stores**, attached to a project:
**Neo4j** (graph), **Qdrant** and **Milvus** (vectors), **OpenSearch** and **Ecphoria** (search). A store is created on
an infrastructure private to the tenant, with a replication bounded by the policy the platform
administrator sets; the project receives a **managed connection**, with no secret to copy, and
low-code jobs read and write there. A store stops and restarts on its volumes, and is also driven by
the MCP tools `list_datastores`, `create_datastore`, `scale_datastore`, `start_datastore` and
`stop_datastore`.

### Ecphoria: a document memory with hybrid search

**Ecphoria** is a document index (lexical and vector search) in which every read is filtered by the document's permissions. An
external client, which queries on behalf of its users, reads with a `service`-role key. The engine is created like the others,
with these **options**:

| Option | Purpose | After creation |
|---|---|---|
| `embedding` (`provider`: `none`, `ollama`, `openai_compatible` or `local`; `model`, `dimension`, `url`) | who computes the vectors; `none`: lexical search only | **fixed** |
| `lexical_profile` (`default` or `multilingual`) | how terms are split | **fixed** |
| `client_keys` (`name`, `role`, `sha256`) | your clients' API keys, **declared by fingerprint** | editable (PATCH) |
| `external_clients` (`namespace`, `pod_labels`) | pods of another namespace admitted by the store's NetworkPolicy; pod labels are mandatory | editable (PATCH) |

The client draws its own key and declares only its fingerprint (`printf %s "$KEY" | sha256sum`): **the platform never holds an
external client's secret**. Accepted roles: `reader`, `writer`, `service`, `admin`. Changing `embedding` or `lexical_profile`
would make the index inconsistent: the platform answers 400 `DATASTORE_OPTIONS_IMMUTABLE`; create another store and re-import.
A PATCH of keys or clients restarts the pods once, only if the keys change. Replication: up to 5 replicas according to the policy (2 is
refused: no quorum), with no scale-up after creation.

**Binding to a job.** A connection of type `ecphoria`, created with the store, binds to a job of the same project
(`connection_bindings`). The binding's **role** is the access mode: `source` hands out the read-only key (the job identity needs
`/datastore/read`), `destination` the write key (`/datastore/edit`); the admin key is never handed out. The run receives
`<PREFIX>_BASE_URL`, `<PREFIX>_TENANT` (`default`), `<PREFIX>_API_KEY` and, only when the address is https,
`<PREFIX>_SSLROOTCERT`.

**Good to know.** The engine stays **unavailable** (creation refused with 501, `available: false` in the engine list) until the
operator has set its image. The store's address is plain **http** by default, protected by the NetworkPolicy and the keys; the
operator can enable TLS, proven by template rendering and by three nodes run outside a cluster. The store
has run on a cluster, with one then three replicas, written by a job bound as `destination` and read by a job bound as
`source`; TLS has not been enabled there yet. The pipeline that feeds it from Confluence and SharePoint is described in the guide
[A document corpus in an Ecphoria store](/en/docs/data-platform/guides/document-corpus).

## Lineage

The catalog tells where each table comes from: lineage is followed **at column level**, from the
job that produced it to the sources it read. The site's [Lakehouse and SQL](/en/platform/lakehouse)
page also presents AI-generated dataset documentation.

## Go further

- [Ingest a CSV and query it in SQL](/en/docs/data-platform/guides/csv-to-sql) — the step-by-step guide
- [A Spark or PySpark job](/en/docs/data-platform/guides/spark-job)
- [A document corpus in an Ecphoria store](/en/docs/data-platform/guides/document-corpus)
- [Capabilities overview](/en/docs/data-platform/scope)
- [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows)
- [Machine learning](/en/docs/data-platform/ml)
