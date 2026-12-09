---
title: An Apache Beam pipeline, in Java or Python
description: "Step-by-step guide: a Java Beam pipeline run by the DirectRunner, then on a Flink cluster created for the run; the Python variant and its dependencies."
---

**Goal**: run an Apache Beam pipeline without maintaining a cluster. The same jar runs in the run's
pod (DirectRunner) or on a Flink cluster that graal creates for this run and deletes afterwards
(FlinkRunner). The Python variant follows the same path.

The guide follows the
[`beam-example`](https://github.com/graalsystems/examples/tree/main/beam-example) example from the
examples repository: a word count checked against Beam's metrics.

## Prerequisites

- `graalctl` connected, a project (`PROJECT_ID`), an identity (`IDENTITY_ID`);
- Java 17 and Maven 3.9 on your machine (Java variant);
- the `beam` type enabled on your installation. It is a **specialised** type: without its runtime
  image (Beam 2.76.0 on Java 17), the API answers `501 feature_disabled`.

## 1. Build the jar

```bash
cd examples/beam-example
mvn -q package -DskipTests
# → target/beam-example-1.0.0-SNAPSHOT.jar
```

The Beam SDK is a `provided` dependency: the runtime image puts Beam and its runners on the
classpath, the jar contains only your classes. Align `-Dbeam.version=…` with the image's version.

## 2. Create the job (DirectRunner)

```bash
JAR_KEY=$(graalctl libraries upload target/beam-example-1.0.0-SNAPSHOT.jar)

cat > job.json <<JSON
{
  "name": "beam-word-count",
  "identity_id": "$IDENTITY_ID",
  "timeout_seconds": 1800,
  "max_retries": 0,
  "parameters": ["--top=8"],
  "libraries": [{ "type": "file", "key": "$JAR_KEY" }],
  "options": {
    "type": "beam",
    "runner": "direct",
    "main_library": { "type": "file", "key": "$JAR_KEY" },
    "main_class_name": "graal.systems.examples.beam.WordCount",
    "instance_type": "Standard_Development_D1_v1"
  }
}
JSON
JOB_ID=$(graalctl jobs create --project "$PROJECT_ID" -f job.json -o id)
graalctl jobs run "$JOB_ID" --follow
```

graal adds `--runner=DirectRunner --targetParallelism=<cœurs>` before the job's `parameters`, which
are your pipeline's options. With `main_class_name` empty, the `Main-Class` from the jar's manifest
is used.

Expected end of the log:

```text
Top 8 words:
  the           11
  it            10
  of            10
  was           10
  we             4
  age            2
  all            2
  before         2
Counted 85 words, 34 distinct (expected 85 and 34)
Word count OK
Exit with status 0
```

If a count does not match, the program exits with a non-zero code and the run fails.

## 3. Move to Flink without changing the code

```bash
cat > flink.json <<'JSON'
[
  { "op": "replace", "path": "/options/runner", "value": "flink" },
  { "op": "add", "path": "/options/job_manager_instance_type", "value": "Standard_Development_D1_v1" },
  { "op": "add", "path": "/options/task_manager_instance_type", "value": "Standard_Development_D1_v1" },
  { "op": "add", "path": "/options/number_task_managers", "value": 2 }
]
JSON
graalctl jobs patch "$JOB_ID" -f flink.json
graalctl jobs run "$JOB_ID" --follow
```

The run creates a JobManager and `number_task_managers` TaskManagers, submits the pipeline through
the FlinkRunner, then deletes the cluster. The output written by the pipeline code (here, the most
frequent words) is printed by a TaskManager: it appears in the run log, which gathers the logs of all
its pods.

## 4. The Python variant

A Beam pipeline in Python is declared with `"language": "python"` and the file to launch, relative to
`/workspace`:

```json
{
  "name": "beam-python-comptage",
  "identity_id": "<IDENTITY_ID>",
  "parameters": ["--input", "/workspace/texte.txt"],
  "libraries": [
    { "type": "file", "key": "<CLE_DU_PIPELINE>" },
    { "type": "file", "key": "<CLE_DU_TEXTE>" }
  ],
  "options": {
    "type": "beam",
    "language": "python",
    "file": "comptage.py",
    "runner": "flink",
    "job_manager_instance_type": "Standard_Development_D1_v1",
    "task_manager_instance_type": "Standard_Development_D1_v1",
    "number_task_managers": 2,
    "instance_type": "Standard_Development_D1_v1"
  }
}
```

- `module` replaces `file` for a pipeline launched by `python3 -m <module>`;
- `main_library`, `main_class_name` and `properties` are refused in Python;
- the image runs Python 3.11 with `apache-beam` 2.76.0.

**Dependencies**: upload them as libraries, preferably as wheels (`.whl`). They are installed for the
driver **and** sent to the TaskManagers, which have no network access. A `requirements.txt` serves
the driver; on the TaskManagers, only the image and the uploaded packages count. The run log says how
many packages were sent.

## Variants

- **Chain with other processing**: the Beam pipeline becomes a step of a
  [workflow](/en/docs/data-platform/guides/scheduled-pipeline), before or after Python or Spark jobs.
- **Flink alone**: the `flink` type runs a Flink job (DataStream or SQL) and receives the `graal`
  catalog through a SQL file (`GRAAL_FLINK_CATALOG_SQL`, see [Data and SQL](/en/docs/data-platform/data-and-sql)).

## Pitfalls

| Symptom                                    | Cause                                                                                   |
| ------------------------------------------ | --------------------------------------------------------------------------------------- |
| `501 feature_disabled` at creation         | The `beam` type has no image on your installation                                       |
| `NoSuchMethodError` at startup             | The jar's Beam version differs from the image's: align `beam.version`                   |
| `ModuleNotFoundError` on a TaskManager     | The dependency was only sent as `requirements.txt`: upload the wheel                    |
| The pipeline output is missing from the log | With Flink, it is in a TaskManager's log, gathered into the run's                      |

## Going further

- [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows): the job types
- [Runtime images](/en/docs/data-platform/runtime-images)
- [A Spark or PySpark job](/en/docs/data-platform/guides/spark-job)
