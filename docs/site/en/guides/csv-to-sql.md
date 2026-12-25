---
title: Ingest a CSV file and query it in SQL
description: "Step-by-step guide: from a CSV file on your machine to an Apache Iceberg table in the catalog, queried in SQL with Trino — through graalctl and through the API."
---

**Goal**: start from a CSV file on your machine, turn it into an Apache Iceberg table in your
organization's catalog, then query it in SQL. Allow twenty minutes the first time.

The shortest path goes through a **Python job**: the CSV and the script reach the run as
libraries, the script reads the CSV with pandas and writes the table by its name with the `graal` module.
No S3 path and no storage key appear in the code.

## Prerequisites

- `graalctl` installed and logged in to your tenant (see
  [Command line and Terraform](/en/docs/data-platform/cli-and-terraform));
- a project (`PROJECT_ID`) and a run identity (`IDENTITY_ID`): `graalctl projects list`,
  `graalctl identities list`;
- **the right to write to the catalog for that identity**: the `Catalog Contributor` role on the
  tenant (step 1);
- for the SQL step: a **tenant Trino** (step 6).

## 1. Give the identity the right to write tables

A run only opens the Iceberg catalog if its identity has the `/catalog/read` right on the
tenant; to **create** a table, it also needs write access. The `Catalog Contributor` role
carries both. A tenant administrator creates the assignment:

```bash
ROLE_ID=$(graalctl api /roles -q size=200 -o json \
  | jq -r '(.content? // .)[] | select(.name == "Catalog Contributor") | .id')
TENANT=$(graalctl whoami -o json | jq -r .tenant)

cat > assignment.json <<JSON
{ "role_id": "$ROLE_ID", "principal_type": "client", "principal_id": "$IDENTITY_ID",
  "resource_type": "tenant", "resource_id": "$TENANT" }
JSON
graalctl api /assignments -k assignment -d @assignment.json
```

`principal_type` is `client` for an identity or an application, `user` for a person,
`group` for a group.

:::caution[An assignment is made with a person's account]
The API refuses an assignment made by an **application** (a machine token): only a person
who has the right to grant on the resource can make it. Run this step logged in with your own account
(`graalctl login`), not with an application's credentials.
:::

## 2. Prepare the CSV and the script

```bash
cat > sales.csv <<'CSV'
region,city,month,product,quantity,unit_price
Bretagne,Rennes,2026-01,apple,120,1.25
Bretagne,Brest,2026-01,pear,80,2.10
Normandie,Caen,2026-01,apple,95,1.30
Normandie,Rouen,2026-02,pear,60,2.05
Occitanie,Toulouse,2026-02,apple,150,1.20
CSV

cat > load_sales.py <<'PY'
import json
import pandas as pd
import graal  # the tenant's Iceberg catalog, provided to the run

sales = pd.read_csv("/workspace/sales.csv")
sales["revenue"] = sales["quantity"] * sales["unit_price"]
graal.write_table(sales, "sales", mode="overwrite")  # creates the table on the first call

summary = {"rows": len(sales), "regions": sales["region"].nunique()}
print(sales.groupby("region")["revenue"].sum().round(2).to_string())
print("GRAAL_RUN_RESULTS " + json.dumps(summary))
PY
```

Two platform conventions are at work here:

- every file uploaded as a **library** is copied into `/workspace` before start-up, under its
  original name;
- a log line that starts with `GRAAL_RUN_RESULTS` followed by a JSON object becomes the run's
  **result**, shown by the console next to its status.

## 3. Upload the files and create the job

```bash
CSV_KEY=$(graalctl libraries upload sales.csv)
SCRIPT_KEY=$(graalctl libraries upload load_sales.py)

cat > job.json <<JSON
{
  "name": "load-sales",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 900,
  "max_retries": 0,
  "libraries": [
    { "type": "file", "key": "$SCRIPT_KEY" },
    { "type": "file", "key": "$CSV_KEY" }
  ],
  "options": {
    "type": "python",
    "file": "load_sales.py",
    "instance_type": "Standard_Development_D1_v1"
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
```

The instance type in the example exists on a default installation; `graalctl instance-types list`
returns the list for yours.

## 4. Start the run and follow its logs

```bash
graalctl jobs run "$JOB_ID" --follow
```

Expected output, at the end of the log:

```text
region
Bretagne     318.0
Normandie    246.5
Occitanie    180.0
GRAAL_RUN_RESULTS {"rows": 5, "regions": 3}
```

The `graalctl` exit code follows the run: `0` if it succeeds, `1` if it fails. With several
infrastructures, name yours: `--infrastructure <id>` (`graalctl infrastructures list`).

## 5. Find the table in the catalog

The `sales` table is created in your organization's namespace. At the end of the run, the
catalog synchronizes: its columns and their types appear without any manual entry.

```bash
graalctl api /tables -q search=sales
```

This catalog search only returns the tables you are allowed to read.

In the console: **Data → Catalog**, then the table's page (schema, preview, statistics,
version history).

