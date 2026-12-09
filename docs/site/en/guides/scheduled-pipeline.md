---
title: A scheduled pipeline, with retries and alerts
description: "Step-by-step guide: three jobs chained by a workflow, per-step retries, a quality check that stops the pipeline, a cron schedule, and alerts by email and webhook."
---

**Goal**: every morning at 6 a.m., ingest readings, aggregate them, then check the result;
automatically retry a step that fails by accident; be notified when the pipeline
stops for good.

This guide builds on the
[`energy-consumption`](https://github.com/graalsystems/examples/tree/main/projects/energy-consumption)
example project from the examples repository: three Python jobs that pass their data to each other through Iceberg tables.

```text
ingest ──▶ aggregate ──▶ quality
energy_hourly   energy_daily   (fails if a check does not pass)
```

## Prerequisites

- `graalctl` logged in to your tenant, and `jq`;
- the examples repository cloned: `git clone https://github.com/graalsystems/examples`;
- the `Tenant Administrator` role for the first run, which grants the identity its rights
  (otherwise, ask for an identity that already holds the rights listed in step 1 and pass it with
  `--identity <id>`).

## 1. Deploy the project in one command

```bash
cd examples
projects/deploy-project.sh projects/energy-consumption
```

The script creates (or finds by name):

1. the `example-energy-consumption` project;
2. the `example-energy-consumption-runner` identity, under which the jobs and the workflow run;
3. its rights, and nothing more: `Project Contributor` on the project, `Job Reader` on each job,
   `Catalog Contributor` on the tenant (read and write tables by name),
   `Infrastructure Reader` on the runs' infrastructure;
4. the three jobs, their code uploaded as libraries;
5. the `energy-daily-pipeline` workflow.

Run again after a change, it **updates** what exists (code, options, steps) and keeps
the run history. It never deletes anything.

## 2. Read the workflow definition

The workflow is a graph of steps; an edge is an entry in `depends`. Here is the project's one,
extended with what this guide adds (retries, timeout, clean-up step):

```json
{
  "name": "energy-daily-pipeline",
  "identity_id": "<IDENTITY_ID>",
  "schedule": { "type": "once" },
  "tasks": [
    { "type": "start", "name": "start" },
    { "type": "job", "name": "ingest", "depends": ["start"], "ref": "<JOB_INGEST>",
      "retries": 3, "retry_delay_seconds": 120, "timeout_seconds": 1800 },
    { "type": "job", "name": "aggregate", "depends": ["ingest"], "ref": "<JOB_AGGREGATE>",
      "retries": 1 },
    { "type": "job", "name": "quality", "depends": ["aggregate"], "ref": "<JOB_QUALITY>" },
    { "type": "end", "name": "end", "depends": ["quality"] }
  ]
}
```

| Step field            | What it does                                                                                                      |
| --------------------- | ----------------------------------------------------------------------------------------------------------------- |
| `retries`             | 0 to 10 new attempts after a failure; each attempt is a new run, numbered in `GRAAL_ATTEMPT`                      |
| `retry_delay_seconds` | delay before a new attempt (10 s by default, 24 h at most)                                                        |
| `timeout_seconds`     | maximum duration of an attempt; beyond it, the run is stopped and the attempt counted as failed                   |
| `trigger_rule`        | when the step starts: `all_success` (default), `all_done` (whatever happens), `one_failed` (a dependency failed)  |
| `success_condition`   | an expression on the results published by the run (`results.rows > 0`) that must be true for the step to succeed |

Apply these fields by JSON Patch on the list of steps, or edit `workflow.json` and run the
step 1 script again:

```bash
WF=$(graalctl workflows list -o json | jq -r '(.content? // .)[] | select(.name == "energy-daily-pipeline") | .id')
graalctl workflows get "$WF" -o json | jq '.tasks' > tasks.json
# … edit tasks.json …
jq '[{op: "replace", path: "/tasks", value: .}]' tasks.json > patch.json
graalctl workflows patch "$WF" -f patch.json
```

An invalid definition is refused on write, with the reason. To check it without writing anything:
`POST /projects/{projectId}/workflows/validate` (or the `validate_workflow` MCP tool).

## 3. Run the workflow a first time

```bash
INFRA_ID=$(graalctl infrastructures list -o id | head -1)
graalctl workflows run "$WF" --infrastructure "$INFRA_ID" --wait
```

The three runs take about a minute each on `Standard_Development_D1_v1`. The exit code
follows the workflow's outcome. To see each attempt of each step:

```bash
graalctl runs list --workflow "$WF"
graalctl api /workflows/$WF/runs/<WORKFLOW_RUN_ID>/steps
```

In the console, **Workflows → energy-daily-pipeline** shows the graph, the state of each step and the
log of each attempt.

## 4. Watch the quality check stop the pipeline

The `quality` job exits with code `1` if a check fails; the step fails, and the workflow run
is marked as failed. To cause it, raise the required correlation in `jobs/quality/quality.py` from
`0.5` to `0.95`, run `deploy-project.sh` again, then the workflow: the `quality` step fails on the
regions below the threshold.

A failing step stops **the branch that depends on it**, not the others. For a step that must
start whatever happens (clean-up, report), give it `"trigger_rule": "all_done"`: it
runs, and the workflow run stays failed if another step failed.

## 5. Schedule: every morning at 6 a.m., Paris time

```bash
cat > schedule.json <<JSON
[{ "op": "add", "path": "/schedule", "value": {
    "type": "cron", "cron_expression": "0 6 * * *", "timezone": "Europe/Paris",
    "infrastructure_id": "$INFRA_ID", "catch_up": "last" } }]
JSON
graalctl workflows patch "$WF" -f schedule.json
```

- `infrastructure_id` is **mandatory** on a scheduled workflow (otherwise `400 WORKFLOW_INVALID`):
  it is where the scheduled runs start.
- `catch_up` says what to do with the occurrences missed while the scheduler was down: `none` (skip
  them), `last` (start the most recent one, the default), `all` (start them all).
- Each scheduled run receives the date it processes in `GRAAL_LOGICAL_DATE`.

A single job is scheduled the same way, or in one command:
`graalctl jobs schedule <JOB_ID> "0 6 * * *"` (and `--clear` to remove the schedule).

## 6. Be notified of a failure

Alerts are set on jobs: `on_start`, `on_success`, `on_failure`, each a list of
emails and webhooks.

```bash
JOB_QUALITY=$(graalctl jobs list --project "$PROJECT_ID" -o json \
  | jq -r '(.content? // .)[] | select(.name == "energy-quality") | .id')

cat > alerts.json <<'JSON'
[{ "op": "add", "path": "/notifications", "value": {
    "on_failure": [
      { "type": "mail", "to": "data-ops@example.com", "subject": "Energy pipeline failed" },
      { "type": "webhook", "url": "https://hooks.example.com/graal", "include_log_tail": true }
    ] } }]
JSON
graalctl jobs patch "$JOB_QUALITY" -f alerts.json -o json | jq '.notifications.on_failure'
```

The response to this write contains, **only once**, the webhook's signing secret (`secret`).
Each alert carries the `X-Graal-Signature: t=<seconds>,v1=<hex>` header, where `<hex>` is
HMAC-SHA256(secret, `t + "." + body`), and `X-Graal-Delivery`, stable from one retry to
the next. `include_log_tail` adds the end of the run's log (30 lines at most) to the failure alert:
it is off by default, because a log can contain data.

A job's alert deliveries can be read back with `GET /jobs/{jobId}/notification-deliveries`.

## Variants

- **Pass parameters to the pipeline**: `"parameters": ["region=Bretagne"]` when starting
  a workflow run; each step receives them in `GRAAL_WORKFLOW_PARAMETERS` (JSON object). Never
  a secret.
- **One step per item of a list**: `"for_each": "[\"Bretagne\", \"Normandie\"]"` and
  `"max_parallel": 2`; each item reads `{{ item }}`.
- **A human approval before publishing**: an `approval` step (`message`, `approvers`) waits for a
  person's decision; `forbid_self_approval` enforces four eyes.
- **Two steps that must never run together**: give them the same `lock`.
- **Describe everything in Terraform**: see [Automate with the CLI and Terraform](/en/docs/data-platform/guides/automate-cli-terraform).

## Pitfalls

| Symptom                                               | Cause                                                                                      |
| ----------------------------------------------------- | ------------------------------------------------------------------------------------------ |
| `400 WORKFLOW_INVALID` when setting the schedule      | No `infrastructure_id` (nor `device_id`) in the cron `schedule`                            |
| A step stays "skipped"                                | One of its dependencies failed and its rule is `all_success`                               |
| The step's run succeeds but the step fails            | Its `success_condition` is false, or reads a missing result; the message says so           |
| No email received                                     | The alert is on another job than the one that fails; read back the job's deliveries        |
| The steps do not read the tables                      | The workflow's identity does not have `Catalog Contributor` (or `Catalog Reader`) on the tenant |

## Go further

- [Jobs and workflows](/en/docs/data-platform/jobs-and-workflows)
- [Trigger on an event, replay the past](/en/docs/data-platform/guides/event-triggers-and-backfills)
- [Understand a failed run](/en/docs/data-platform/guides/debug-failed-run)
