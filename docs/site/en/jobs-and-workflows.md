---
title: Jobs and workflows
description: Job types, runs and their logs, graph workflows, cron scheduling and event triggers.
---

A job runs while nobody sits in front of the screen: it can be scheduled, triggered by an event and
followed afterwards. This page covers the job types, the runs and the workflows of graal Data
Platform.

## Job types

Every job has a **type**, which decides what it executes and which image it runs in.

| Type      | What it executes                                                               | Image                                                                                             |
| --------- | ------------------------------------------------------------------------------ | ------------------------------------------------------------------------------------------------- |
| `python`  | a Python script or package, dependencies installed at startup                  | `python`                                                                                          |
| `bash`    | a shell command, for operations tasks                                          | `toolbox`                                                                                         |
| `spark`   | a Spark workload (`spark-submit`), sized by instance type                      | `spark-py`                                                                                        |
| `lowcode` | a graph from the [low-code editor](/en/platform/pipelines), translated to code | `python` or `spark-py`, depending on the translation; the code arrives through the `lowcode` init |

The contract also carries specialised types, each served by its own runtime image: `docker`,
`dbt`, `dask`, `ray` and `flink`; for machine learning, `tensorflow`, `pytorch`, `xgboost` and
`mxnet`; `knime` and `airflow`; `sql` and `notebook`; `dlt` and `dbmate`; the Hadoop family (`hive`,
`apachesqoop`, `apachehadoop`, `apachemapreduce`) and the Hadoop-exit one (`hadoop-assess`, `hdfs-copy`,
`iceberg-migration`, `compare`); streaming and the JVM (`beam`, `pulsar`, `kafka-mirror`, `spring-batch`,
`spring-cloud-data-flow`, `akka-data-pipeline`); and `sas`, SAS programs run by an interpreter that
needs no SAS licence. A type whose image is not configured on your installation answers
`501 feature_disabled` (see [runtime images](/en/docs/data-platform/runtime-images)).

Creating a job, step by step and as commands, is in the [quickstart](/en/docs/data-platform/quickstart).

## A run, and what you see of it

A job that is started produces a **run**. While it executes, four things are readable:

- **the logs**, cursor-paginated — the console follows them live, an API client replays them from
  any point;
- **the events**, timestamped: queued, started, step, finished;
- **the container metrics**;
- **the files** produced, in the project's bucket.

A run carries a status (`queued`, `pending`, `running`, `succeeded`, `failed`, `cancelled`,
`retrying`, `skipped`) and a duration. That is what the job list shows. The API returns the end
status of a run as `complete`, `failed` or `killed`; the console shows it as "succeeded", "failed"
or "cancelled". To cancel a run through the API, set its status to `killed`: the API refuses any
other value. When the cluster of the run does not answer, or refuses to stop it, the cancel fails with the reason
and the run keeps its status: its program may still be running. Cancelling a run of a workflow goes through all the
same: a step that could not be stopped says so.

A job also carries its **maximum duration** (`timeout_seconds`) and its **number of retries**
(`max_retries`): a run that fails is restarted automatically up to that number.

## Workflows and scheduling

A **workflow** chains steps in a graph, dependencies are edges. A step is a job, a script, a
sub-workflow, an HTTP call, a wait, a condition, a human approval, an agent, an inference, a catalog
operation… (14 types, with start and end). A failed step
stops the branch that depends on it without taking the others down. Each step carries its own
retries: `retries` (0 to 10 new attempts) and `retry_delay_seconds` (the delay before a new attempt,
10 seconds by default, 24 hours at most). Each attempt is a new run of the job, which receives its
number in the `GRAAL_ATTEMPT` variable.

A workflow or a job is triggered:

- **by hand**, from the console, the API or an agent;
- **by a standard cron schedule** — on a job, it is set by JSON Patch on the `schedule` field
  (example on the [REST API](/en/docs/data-platform/api) page);
- **on an event**: a file arriving, another workflow finishing, or a signed webhook call.

**Backfills** replay a scheduled job or workflow over a range of past dates, 1 to 5 runs at a time;
each run receives the logical date it processes in the `GRAAL_LOGICAL_DATE` variable, and a running
backfill can be cancelled. A date whose run could not be stopped stays `launched` until that run ends.

