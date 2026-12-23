# ADR 0046 — Orchestration lives in the database: workflows, retries, catch-up, backfills and triggers

**Date**: 2026-10-10 · **Status**: proposed · **Scope**: `backend/app` (`scheduler/planning`, `domain`,
`storage/job/jdbc`), `merged.yaml` contract (additions), changelogs `job-updates-1.17` to `1.19` (1.11 to 1.13 before the integration of 2026-10-14)

## Context

Since ADR 0018 (R2.3), graal-api itself executes workflows and schedules crons, without Argo or
CronJob. But as of 2026-10-06 (gap register, F3.7 to F3.12):

1. the **execution of a workflow lived in the memory** of the replica that had accepted the run
   (`InProcessWorkflowSchedulerAdapter`): a restart or rollout left it `running`
   forever (debt 23 of `backend/CLAUDE.md`, "stays local and accepted");
2. no **per-step retry**: a failure stopped the workflow;
3. a **workflow**'s cron was written and read by no one, and a missed due time was lost;
4. neither **backfill** nor **event triggers**;
5. a workflow failure **did not alert** (a `Mono.zip` of `Mono<Void>` cancelled the effect), a webhook
   left **without a body**, an email required a per-tenant SMTP that nobody had.

## Decision

1. **A workflow's execution state is in the database**: one row per step attempt
   (`s_system.workflow_run_step`, key `(workflow_run_id, task_name, attempt)`). An engine
   (`WorkflowEngine`) runs on the **leader replica** (the same PostgreSQL election as run
   tracking) and, at each tick, re-reads the `running` runs, re-reads the status of job runs in progress, retries,
   launches the ready steps, finishes. Accepting a run (`POST /workflows/{id}/runs`) now only
   writes it `running` and wakes the engine.
2. **Single execution** does not depend on the leader alone: reserving an attempt is an
   `insert … on conflict do nothing` (only the caller that writes it launches the job run), finishing a
   run is an `update … where status = 'running'` (only the caller that finishes it emits the end
   event, hence the alerts). A reserved attempt with no run noted after 2 min is lost — **at most
   once**, never doubled — and counts as a failure.
3. **Retry**: per step, `retries` (0 to 10) and `retry_delay_seconds` (default 10 s); each attempt
   is a new run of the job, which receives `GRAAL_ATTEMPT`. Per job, `max_retries` remains the `backoffLimit`
   of the Kubernetes Job (pod attempts within the same run).
4. **Scheduling**: jobs AND workflows by cron (`s_system.job_schedule`, column `kind`); catch-up
   according to `catch_up` — `none`, `last` (default: one occurrence for an outage, not 600), `all` (capped,
   24 h window); each run receives its **logical date** (`GRAAL_LOGICAL_DATE`). **Backfill**: replaying
   the occurrences of a past interval, `max_parallel` at a time, through the path of a manual run
   (quotas included), cancellable; a date can only be replayed once at a time (partial unique index).
5. **Triggers** (`s_system.run_trigger`, `run_trigger_event`): end of a run of a source
   (`run_completed`), arrival of an object under a prefix of a tenant bucket (`object_created`,
   sensor polled by the leader every 30 s; objects present at creation trigger
   nothing), signed webhook call (`webhook`, HMAC-SHA256 of `timestamp.body`, ± 5 min,
   `X-Graal-Delivery` deduplicates, uniform 401 refusal). **One event, one run**: the event
   memory is written before the launch. Trigger chain bounded to 10 links; a source
   does not trigger its own target. Permissions: launch the target, and READ the source.
6. **Alerts**: a workflow's end event notifies its `on_failure`/`on_success`; webhook and
   Event Hub receive the alert as JSON; an email is sent through the tenant's SMTP if it has one, otherwise
   through the platform's (`spring.mail`).

## Consequences

- A workflow survives a restart and a rollout; two replicas do not launch a step twice
  (proof: `WorkflowEngineTest`, `WorkflowEngineOnPostgresTest`).
- Latency: a step starts at the tick following the end of the previous one (5 s by default,
  `graal.system.workflow-runner.poll`), plus the watcher delay.
- The webhook is one more public route (`GraalSecurityConfig.PUBLIC_MATCHER`): its defense is the
  signature, the body bounded to 64 KiB and the timestamp; the secret is sealed by the vault (ADR 0015) and
  returned only once.
- The prefix sensor lists at most 1,000 objects per pass and per trigger: a more populated
  prefix must be narrower.

## What would change our mind

- RGW notifications (bucket notifications) available and open to tenants: the polling
  sensor would give way.
- Workflows with hundreds of steps or high throughput: a dedicated engine (Temporal, Airflow) would become
  debatable again, at the price of an operational dependency that ADR 0018 wanted to avoid.
