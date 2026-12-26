# Low-code Engine :computer:
## Aim

The **no-code/low-code engine** creates code from a DAG (Directed Acyclic Graph). This executable code is generated in different programming languages.

Here is the list of all available languages:
* Python :snake:
    - Pandas :panda_face:
    - PySpark :sparkles:
    - Apache Beam :bulb:
    - Dask :desktop_computer:
* Java Spark :coffee:
* Flink :chipmunk:

## Useful commands

Tooling: [`uv`](https://docs.astral.sh/uv/) (no more poetry). Python 3.13.

```bash
# install the dependencies (creates .venv)
uv sync

# run the service locally (http://127.0.0.1:8000, docs at /docs)
uv run python -m etl.run

# unit tests
uv run pytest tests/unit -q

# connector e2e (Docker, lot L07)
uv run --group e2e --group spark pytest tests/e2e_connectors -m connectors -v

# lint
uv run ruff check src tests

# one DAG -> a PySpark code archive
./query.bash
```

### With Docker

```bash
docker compose up --build
# or, without compose:
docker build -t graal-lowcode:dev .
docker run --rm -p 8000:8000 --read-only --tmpfs /tmp \
  graal-lowcode:dev
```

The image runs as **uid 10001**, read-only root filesystem,
base pinned by digest — it passes PodSecurity `restricted` without the chart
having to force anything.

### e2e tests

The e2e tests run the generated code in real containers (MinIO,
Postgres, Azurite, Spark/Flink/Beam runtimes). They require a Docker daemon and
the `e2e` dependency group:

```bash
uv sync --group e2e
uv run pytest tests/e2e -vs
```

They **were not replayed** during the J2 modernization (see IMPORT.md).

## API routes


### TASKS

| Type   | URI                            | Params                                                                | Description                                                                       |
|--------|--------------------------------|-----------------------------------------------------------------------|-----------------------------------------------------------------------------------|
| POST   | /tasks/actions                  | `request`                             | Perform an action with a Dag either verify or code. |
| GET    | /tasks/actions                    |            | Get Dag actions.                            |
| POST    | /tasks/{task_id}/metadata | `task_id`<br/> `Dag` <br/>  | Infer schema.                  |
| POST   | /code                          | `language`<br/> `Dag`                                                 | **DEPRECATED** — replaced by `POST /tasks/actions`. No internal caller; removal proposed in `IMPORT.md`. |


> The legacy `marketplace` (`/templates`, `/renders`, `/github/*`) and `sessions`
> (Zeppelin) routes were **removed** at J2: template gallery hidden
> and live preview outside the v1 scope. See `IMPORT.md` and
> `docs/adr/0009-lowcode-stateless-service.md`.

### Health & metrics

| Type | URI | Description |
|---|---|---|
| GET | `/` | Home page |
| GET | `/health` | List of probes |
| GET | `/health/liveness` | Liveness probe |
| GET | `/health/readiness` | Readiness probe |
| GET | `/metrics` | Prometheus metrics (prefix `low_code`) |

## Contract

The low-code engine expects a JSON file as input. Examples of such files can be found in [`/tests/e2e/resources/dags`](https://gitlab.com/principal11/team/-/tree/master/platform/application/low-code/tests/e2e/resources/dags). Below is a mock example of such contract. It consists of two main elements, a DAG `id` and a list of `tasks`. Each task is made up of an `id`, a `type` and `params` (task parameters). All tasks except `read` are depended on other tasks, so there is an additional attribute `dependency`. This attribute is a list, it contains only one value for all tasks except `join` as we want to join at least two data frames.

```json
{
  "id": "dag1",
  "tasks": [
    {
      "id": "task1",
      "type": "read",
      "params": {
        "type": "file",
        "object": {
          "header": true,
          "type": "csv",
          "path": "data_input"
        },
        "connector": {
          "type": "local"
        },
        "structure": [
            {
                "name": "id",
                "type": "int"
            },
            {
                "name": "column1",
                "type": "int"
            },
            {
                "name": "column2",
                "type": "str"
            },
            {
                "name": "column3",
                "type": "str"
            },
            {
                "name": "column4",
                "type": "int64"
            },
            {
                "name": "column5",
                "type": "str"
            },
        ]
      }
    },
    {
      "id": "task2",
      "type": "order",
      "dependency": ["task1"],
      "params": {
        "columns":[
          {
            "name": "column1",
            "direction": "asc"
          },
          {
            "name": "column2",
            "direction": "desc"
          }
        ]
      }
    },
    {
      "id": "task3",
      "type": "write",
      "dependency": ["task2"],
      "params": {
        "type": "file",
        "object": {
          "header": false,
          "type": "parquet",
          "path": "data_output"
        },
        "connector": {
          "type": "local"
        }
      }
    }
  ]
}


```
## Tasks (32 types, 2026-10-27; reading and writing managed data stores on 2026-11-14)

The `type` discriminant of each task picks its class in the discriminated union
(`src/etl/dag/schemas/dag.py`). The 12 historical types are in `schemas/tasks.py` and
`schemas/params.py`; the 14 preparation types added on 2026-09-28 and the 4 of the
"functions" lot (2026-10-27: `deduplicate`, `regex`, `date_parse`, `bin`) have their parameters in
`schemas/transforms.py`.

| `type` | Role | Inputs | Parameters (`params`) | Inferred output schema |
|---|---|---|---|---|
| `read` | read file (CSV, Parquet), SQL, model, REST API, Iceberg, CDC, managed data store (Neo4j, Qdrant, Milvus, OpenSearch) | 0 | `type`, `connector`, `object`, `structure` | `structure` |
| `write` | write file, SQL, model, Iceberg, managed data store | 1 | same | that of the input |
| `filter` | filter (13 operators, `and`/`or`/`not`) | 1 | the condition tree | unchanged |
| `order` | sort | 1 | `columns: [{name, direction}]` | unchanged |
| `join` | `inner`, `left`, `right`, `outer` join | 2 | `columns: [{left, right}]`, `join_type` | left + right |
| `rename` | rename a column | 1 | `old_name`, `new_name` | renamed column |
| `drop` | drop columns | 1 | `columns` | without them |
| `distinct` | deduplication | 1 | `columns` (optional: all) | unchanged |
| `aggregation` | `group by` + `count`/`sum`/`min`/`max`/`mean` | 1 | `group_columns`, `aggregations` | groups + `<function>_<column>` |
| `print` | show the first rows | 1 | `number_of_lines` | unchanged |
| `train_model` | random forest | 1 | `RandomForest` | unchanged |
| `predict_model` | prediction | 2 | — | that of the 2nd input |
| `select` | selection **and order** of columns | 1 | `columns` | these columns |
| `union` | union BY column NAME (`UNION ALL`, or `UNION` if `distinct`) | 2 to 16 | `distinct` | the 1st input (same names required) |
| `limit` | first n rows | 1 | `n` (0 to 10⁹) | unchanged |
| `sample` | Bernoulli sample | 1 | `fraction` ∈ ]0, 1], `seed` | unchanged |
| `compute` | computed column | 1 | `column`, `expression` (**tree**: `column`, `literal`, `add`/`subtract`/`multiply`/`divide`, 64 nodes at most) | + the column (`double` for a division) |
| `cast` | tolerant type conversion (unreadable → null) | 1 | `columns: [{name, type}]`, types `int32`/`int64`/`str`/`bool`/`double`, and `vector` (Pandas, PySpark) | converted types |
| `fill_null` | replace nulls | 1 | `values: {column: value}` (of the column's type) | unchanged |
| `drop_null` | drop null rows | 1 | `columns`, `how` (`any`/`all`) | unchanged |
| `pivot` | pivot by conditional aggregation | 1 | `index`, `pivot_column` (text), `value_column`, `aggregation`, `pivot_values` (explicit, ≤ 100) | `index` + one column per value |
| `unpivot` | unpivot (*melt*) | 1 | `id_columns`, `value_columns` (same type family), `variable_column`, `value_column` | ids + name + value |
| `window` | `row_number`, `rank`, `dense_rank`, `cumulative_sum`; since 2026-10-27 `lag`, `lead` (value `offset` rows before/after, default 1), `rolling_sum`, `rolling_mean` (frame of `size` rows up to the current row, partial at the start) | 1 | `function`, `partition_by`, `order_by`, `column` (running total, offset, rolling), `offset` (1 to 1,000), `size` (1 to 1,000), `output` | + `output` (`int32`; numeric; column type for `lag`/`lead`; `double` for `rolling_mean`) |
| `explode` | explode a text list into rows | 1 | `column`, `separator` (**literal**, never a regex) | unchanged |
| `string` | `upper`, `lower`, `trim` (spaces) | 1 | `column`, `operation`, `output` | + `output` (`str`) |
| `date_part` | `year`, `quarter`, `month`, `day` of a text ISO date | 1 | `column`, `part`, `output` | + `output` (`int32`, null if unreadable) |
| `expect` | quality checks (lot L07); pass-through | 1 | `checks`: `not_null`, `unique`, `between`, `regex`, `row_count`, `freshness`, `in_set`, each with `severity` `error`/`warning` | unchanged |
| `preview` | preview of the first rows (`GRAAL_PREVIEW` line); pass-through | 1 | `limit` (1 to 500, default 100) | unchanged |
| `deduplicate` | one row per key: the FIRST according to `order_by` (nulls last) — "the most recent per customer" | 1 | `keys`, `order_by: [{name, direction}]` (ordering columns outside the key) | unchanged |
| `regex` | `extract` (group `group` of the first match, 0 = whole; null otherwise) or `replace` (all, LITERAL text) | 1 | `column` (text), `operation`, `pattern` (portable subset, ≤ 256), `group` (0 to 9), `replacement` (without `\` or `$`), `output` | + `output` (`str`) |
| `date_parse` | dated text → ISO text `AAAA-MM-JJ[ HH:MM:SS]`; malformed or impossible (31/02): null | 1 | `column` (text), `format` (closed list: `DD/MM/YYYY`, `DD-MM-YYYY`, `DD.MM.YYYY`, `MM/DD/YYYY`, `YYYY-MM-DD`, `YYYYMMDD`, `DD/MM/YYYY HH:MM:SS`, `YYYY-MM-DD HH:MM:SS`, `YYYY-MM-DDTHH:MM:SS`), `output` | + `output` (`str`) |
| `bin` | binning: `labels[i]` for `edges[i] <= x < edges[i+1]`; out of bounds or null: null | 1 | `column` (number), `edges` (2 to 51, strictly increasing), `labels` (one per interval, unique), `output` | + `output` (`str`) |

### Task × language matrix

**OK** = visitor present. For the 14 preparation tasks, *OK* means **executed** on
a dataset and compared row by row (`tests/unit/dag/test_prep_execution.py`,
measured on 2026-09-28: Pandas, Dask, PySpark 4.2, Beam 2.76, Java Spark 3.3.1 and
Flink 1.17.0 on JDK 17). **Refusal** = explicit `UnsupportedTaskError`, raised by
`FrameworkVisitor` at verification (400, message `UnsupportedTaskError: task '<type>'
(<id>) is not supported by <language>: <reason>`); with no language requested, the language is
removed from the list of compatible frameworks. Never approximate code.

| `type` | pandas | pyspark | dask | beam | java | flink | polars | duckdb |
|---|---|---|---|---|---|---|---|---|
| `read`, `write`, `filter`, `join`, `rename`, `drop`, `distinct`, `aggregation`, `print` | OK | OK | OK | OK¹ | OK | OK² | OK⁵ | OK⁵ |
| `order` | OK | OK | OK | refused (historical) | OK | OK | OK | OK |
| `train_model`, `predict_model` | OK | OK | refused | refused | refused | refused | refused | refused |
| `select`, `union`, `sample`, `compute`, `cast`, `fill_null`, `drop_null`, `pivot`, `unpivot`, `string`, `date_part` | OK | OK | OK | OK | OK | OK | OK | OK | OK⁶ |
| `limit` | OK | OK | OK | **refused**: a PCollection has no order | OK | OK | OK | OK |
| `window` `row_number`, `cumulative_sum` | OK | OK | OK | **refused**: depends on row order | OK | OK | OK | OK |
| `window` `rank`, `dense_rank` | OK | OK | **refused**: no ordered grouped transformation | **refused** | OK | OK | OK | OK |
| `window` `lag`, `lead`, `rolling_sum`, `rolling_mean` (2026-10-27) | OK | OK | **refused** (same) | **refused** | OK | OK | OK | OK |
| `explode` | OK | OK | OK | OK | OK | **refused**: no "string → rows" function without a UDF | OK | OK |
| `deduplicate` (2026-10-27) | OK | OK | OK (`shuffle` by key) | **refused**: depends on order | OK | OK | OK | OK |
| `regex`, `date_parse`, `bin` (2026-10-27) | OK | OK | OK | OK | OK | OK | OK | OK |
| `expect`, `preview` (lot L07) | OK | OK | refused | refused | refused | refused | refused | refused |
| `read`/`write` SQL PostgreSQL | OK | OK | **refused** (422) | refused | OK | OK | refused | refused |
| `read`/`write` SQL MySQL, MariaDB, SQL Server, Oracle (lot L07) | OK³ | OK | **refused** (422) | refused | refused | refused | refused | refused |
| `azure`, `sftp`, `hdfs` connectors; `sas7bdat` (read), `json` formats (lot L07) | OK | OK⁴ | refused | refused | refused | refused | refused | refused |
| `http` (read), `cdc` (read) sources; `iceberg` (read, write) (lot L07) | OK | OK⁴ | refused | refused | refused | refused | refused | refused |
| `neo4j`, `qdrant`, `milvus`, `opensearch` managed data stores (read, write; ADR 0120, 2026-11-14) | OK⁷ | OK⁴ ⁷ | refused | refused | refused | refused | refused | refused |
| `cast` to `vector` (ADR 0120) | OK | OK | refused | refused | refused | refused | refused | refused |

¹ Beam: no SQL read. ² Flink: no Azure, no CSV with header on write.
³ Pandas + SQL Server: `ssl_mode` `require`/`verify` refused (python-tds requires pyOpenSSL, absent from
the image). **Oracle** `require`/`verify` go over `tcps`. In PySpark `require` still checks the certificate (the JDBC
options cannot skip it); in Pandas `verify` compares a DNS name only, so a host given as an IP address is
refused. ⁴ PySpark reads and writes SFTP, sas7bdat, REST API, Iceberg and CDC **through Pandas on the
driver** (`gr.spark_from_pandas` / `gr.spark_to_pandas`): modest volumes, a deliberate choice. HDFS and JSON
(outside SFTP) are Spark-native.
⁵ Polars, DuckDB: CSV and Parquet files, local or on S3; Azure, SFTP, HDFS, SQL, JSON, SAS,
REST API, Iceberg, CDC and models are refused BY NAME ("… is not generated for polars in
this version"). ⁶ DuckDB: two columns whose names differ only by case (`REGION`,
`region`) are refused (case-insensitive identifiers); Polars keeps them.
⁷ Managed data stores (ADR 0120): REST through the runtime module (`requests`, no driver); the DAG only
carries the id of the project connection. PySpark: through Pandas on the driver, as in ⁴.

### Polars and DuckDB exports (2026-10-27)

Two more export languages, chosen for what they bring outside graal:

| Language | Why | Archive | Execution |
|---|---|---|---|
| `polars` | the fastest single-node DataFrame of the Python ecosystem (Rust engine, Arrow columns): what Pandas would do, on a workstation or a small pod, without a cluster | `requirements.txt` (`polars>=1.30,<2`), `src/code.py`, `pyproject.toml` | `python src/code.py` |
| `duckdb` | the pipeline in **SQL** that can be re-read (analyst, auditor), replayed with the CLI alone, in a dialect close to the standard (a base for Trino or dbt) | `requirements.txt` (`duckdb>=1.1,<2`), `src/pipeline.sql`, `src/code.py` (FROZEN launcher), `pyproject.toml` | `python src/code.py`, or `duckdb < src/pipeline.sql` (local files) |

Ruled out, with their reason: **ANSI/Trino SQL** (no way to execute and compare without a Trino
server in the unit tests; the DuckDB SQL is its base), **dbt** (SQL models: will be
built on the DuckDB export, with `dbt-duckdb`).

- **The reference for meaning is Pandas**: `tests/unit/dag/test_export_languages.py` runs the Pandas
  archive and that of the export on the same CSV and compares the rows (filters of the 13 operators,
  joins of the four types, keys with the same name or not, duplicate columns `_x`/`_y`, aggregation, sort,
  renaming, dropping, deduplication, display, and every case of `prep_cases.py`).
- **DuckDB**: one temporary view `"df_<id>"` per task (the sample: a table, drawn once),
  one `COPY … TO` per write. Quoted identifiers (`codegen.sql_ident`), literals
  `codegen.ansi_str` / `sql_number`; the NUL character is refused (422). The literal of a filter is
  typed according to the column (otherwise DuckDB would convert the text column to integer and fail).
- **S3**: Polars reads the keys from the environment (`storage_options`, `os.environ[...]`); DuckDB
  has no key in the SQL: the launcher builds the secret at run time from the environment
  (doubled apostrophes) and loads `httpfs`, which must be installed outside the run (**not exercised**
  against a real S3 or MinIO).
- **Schemas known before generation** (`visitors/schema_hints.py`): replace a column in
  place, explode without changing the order, suffix a join like Pandas.
- **Accepted differences with Pandas**: a filter on a null value follows SQL logic (`NOT`, `!=`
  discard the null row, Pandas keeps it); `distinct` on columns keeps an arbitrary
  row in DuckDB (like Spark); for two rows of the same key tied on the ordering
  (`deduplicate`, windows): which comes first is not guaranteed outside Pandas and Polars.
- **Run in graal (2026-10-27)**: a low-code `polars` or `duckdb` job is launched in the
  `runtime-images/polars-duckdb` image (polars, duckdb, preinstalled `httpfs` extension: no
  download during a run). graal-api reads the image from `graal.runtime.images.polars-duckdb`
  (`GRAAL_RUNTIME_IMAGE_POLARS_DUCKDB`); empty, the launch answers **501
  `runtime-image/polars-duckdb`**. The DuckDB launcher reads `GRAAL_DUCKDB_EXTENSION_DIRECTORY` and switches off
  autoinstall; Polars reads S3 through `scan_csv`/`scan_parquet` (native client, without fsspec).

### Portable regular expressions and date formats (2026-10-27)

`src/etl/dag/portable.py`. A `regex` pattern has the same meaning in Python `re`, Java, Rust (Polars) and
RE2 (DuckDB): escapes limited to metacharacters and `\d`, `\t`, `\n`; refused (422):
`\w`, `\s`, `\b` (ASCII in Java and RE2, Unicode in Python), `(?…)` other than `(?:`,
backreferences, possessive quantifiers, POSIX classes, `[` or `&&`/`--`/`~~` inside a class, `{`
outside a quantifier, repetition beyond 1,000. Search (not full match), case
sensitive. The replacement is LITERAL (neither `\` nor `$`). A date format is checked by its
SHAPE (common regular expression) then by its date: a 31/02 gives null everywhere — Flink reads
the formatted date back (its `TO_TIMESTAMP` is lenient: 31/02 became 29/02, measured).

### JSON shapes of the lot L07 nodes (2026-10-10)

```jsonc
// SQL: closed url, port and schema_db optional, ssl_mode disable|require|verify, write mode
{"type": "sql", "connector": {"type": "sql"}, "object": {"type": "jdbc",
  "url": "oracle://db.example", "port": "1521", "db": "FREEPDB1", "schema_db": "VENTES",
  "table": "orders", "user": "graal", "password": "${secret:db-pass}", "ssl_mode": "require",
  "mode": "append"}}
// SFTP: host key mandatory, password XOR private_key
{"type": "file", "connector": {"type": "sftp", "options": {"host": "sftp.example", "port": 22,
  "username": "graal", "private_key": "${secret:sftp-key}",
  "host_key": "SHA256:nThbg6kXUpJWGl7E1IGOCspRomTxdCARLviKw6E5SY8"}},
 "object": {"type": "csv", "header": true, "path": "/upload/clients"}}
// HDFS (simple authentication)
{"type": "file", "connector": {"type": "hdfs", "options": {"namenode": "nn.example",
  "http_port": 9870, "rpc_port": 8020, "user": "graal"}},
 "object": {"type": "json", "path": "/data/clients", "lines": true}}
// sas7bdat (read only)
{"type": "file", "connector": {"type": "local"},
 "object": {"type": "sas7bdat", "path": "/data/enquete", "encoding": "latin-1"}}
// REST API (read)
{"type": "http", "connector": {"type": "http", "options": {"base_url": "https://api.example",
  "auth": {"type": "bearer", "token": "${secret:api-token}"}}},
 "object": {"path": "/v1/clients", "params": {"pays": "FR"}, "records_path": "data.items",
  "pagination": {"type": "cursor", "param": "after", "cursor_path": "meta.next"}, "max_pages": 100},
 "structure": [{"name": "id", "type": "int64"}]}
// Iceberg (read: object {"type": "iceberg"}; write: mode append|overwrite|merge)
{"type": "iceberg", "connector": {"type": "iceberg", "options": {"table": "clients"}},
 "object": {"type": "iceberg", "mode": "merge", "keys": ["id"]}}
// PostgreSQL CDC (bounded read, one table per task)
{"type": "cdc", "connector": {"type": "postgresql_cdc", "options": {"url": "postgresql://db.example",
  "port": 5432, "db": "base", "user": "cdc", "password": "${secret:cdc-pass}", "slot": "graal_clients",
  "publication": "graal_clients_pub", "table": "public.clients", "create": true}},
 "structure": [{"name": "id", "type": "int64"}, {"name": "nom", "type": "str"}]}
// Quality checks
{"id": "quality", "type": "expect", "dependency": ["read"], "params": {"checks": [
  {"check": "not_null", "column": "id"}, {"check": "unique", "columns": ["id"]},
  {"check": "between", "column": "price", "min": 0, "max": 1000, "severity": "warning"},
  {"check": "regex", "column": "cp", "pattern": "[0-9]{5}"}, {"check": "row_count", "min": 1},
  {"check": "freshness", "column": "maj", "max_age_seconds": 86400},
  {"check": "in_set", "column": "pays", "values": ["FR", "BE"]}]}}
// Preview
{"id": "preview", "type": "preview", "dependency": ["quality"], "params": {"limit": 100}}
```

Pagination: `{"type": "none"}`, `{"type": "page", "param", "start"?: 1, "size_param"?, "size"?}`,
`{"type": "offset", "param", "limit_param", "limit"}`, `{"type": "cursor", "param", "cursor_path"}`,
`{"type": "link"}`. Authentication: `none`, `bearer` (`token`), `basic` (`username`,
`password`), `header` (`header`, `token`). Log lines and lineage: `CLAUDE.md`, "Contract with
graal-api".

### Non-SQL managed data stores: JSON shapes (ADR 0120, 2026-11-14)

The connector carries ONLY the id (canonical UUID) of a project connection; any other field
(`host`, `port`, `user`, `password`, `api_key`…) is refused with 422. graal-api binds the connection to the
job (ADR 0109) and sets in the pod, with `<P>` = `LOWCODE_CONN_` + the UUID in CAPITALS WITHOUT dashes
(`codegen.connection_env_prefix`): `<P>_BASE_URL` (scheme included), `<P>_HOST`, `<P>_PORT`,
`<P>_USER` (empty if not applicable), `<P>_PASSWORD` (password, or Qdrant API key / Milvus token),
`<P>_SSLROOTCERT` (PEM under `/etc/graal-connections/`, passed as `verify=`; empty = system store).
`BASE_URL`, `USER` and `PASSWORD` are mandatory: a missing variable makes the run fail with
a message that names the connection. Names (label, relationship type, property, collection, index,
field, column) have a CLOSED shape; a filter is the operator tree of the `filter` task.

```jsonc
// Neo4j — node read (properties absent = all; limit absent = everything)
{"type": "neo4j", "connector": {"type": "neo4j", "options": {"connection": "0e1d3c4b-5a69-4788-9a0b-1c2d3e4f5061"}},
 "object": {"database": "neo4j", "mode": "nodes", "label": "Person", "properties": ["id", "nom"], "limit": 1000},
 "structure": [{"name": "id", "type": "int64"}, {"name": "nom", "type": "str"}]}
// Neo4j — relationship read: columns `source` (a.from_key), `target` (b.to_key), then the properties
{"type": "neo4j", "connector": {"type": "neo4j", "options": {"connection": "…"}},
 "object": {"mode": "relationships", "relationship": "CONNAIT", "from_label": "Person", "from_key": "id",
            "to_label": "Person", "to_key": "id", "properties": ["since"]}}
// Neo4j — node write: UNWIND $rows AS r MERGE (n:`Person` {`id`: r.key}) SET n += r.props
{"type": "neo4j", "connector": {"type": "neo4j", "options": {"connection": "…"}},
 "object": {"mode": "nodes", "label": "Person", "key": "id", "properties": ["nom"],
            "batch_size": 1000, "create_constraint": true}}
// Neo4j — relationship write: MATCH of both nodes (by from_key/to_key) then MERGE; a
// missing end: relationship ignored, warning on stderr
{"type": "neo4j", "connector": {"type": "neo4j", "options": {"connection": "…"}},
 "object": {"mode": "relationships", "relationship": "CONNAIT", "from_label": "Person", "from_key": "id",
            "to_label": "Person", "to_key": "id", "source_column": "source", "target_column": "target"}}
// Qdrant — read (scroll): columns `id_column`, the payload, then `vector_column`
{"type": "qdrant", "connector": {"type": "qdrant", "options": {"connection": "…"}},
 "object": {"collection": "docs", "with_vectors": true, "fields": ["titre", "lang"], "limit": 10000,
            "id_column": "id", "vector_column": "vector",
            "filter": {"type": "and", "conditions": [{"type": "equal", "left": "lang", "right": "fr"},
                                                     {"type": "greater_or_equal", "left": "annee", "right": "2020"}]}},
 "structure": [{"name": "id", "type": "int64"}, {"name": "titre", "type": "str"}, {"name": "vector", "type": "vector"}]}
// Qdrant — write: collection created if absent; id positive integer or UUID; api-key header
{"type": "qdrant", "connector": {"type": "qdrant", "options": {"connection": "…"}},
 "object": {"collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 384,
            "distance": "Cosine", "replication_factor": 2, "mode": "upsert", "payload": ["titre"], "batch_size": 256}}
// Milvus — read (entities/query, pages on the primary key: `key > last seen`): limit default 10,000,
// without a window ceiling (2026-11-19)
{"type": "milvus", "connector": {"type": "milvus", "options": {"connection": "…"}},
 "object": {"collection": "docs", "output_fields": ["id", "titre", "emb"], "limit": 10000,
            "filter": {"type": "in", "left": "lang", "right": ["fr", "en"]}}}
// Milvus — write: Int64 (integer ids) or VarChar(512) key, FloatVector, dynamic field for the
// rest, collection with "Strong" consistency, AUTOINDEX|HNSW index, mode upsert|insert|overwrite
{"type": "milvus", "connector": {"type": "milvus", "options": {"connection": "…"}},
 "object": {"collection": "docs", "id_column": "id", "vector_column": "emb", "dimension": 384,
            "metric": "COSINE", "index": "AUTOINDEX", "mode": "upsert", "batch_size": 500}}
// OpenSearch — read (_search, _id sort, search_after); optional id_column receives `_id`
{"type": "opensearch", "connector": {"type": "opensearch", "options": {"connection": "…"}},
 "object": {"index": "docs", "fields": ["titre", "meta.lang"], "id_column": "doc_id", "limit": 50000,
            "filter": {"type": "like", "left": "titre", "right": "sorgue"}}}
// OpenSearch — _bulk write: mode index|create|upsert (upsert requires id_column); index created if
// absent: strings as `keyword` (`ignore_above` 8,191: beyond, searchable through `.text` only)
// + sub-field `<field>.text`; knn_vector if vector_column + dimension
{"type": "opensearch", "connector": {"type": "opensearch", "options": {"connection": "…"}},
 "object": {"index": "docs", "id_column": "id", "mode": "upsert", "vector_column": "emb",
            "dimension": 384, "batch_size": 500}}
// Conversion to the `vector` type (JSON text "[0.1, 0.2]" or list; unreadable → null)
{"id": "vec", "type": "cast", "dependency": ["read"], "params": {"columns": [{"name": "emb", "type": "vector"}]}}
```

| Filter operator | Qdrant | Milvus (expression built at run time) | OpenSearch (`bool`) |
|---|---|---|---|
| `equal` / `not_equal` | `match.value` (decimal: closed `range`) / `must_not` | `==` / `!=` | `term` / `must_not term` (exact) |
| `less`, `less_or_equal`, `greater`, `greater_or_equal`, `between` | `range` (numbers only) | `<`, `<=`, `>`, `>=`, `(f >= a and f <= b)` | `range` |
| `in` | `match.any` | `f in [...]` | `terms` |
| `like` | `match.text` (substring without full-text index) | `f like "%v%"` (`%`, `_` and control characters refused with 422) | `wildcard *v*` (`*`, `?`, `\` escaped) |
| `not_null` | `must_not is_empty` | `f is not null` | `exists` |
| `and` / `or` / `not` | `must` / `should` / `must_not` | `and` / `or` / `not` | `filter` / `should` (≥ 1) / `must_not` |

Values: ASCII digits → integer, `-?\d+\.\d+` → decimal, otherwise text. The column type `vector`
(list of float32): `structure` of a data store or `cast` (Pandas, PySpark); elsewhere (structure of a
CSV, of an SQL read, Polars, DuckDB, Java, Flink) EXPLICIT 422 refusal. A vector write
(Qdrant, Milvus, OpenSearch with `vector_column`) requires the column to be of type `vector` when
the upstream schema is known (explicit 422 otherwise); without a schema, the run checks each row (dimension,
finite numbers). `POST /tasks/{id}/metadata` is refused (explicit 400): the engine does not have the connection.

### Running the generated code (proof)

```bash
uv run pytest tests/unit/dag/test_prep_execution.py              # Pandas, Dask, Polars, DuckDB
uv run pytest tests/unit/dag/test_export_languages.py            # Polars and DuckDB compared with Pandas
uv run --group spark pytest tests/unit/dag/test_prep_execution.py # + PySpark (java in the PATH)
uv run --with 'apache-beam[dataframe]' pytest tests/unit/dag/test_prep_execution.py  # + Beam
# Java Spark and Flink: runtime classpath (see the header of the poms)
mvn -q -f tests/unit/dag/java/classpath/spark/pom.xml dependency:build-classpath -Dmdep.outputFile=$PWD/.spark-classpath.txt
mvn -q -f tests/unit/dag/java/classpath/flink/pom.xml dependency:build-classpath -Dmdep.outputFile=$PWD/.flink-classpath.txt
GRAAL_LOWCODE_JDK=$HOME/.local/opt/jdk-17 \
GRAAL_LOWCODE_SPARK_CLASSPATH=$(cat .spark-classpath.txt) \
GRAAL_LOWCODE_FLINK_CLASSPATH=$(cat .flink-classpath.txt) \
  uv run pytest tests/unit/dag/test_prep_execution.py -k jvm
```

### Adding a task

1. Parameters in `schemas/transforms.py`, value in `TaskType` (`schemas/enums.py`),
   class in `schemas/tasks.py`, entry in the union of `schemas/dag.py`.
2. Output schema in `visitors/visitor_schema.py`, any refusals in
   `visitors/visitor_framework.py` (`self.unsupported(task, "<language>", "<reason>")`).
3. A `@dispatch` in each `languages/<language>/main_visitor.py` (Pandas, Dask and Beam
   share `languages/frames.py`). Every value goes through `codegen.py`.
4. A case in `tests/unit/dag/prep_cases.py` (DAG, schema, expected rows), and in
   `test_injection.py` for each user string.

A data store connector (ADR 0120) follows `schemas/datastores.py`: `DatastoreConnector` connector
(the connection id only), reader/writer objects `extra=forbid`, `read_py`/`write_py` which
emit the `gr.<engine>_read/_write` call through `codegen.py`, dispatch in both `io_visitor.py`
(PySpark: `pandas_route`), `DATASTORE_TYPES` (explicit refusal of the six other languages), REST functions
in `runtime/graal_runtime.py` (which REVALIDATES every name), cases in `test_injection.py`,
`test_datastores_generation.py`, `test_graal_runtime.py` (simulated server) and
`tests/e2e_connectors/test_datastores.py`.

## How to add a new visitor :new:

In order to add a new visitor, some steps should be completed. You can easily access to the different parts using the table of contents below.

1. [Go to Visitor structure section](#file-structure-for-the-new-visitor)
    * `{language}_aggregation_visitor.py`
    * `{language}_buffer.py`
    * `{language}_connector_visitor.py`
    * `{language}_filter_visitor.py`
    * `{language}_io_visitor.py`
    * `{language}_visitor.py`
2. [Go to Visitor Factory section](#visitor-factory)
3. [Go to Tests section](#testing-the-new-language)

For each visitor, each task must be defined according to the syntax of that language. Thus, we must override every method using the `@dispatch(TaskName)` decorator, since polymorphism is not supported in Python.


### File structure for the new visitor

First, add a folder in `/visitors/languages/{language}` where `language` represents the name of the language visitor to be implemented. This folder should contain the following files :
* `{language}_aggregation_visitor.py`
* `{language}_buffer.py`
* `{language}_connector_visitor.py`
* `{language}_filter_visitor.py`
* `{language}_io_visitor.py`
* `{language}_visitor.py`

The file `{language}_aggregation_visitor.py` defines all aggregates (count, min, mean, max, sum) for the visitor. Below is a mock example where the values `NewLanguageBuffer` and `NewLanguageAggregationVisitor` should be replaced with their corresponding value.
````python
import logging
from multipledispatch import dispatch

from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.visitors.data_objects import NewLanguageBuffer
from etl.dag.schemas.params import (
    MeanParams,
    MaxParams,
    MinParams,
    SumParams,
    CountParams,
)

logger = logging.getLogger(__name__)


class NewLanguageAggregationVisitor(AbstractVisitor):
    def __init__(self, task):
        self.buffer = NewLanguageBuffer()
        self.task = task

    @dispatch(MeanParams)
    def visit(self, aggregation: MeanParams):
        pass

    @dispatch(MinParams)
    def visit(self, aggregation: MinParams):
        pass

    @dispatch(MaxParams)
    def visit(self, aggregation: MaxParams):
        pass

    @dispatch(SumParams)
    def visit(self, aggregation: SumParams):
        pass

    @dispatch(CountParams)
    def visit(self, aggregation: CountParams):
        pass
````

Then, add a `{Language}Buffer` class. This class represents the way the code is separated into multiple files. All buffers contain at least three parts: `requirements` (packages to download), `modules` (packages to import into the code) and `logic` (code to execute). For some languages (mainly based on Java) some other elements are required such as the `session`.  Here is an [example with Pandas.](https://gitlab.com/principal11/team/-/blob/master/platform/application/low-code/src/etl/visitors/languages/pandas/pandas_buffer.py)

:warning: All languages based on Python need an additional method `get_python_configuration()` to be implemented. It represents the content of the `pyproject.toml` that will be created.


````python
from multipledispatch import dispatch
from dataclasses import dataclass, field

from etl.dag.visitors.utils import StringBuffer
from etl.dag.visitors.utils import VisitorBuffer
from etl.enums import Separator


# If the language is based on Python, the following method should be implemented.
def get_python_configuration(package: str, description: str, dependencies: list[str]):
    pass


@dataclass
class NewLanguageBuffer(VisitorBuffer):
    requirements: StringBuffer = field(
        # to be completed
    )
    modules: StringBuffer = field(
        # to be completed
    )
    logic: StringBuffer = field(
        # to be completed
    )
````

Then, in the `{language}_connector_visitor.py` file, set up to the connection to local and S3 buckets (if necessary). Here below, the values for `NewLanguageBuffer` and `NewLanguageAggregationVisitor` should again be replaced with the appropriate value.


````python
import logging
from multipledispatch import dispatch

from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.schemas.connectors import S3Connector, LocalConnector
from etl.dag.visitors.data_objects import NewLanguageBuffer

logger = logging.getLogger(__name__)


class NewLanguageConnectorVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = NewLanguageBuffer()

    @dispatch(S3Connector)
    def visit(self, connector):
        pass

    @dispatch(LocalConnector)
    def visit(self, connector):
        pass
````

All filter operators: greater than, less than, equal to, not, etc. are defined in `{language}_filter_visitor.py`. Same here, replace `NewLanguageFilterVisitor`by its name and implement all the filters for the given language.

````python
import logging
from multipledispatch import dispatch

from etl.dag.schemas.operators import (
    GreaterOrEqualThanFilter,
    LessOrEqualThanFilter,
    NotEqualFilter,
    NotNullFilter,
    LikeFilter,
    InFilter,
    NotFilter,
    BetweenFilter,
    AndFilter,
    OrFilter,
    GreaterThanFilter,
    LessThanFilter,
    EqualFilter,
)
from etl.dag.visitors.interfaces import IntVisitor

logger = logging.getLogger(__name__)


class NewLanguageFilterVisitor(IntVisitor):
    def __init__(self, dataframe_name: str):
        logger.info("Initializing NewLanguageFilterVisitor")
        self.df = f"df_{dataframe_name}"

    def filter(self, node, op: str, func: bool = False):
        pass

    @dispatch(AndFilter)
    def visit(self, node):
        pass

    @dispatch(OrFilter)
    def visit(self, node):
        pass

    @dispatch(NotFilter)
    def visit(self, node):
        pass

    @dispatch(GreaterThanFilter)
    def visit(self, node):
        pass

    @dispatch(GreaterOrEqualThanFilter)
    def visit(self, node):
        pass

    @dispatch(LessThanFilter)
    def visit(self, node):
        pass

    @dispatch(LessOrEqualThanFilter)
    def visit(self, node):
        pass

    @dispatch(EqualFilter)
    def visit(self, node):
        pass

    @dispatch(NotEqualFilter)
    def visit(self, node):
        pass

    @dispatch(NotNullFilter)
    def visit(self, node):
        pass

    @dispatch(LikeFilter)
    def visit(self, node):
        pass

    @dispatch(InFilter)
    def visit(self, node):
        pass

    @dispatch(BetweenFilter)
    def visit(self, node):
        pass
````

Next, in the `{language}_io_visitor.py` file specify how to read and write files for all file formats (`csv` and `parquet`). Same again, replace `NewLanguageIOVisitor` by a more relevant class name.

````python
import logging
from multipledispatch import dispatch

from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.schemas.params import CsvWriter, ParquetWriter, CsvReader, ParquetReader
from etl.dag.visitors.data_objects import NewLanguageBuffer
from etl.dag.visitors.utils import StringBuffer

logger = logging.getLogger(__name__)


class NewLanguageIOVisitor(AbstractVisitor):
    def __init__(self, task):
        self.buffer = NewLanguageBuffer()
        self.task = task

    @dispatch(CsvWriter)
    def visit(self, reader: CsvWriter):
        pass

    @dispatch(ParquetWriter)
    def visit(self, reader: ParquetWriter):
        pass

    @dispatch(CsvReader)
    def visit(self, reader: CsvReader):
        pass

    @dispatch(ParquetReader)
    def visit(self, reader: ParquetReader):
        pass
````


Finally, in the file `{language}_visitor.py` define all the other tasks such as `OrderBy` for sorting a dataframe, `Distinct` to delete duplicates and so on. This is the main visitor. Replace `NewLanguage` by it name in `NewLanguageBuffer`, `NewLanguageAggregationVisitor`, `NewLanguageConnectorVisitor`, `NewLanguageFilterVisitor` & `NewLanguageIOVisitor`. :warning: Be careful to replace the correct name in the package imports (instead of `new_language`).


````python
import logging
from multipledispatch import dispatch

from etl.dag.visitors.abstract_visitor import AbstractVisitor
from etl.dag.schemas.tasks import (
    FilterTask,
    OrderTask,
    JoinTask,
    RenameTask,
    DropTask,
    ReadTask,
    WriteTask,
    DistinctTask,
    AggTask,
)
from etl.dag.visitors.languages.new_language.new_language_buffer import NewLanguageBuffer
from etl.dag.visitors.languages.new_language.new_language_aggregation_visitor
    import NewLanguageAggregationVisitor
from etl.dag.visitors.languages.new_language.new_language_connector_visitor
    import NewLanguageConnectorVisitor
from etl.dag.visitors.languages.new_language.new_language_filter_visitor
    import NewLanguageFilterVisitor
from etl.dag.visitors.languages.new_language.new_language_io_visitor
    import NewLanguageIOVisitor

logger = logging.getLogger(__name__)


class NewLanguageVisitor(AbstractVisitor):
    def __init__(self):
        self.buffer = NewLanguageBuffer()

    def visit_io(self, task):
        visitor = NewLanguageIOVisitor(task=task)
        visitor.visit(task.params.object)
        self.buffer.append(visitor.buffer)

    def visit_connector(self, task):
        visitor = NewLanguageConnectorVisitor()
        visitor.visit(task.params.connector)
        self.buffer.append(visitor.buffer)

    @dispatch(ReadTask)
    def visit(self, task: ReadTask):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(WriteTask)
    def visit(self, task: WriteTask):
        self.visit_io(task=task)
        self.visit_connector(task=task)

    @dispatch(FilterTask)
    def visit(self, task: FilterTask):
        visitor = NewLanguageFilterVisitor(task.dependency[0])
        logger.info(task)
        filter_string = visitor.visit(task.params)

        # to be completed
        self.buffer.logic.append(
            f"{filter_string}"
        )

    @dispatch(AggTask)
    def visit(self, task: AggTask):
        visitor = NewLanguageAggregationVisitor(task=task)
        visitor.visit(task.params)
        self.buffer.append(visitor.buffer)

    @dispatch(OrderTask)
    def visit(self, task: OrderTask):
        pass

    @dispatch(RenameTask)
    def visit(self, task: RenameTask):
        pass

    @dispatch(DropTask)
    def visit(self, task: DropTask):
        pass

    @dispatch(JoinTask)
    def visit(self, task: JoinTask):
        pass

    @dispatch(DistinctTask)
    def visit(self, task: DistinctTask):
        pass

````

### Visitor Factory

Then, add new visitor in `VisitorFactory` class (located in [`/visitors/factory.py`](https://gitlab.com/principal11/team/-/blob/master/platform/application/low-code/src/etl/visitors/factory.py)) so that the new language can be chosen to generate some code.

````python
from etl.dag.visitors.languages.apache_beam.beam_visitor import BeamVisitor
from etl.dag.visitors.languages.dask.dask_visitor import DaskVisitor
from etl.dag.visitors.languages.flink.flink_main_visitor import FlinkVisitor
from etl.dag.visitors.languages.java.java_visitor import JavaVisitor
from etl.dag.visitors.languages.pandas.pandas_visitor import PandasVisitor
from etl.dag.visitors.languages.pyspark.pyspark_visitor import PysparkVisitor
from etl.dag.visitors.languages.dask.new_language_visitor import NewLanguageVisitor
from etl.enums import LanguageType


class VisitorFactory:
    @staticmethod
    def get_visitor(language: LanguageType):
        try:
            if language == LanguageType.BEAM:
                return BeamVisitor()
            elif language == LanguageType.DASK:
                return DaskVisitor()
            elif language == LanguageType.FLINK:
                return FlinkVisitor()
            elif language == LanguageType.JAVA:
                return JavaVisitor()
            elif language == LanguageType.PANDAS:
                return PandasVisitor()
            elif language == LanguageType.PYSPARK:
                return PysparkVisitor()
            else:
                raise AssertionError("Language type is not valid.")
        except AssertionError as exception:
            print(exception)
````

### Testing the new language

In addition, to check the consistency of the visitor with the results of other visitors, we need to ensure that we get the same unified result with E2E tests. To do this, we need to add additional information so that we can run the tests locally before pushing the changes and triggering them in the CI-CD pipeline. In order to perform the tests, a Docker image and execution instructions should be added to the [`/tests/code_output/data/languages_image_exec.json`](https://gitlab.com/principal11/team/-/blob/master/platform/application/low-code/tests/code_output/data/languages_image_exec.json) file.

````json
{
  "{language}": [
    {
      "image": "{language-image}",
      "working_dir": "",
      "exec_list": [
        "{install requirements}",
        "{run the code}"
      ],
      "dir_structure": "True or False",
      "file_format": "csv"
    }
  ]
}
````
Here is an example for Python pandas.

```json
{
  "pandas": [
    {
      "image": "python:3.11-slim",
      "working_dir": "",
      "exec_list": [
        "pip install -r /mnt/code/requirements.txt",
        "python /mnt/code/code.py"
      ],
      "dir_structure": "False",
      "file_format": "csv"
    }
  ]
}
```

Please refer yourself to the [test section above](#useful-commands) to run the tests. :warning: <span style="color:red">**Before merging a branch, all tests should pass.**</span>

## Contributors

* Alexandre Bidon
* David Bodenghien
* Ugo Demy
* Vincent Devillers
* Alanna Devlin-Génin
* Corentin Drault
* Samuel Goutin
* Rania Khouadja