**Alerts** notify by email or by webhook when a run fails.

## A workflow, in full

A workflow is written in JSON (`POST /projects/{projectId}/workflows`, media type `workflow`, or
`graalctl workflows create --project <id> -f workflow.json`):

```json
{
  "name": "pipeline-daily",
  "identity_id": "<IDENTITY_ID>",
  "tasks": [
    { "type": "start", "name": "start" },
    { "type": "job", "name": "ingest", "depends": ["start"], "ref": "<JOB_INGEST>",
      "retries": 3, "retry_delay_seconds": 120 },
    { "type": "job", "name": "aggregate", "depends": ["ingest"], "ref": "<JOB_AGGREGATE>",
      "success_condition": "results.rows > 0" },
    { "type": "job", "name": "cleanup", "depends": ["aggregate"], "ref": "<JOB_CLEANUP>",
      "trigger_rule": "all_done" },
    { "type": "end", "name": "end", "depends": ["cleanup"] }
  ],
  "schedule": { "type": "cron", "cron_expression": "0 6 * * *", "timezone": "Europe/Paris",
                "infrastructure_id": "<INFRA_ID>", "catch_up": "last" }
}
```

- `ingest` is retried up to three times, two minutes after each failure;
- `aggregate` only succeeds if its run publishes `GRAAL_RUN_RESULTS {"rows": …}` with a positive
  number;
- `cleanup` runs whatever happens (`all_done`), but the workflow run stays failed if a step failed;
- a workflow scheduled by cron names its `infrastructure_id` (otherwise `400 WORKFLOW_INVALID`), and
  `catch_up` says what to do with the occurrences missed while the scheduler was down.

Complete walkthroughs, commands and expected output included:
[a scheduled pipeline](/en/docs/data-platform/guides/scheduled-pipeline),
[triggers and backfills](/en/docs/data-platform/guides/event-triggers-and-backfills),
[a Spark job](/en/docs/data-platform/guides/spark-job), [a Beam pipeline](/en/docs/data-platform/guides/beam-pipeline),
[a dbt project](/en/docs/data-platform/guides/dbt-project),
[understand a failed run](/en/docs/data-platform/guides/debug-failed-run).

## Keep, copy or move a project

The definitions of a project can leave the platform as a zip of JSON files, one per connection, job, workflow and
trigger, and come back: into the same project, another one, or another installation. In the console, open the settings
of the project. From a terminal:

```bash
graalctl api /projects/<PROJECT_ID>/export > definitions.zip
graalctl api -X POST /projects/<PROJECT_ID>/imports/project -d @definitions.zip      # the plan, nothing is written
graalctl api -X POST /projects/<PROJECT_ID>/imports/project -d @definitions.zip \
  -q dry_run=false -q expected=<digest of the plan>
```

The files are made to be kept in git. Where one object cites another, you read its name (`@{job:load-orders}`), never an
identifier. At import, each name is looked up with your rights. If something is missing, or if two objects have the same
name, nothing is written and the plan says which. Objects are then written one by one: the import stops at the first
refusal and says what was written. It also stops if the connection to the caller is lost. Read the plan again to see
what remains.

Schedules do not start by default: a new job or workflow arrives without its time schedule, and a new trigger on
arriving files arrives disabled. Add `-q start_schedules=true` to write them as they are in the archive.

What the archive does **not** hold:

- runs, logs, sessions and their results;
- secret values, Kerberos identities, the signing secret of a webhook trigger;
- endpoints, workspaces and experiments;
- buckets, warehouses, streams, data stores, infrastructures, devices, identities, users and groups: the definitions
  cite them by name, and they must exist where you import;
- the code files of libraries: they are cited by file name and must be uploaded there first.

**Read the files before you share them.** A password typed in clear is exported as it was typed, wherever it is: a
script, an argument, an environment variable, a setting of the job (a storage key in the Spark properties, for
example), the address, the parameters, a header or the body of an HTTP step. So is a notification URL that carries a
token.

## Go further

- [Orchestration](/en/platform/orchestration), the site page
- [Runtime images](/en/docs/data-platform/runtime-images)
- [REST API](/en/docs/data-platform/api)
