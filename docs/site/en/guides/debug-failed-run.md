---
title: Understand a failed run
description: "Step-by-step guide: find the run that failed, read its status, events, log and report, recognise the most frequent causes, fix and run again."
---

**Goal**: faced with a failed run, go from the symptom to the cause without guessing, then run again.
The same reads work from the console, `graalctl`, the API or an AI agent.

## 1. Find the run

```bash
graalctl runs list --project "$PROJECT_ID" --limit 10        # the project's latest runs
graalctl api /runs -q status=failed -q number=20             # the tenant's latest failures
graalctl runs list --job "$JOB_ID"                           # a job's runs
```

The API returns the final status as `complete`, `failed` or `killed`; the console shows
"succeeded", "failed" or "cancelled". For a workflow, start from the workflow run and its steps:

```bash
graalctl runs list --workflow "$WF_ID"
graalctl api /workflows/$WF_ID/runs/<WORKFLOW_RUN_ID>/steps   # every attempt of every step
```

## 2. Read the run, then its events

```bash
graalctl runs get "$RUN_ID" --job "$JOB_ID" -o json
graalctl api /jobs/$JOB_ID/runs/$RUN_ID/events
```

The events are timestamped: queued, started, steps, finished. A run that stays "queued" for a long
time is waiting for resources (project quota, infrastructure capacity); a run that fails before any
log has often failed in an **init container** (code, secrets, catalog).

## 3. Read the log

```bash
graalctl runs logs "$RUN_ID" --job "$JOB_ID"                  # what has been written
graalctl runs logs "$RUN_ID" --job "$JOB_ID" --follow         # until the run ends
graalctl api /jobs/$JOB_ID/runs/$RUN_ID/logs/download > run.log   # the full log, as text
```

A run's log gathers **all its pods and all their containers**, init containers included: Spark
workers, Flink TaskManagers, master. A blocked container (image not found, for example) says so
with a line that starts with `[graal]` instead of leaving an empty log.

Through the API, logs are read by cursor: the response carries an `X-Cursor` header, to send back as
the `cursor` parameter to get what follows, and only what follows.

## 4. Read what the run declared

| Read                                            | What it returns                                                                                    |
| ----------------------------------------------- | -------------------------------------------------------------------------------------------------- |
| the **results** (the run's `results`)           | the last `GRAAL_RUN_RESULTS {…}` line of the log: counts, failed checks…                          |
| `GET /jobs/{jobId}/runs/{runId}/report`         | the execution report per step (dbt, dlt…): outcome, duration, rows affected, message; 30 days    |
| `GET /jobs/{jobId}/runs/{runId}/quality`        | the quality checks report of a low-code pipeline                                                   |
| `GET /jobs/{jobId}/runs/{runId}/metrics`        | the CPU and memory consumed by the run                                                             |
| `GET /jobs/{jobId}/runs/{runId}/files`          | the files produced by the run                                                                      |

Publishing your own results costs only one line in your code:

```python
import json
print("GRAAL_RUN_RESULTS " + json.dumps({"lignes": 35040, "controles_echoues": []}))
```

In a workflow, a step can turn it into a success condition:
`"success_condition": "results.lignes > 0"`.

## 5. Recognise the cause

| What you read                                                        | Cause                                                                                   | Fix                                                                                |
| -------------------------------------------------------------------- | --------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------- |
| `501 feature_disabled` at creation or start                          | The job type (or the feature) is not enabled on the installation                        | Enable the type's image, or choose a base type (`python`, `bash`, `spark`)        |
| `400 MISSING_PARAMETER` (`identity_id`)                              | The job references secrets without an identity                                          | Add `identity_id`                                                                  |
| "at least one infrastructure is required"                            | No `infrastructure_id` at start                                                         | `--infrastructure <id>`, or `GRAAL_INFRASTRUCTURE`                                |
| `QUOTA_EXCEEDED`, or run queued for a long time                      | Project quota reached (CPU, memory, number of runs)                                     | Wait, reduce the instance type, or raise the quota                                |
| `FileNotFoundError: /workspace/…`                                    | The file is not in `libraries`, or `options.file` does not carry its original name      | Fix `libraries` / `options.file`                                                   |
| `CatalogUnavailable : … iceberg.json absent`                         | The identity does not have `/catalog/read` on the tenant                                | `Catalog Reader` or `Catalog Contributor` role (see [secure](/en/docs/data-platform/guides/secure-project)) |
| `KeyError` on a secret variable                                      | The identity is not allowed to read the secret: it is omitted without an error          | `Secret Reader` role on the secret                                                 |
| The pod ends `OOMKilled`                                             | The instance type's memory is too small                                                 | A larger instance type, or distributed Spark                                       |
| The run is stopped after `timeout_seconds`                           | Maximum duration of the job (3,600 s by default) or of the step reached                 | Raise `timeout_seconds`, or split the processing                                  |
| `success_condition false: …` on a step                               | The run succeeded, but the step's condition is false                                    | Read the published results; fix the data or the condition                         |
| A run starts and never finishes, no message, probes green            | The workload cannot reach the API to report its progress                                | See [Troubleshooting](/en/docs/data-platform/troubleshooting), point 4             |

## 6. Fix and run again

```bash
graalctl jobs patch "$JOB_ID" --set timeout_seconds=7200        # for example
graalctl jobs run "$JOB_ID" --follow
```

For a workflow, rerun the failed run: `POST /workflows/{workflowId}/runs/{runId}/rerun`. An agent
has `rerun_run`, which reruns a past run with the same parameters and the same infrastructure.

To make it automatic next time: `max_retries` on the job, or `retries` and `retry_delay_seconds` on
the workflow step; each attempt receives its number in `GRAAL_ATTEMPT`.

## 7. Get notified, and delegate the first triage

- an `on_failure` alert by email or signed webhook, with the end of the log if you choose so
  (`include_log_tail`): see [A scheduled pipeline](/en/docs/data-platform/guides/scheduled-pipeline), step 6;
- a read-only AI agent does the first triage: `list_runs`, `get_run_logs`, `get_run_quality`,
  `get_run_report` (see [Connect an AI agent](/en/docs/data-platform/guides/ai-agent-mcp)).

## Going further

- [Troubleshooting](/en/docs/data-platform/troubleshooting): installation failures
- [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows)
- [REST API](/en/docs/data-platform/api): the shape of errors