## 6. Query the table in SQL

SQL on the lake goes through **the tenant's Trino**: an engine dedicated to your organization, which
you instantiate on one of your infrastructures. There is none by default. To create one
(once, by a tenant administrator):

```bash
cat > trino.json <<JSON
{
  "name": "trino-analytique",
  "type": "managed",
  "infrastructure_id": "$INFRA_ID",
  "options": { "type": "trino", "instance_type": "Standard_Development_D1_v1" }
}
JSON
WAREHOUSE_ID=$(graalctl api /datawarehouses -k datawarehouse -d @trino.json -o json | jq -r .id)
```

Without `infrastructure_id`, the API answers `501 feature_disabled` (`datawarehouse.trino-platform`):
there is no Trino shared by the whole platform. Once the engine has started, a read
query:

```bash
cat > query.json <<'JSON'
{ "sql": "SELECT region, sum(revenue) AS total_revenue FROM sales GROUP BY region ORDER BY total_revenue DESC", "limit": 100 }
JSON
graalctl api /datawarehouses/$WAREHOUSE_ID/queries -k query -d @query.json
```

Expected response (abridged):

```json
{
  "columns": [{ "name": "region", "type": "varchar" }, { "name": "total_revenue", "type": "double" }],
  "rows": [["Bretagne", 318.0], ["Normandie", 246.5], ["Occitanie", 180.0]],
  "truncated": false,
  "page": 0
}
```

The same query can be run from the console (**Data → SQL warehouse**), from a notebook, or
from your BI tool through Trino's standard JDBC access. The operation only accepts **a single read
statement** (`SELECT`, `WITH`, `SHOW`, `DESCRIBE`, `EXPLAIN`).

## Variants

- **Without writing code**: the `lowcode` job type reads a CSV uploaded as a library, aggregates,
  checks and writes the result. The
  [`lowcode_example`](https://github.com/graalsystems/examples/tree/main/lowcode_example) example in the
  examples repository shows it, with its quality checks.
- **A file already on object storage**: drop it into one of the project's buckets
  (console **Data → Buckets**, or `POST /buckets/{id}/data`), then read it from the job with
  the storage credentials kept as [secrets](/en/docs/data-platform/secrets-and-libraries).
- **Append rows instead of replacing**: `graal.write_table(df, "sales")` appends
  (`mode="append"`, the default).
- **Read the table from another job**: `graal.read_table("sales")` returns a pandas DataFrame;
  `spark.table("sales")` in a Spark job.

## Pitfalls

| Symptom                                                     | Cause                                                                                                      |
| ----------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------- |
| `CatalogUnavailable : … iceberg.json absent` in the log     | The job's identity does not have `/catalog/read` on the tenant: step 1                                     |
| `FileNotFoundError: /workspace/sales.csv`                  | The CSV is not in the job's `libraries`, or did not have that name when uploaded                           |
| `501 feature_disabled` on `POST /datawarehouses`            | No `infrastructure_id`: the Trino is always dedicated to your organization                                 |
| `400 DATAWAREHOUSE_QUERY_FORBIDDEN`                         | The query reads a table outside the warehouse, or it is not a read statement                               |
| `403 DATAWAREHOUSE_TABLE_FORBIDDEN`                          | You cannot read one of the tables of the query, or it does not exist                                       |
| `409 DATAWAREHOUSE_STOPPED`                                  | The warehouse is stopped: start it from its page, then run the query again                                 |
| The column types are not the expected ones                  | pandas guesses the CSV's types: set `dtype=` in `read_csv`, or convert before `write_table`               |

## Go further

- [Data and SQL](/en/docs/data-platform/data-and-sql) and [the catalog](/en/docs/data-platform/catalog)
- [A scheduled pipeline](/en/docs/data-platform/guides/scheduled-pipeline): load this CSV every
  morning, then check the result
- [Trigger on a file arriving](/en/docs/data-platform/guides/event-triggers-and-backfills)
- [Secrets and libraries](/en/docs/data-platform/secrets-and-libraries)
