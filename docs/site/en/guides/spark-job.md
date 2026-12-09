---
title: A Spark or PySpark job, with its dependencies
description: "Step-by-step guide: a PySpark application split into a script and a package, run in local mode then distributed, that reads and writes Iceberg tables by name."
---

**Goal**: run a PySpark application that imports its own Python package, reads a catalog table and
writes another one; then move from local mode (one pod) to distributed mode (a master and workers
created for the run).

The guide follows the
[`pyspark-examples`](https://github.com/graalsystems/examples/tree/main/pyspark-examples) example from
the examples repository.

## Prerequisites

- `graalctl` connected, a project (`PROJECT_ID`) and an identity (`IDENTITY_ID`);
- to read and write tables: the identity's `Catalog Contributor` role on the tenant
  (see [the CSV guide](/en/docs/data-platform/guides/csv-to-sql), step 1);
- Python 3.11 and `zip` on your machine.

The `spark` type is a base type: it runs in the `spark-py` image (Apache Spark 3.5) on every
installation.

## 1. Organise the code: an entry point and a package

```text
pyspark-examples/
  spark_submit.py      entry point, launched by spark-submit
  tools/
    __init__.py
    processing.py      your logic, imported by the entry point
```

The package travels as an archive, and the entry point registers it with Spark so that the driver
and the executors can import it:

```python
# spark_submit.py (excerpt)
from pathlib import Path
from pyspark.sql import SparkSession

spark = SparkSession.builder.appName("ventes").getOrCreate()
archive = Path(__file__).resolve().parent / "tools.zip"
if archive.is_file():
    spark.sparkContext.addPyFile(str(archive))

from tools.processing import run  # importable once the archive is registered
```

Build the archive:

```bash
cd examples/pyspark-examples
make package          # creates tools.zip
```

## 2. Read and write tables by name

A Spark job receives your organization's `graal` Iceberg catalog, already configured: no S3 path, no
key, no catalog address in the code.

```python
ventes = spark.table("ventes")
(ventes.groupBy("region")
       .sum("chiffre_affaires")
       .writeTo("ventes_par_region")
       .createOrReplace())
```

## 3. Upload the code and create the job

```bash
SCRIPT_KEY=$(graalctl libraries upload spark_submit.py)
ZIP_KEY=$(graalctl libraries upload tools.zip)

cat > job.json <<JSON
{
  "name": "spark-ventes",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 1800,
  "max_retries": 1,
  "parameters": ["--table", "ventes"],
  "libraries": [
    { "type": "file", "key": "$SCRIPT_KEY" },
    { "type": "file", "key": "$ZIP_KEY" }
  ],
  "options": {
    "type": "spark",
    "main_library": { "type": "file", "key": "$SCRIPT_KEY" },
    "instance_type": "Standard_Development_D1_v1",
    "conf": { "spark.sql.shuffle.partitions": "8" }
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
graalctl jobs run "$JOB_ID" --follow
```

- `main_library` names the file that `spark-submit` launches; the other libraries are copied next to
  it, in `/workspace`.
- `parameters` (the job's, then the run's) are passed to your program as arguments.
- `conf` is passed as `--conf`. The run log names the keys that were dropped, because they make no
  sense in this mode or because they are reserved to the platform (authentication, ports, executor
  memory and cores).
- Instead of `addPyFile`, `options.py_files` (a list of libraries) passes them to
  `spark-submit --py-files`.

## 4. Local mode: one pod

Without `number_executors`, the job runs in **local mode**: a single pod, `spark-submit --master local[N]`,
where `N` is the number of cores of the instance type. The driver memory is computed from the
instance's, leaving room for PySpark's Python processes.

This is the right mode up to a few tens of gigabytes: no network between executors, a single log.

## 5. Distributed mode: a master and workers for the run

With `number_executors` at 2 or more, graal creates a Spark *standalone* cluster for this run: a
master, `number_executors` workers (16 at most) sized by `executor_instance_type`, and the driver in
the run's pod, sized by `instance_type`.

```bash
cat > distribue.json <<'JSON'
[
  { "op": "add", "path": "/options/number_executors", "value": 4 },
  { "op": "add", "path": "/options/executor_instance_type", "value": "Standard_Development_D2_v1" }
]
JSON
graalctl jobs patch "$JOB_ID" -f distribue.json
graalctl jobs run "$JOB_ID" --follow
```

Traffic is authenticated by a secret drawn at random for each run, and the run's network policy
admits only its own pods. When the driver ends, the master and workers are deleted; a worker that
fails makes the run fail. The run log gathers the logs of all its pods.

Check the available instance types with `graalctl instance-types list`: replace the example's
`Standard_Development_D2_v1` type with one of yours.

## 6. Change the size for a single run

```bash
graalctl api /jobs/$JOB_ID/runs -k jobrun \
  -d "{\"infrastructure_id\": \"$INFRA_ID\", \"instance_type\": \"Standard_Development_D2_v1\"}"
```

`instance_type` at launch replaces, for this run only, the one of the job and of its members.

## Variants

- **A Spark application in Java or Scala**: `main_library` is the jar and `main_class_name` its main
  class (example [`spark-examples`](https://github.com/graalsystems/examples/tree/main/spark-examples)).
- **HiveQL scripts**: the `hive` type runs them with Spark SQL on the same catalog (see
  [HiveQL compatibility](/en/docs/data-platform/hiveql)).
- **Schedule**: `graalctl jobs schedule "$JOB_ID" "0 2 * * *"`, or a step of a
  [workflow](/en/docs/data-platform/guides/scheduled-pipeline).

## Pitfalls

| Symptom                                                  | Cause                                                                                                 |
| -------------------------------------------------------- | ----------------------------------------------------------------------------------------------------- |
| `ModuleNotFoundError: tools`                             | The archive is not in `libraries`, or the import happens before `addPyFile`                           |
| The pod ends `OOMKilled`                                 | The instance type is too small for the data; raise it, or switch to distributed mode                  |
| A `conf` key has no effect                               | It is dropped in local mode or reserved: the run log names it                                         |
| `number_executors: 1` does not distribute                | Distributed mode starts at 2 executors                                                                |
| `Table or view not found`                                | The identity has no right on the catalog, or the table is in another namespace                        |

## Going further

- [Data and SQL](/en/docs/data-platform/data-and-sql): the `graal` catalog, Trino, Iceberg
- [Runtime images](/en/docs/data-platform/runtime-images)
- [Understand a failed run](/en/docs/data-platform/guides/debug-failed-run)
