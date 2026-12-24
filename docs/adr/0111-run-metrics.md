# ADR 0111: A run's metrics: one `GRAAL_RUN_METRICS` line, one `run_metric` table, three routes

**Date**: 2026-11-05 · **Status**: proposed (Vincent's feedback of 2026-11-05: "some jobs must report
metrics; dbt and dlt already do it; find a way to extract them systematically and make them visible")
· **Completes**: [ADR 0083](0083-operating-a-customer-pipeline-in-graal-run.md) §4 (run report),
ADR 0072 (same channel: a log line) · **Does not touch**: the scheduler outside the
dbt, sqoop and hdfs-copy templates, workflows, `features/data`.

## Context

A run already produces three readable things: its **results** (`GRAAL_RUN_RESULTS`, free JSON, ADR 0083), its
**report** (`GRAAL_RUN_REPORT`, normalized steps) and its **lineage** (`GRAAL_OPENLINEAGE`). None lends itself to a
curve: free results cannot be compared from one run to another, and nobody can say "the duration of this job has
doubled in ten days" or "this dbt model is losing rows". dbt (`run_results.json`) and dlt (`load_info`) can already
count; their figures die with the pod.

## Decision

1. **One channel, the same as the others**: a log line of the main container,
   `GRAAL_RUN_METRICS {"metrics":[{"name","value","unit","dimensions"}]}`. No token, no ingestion route, no
   network. Read back by `RunEventWatcher` (`RunArtifacts`), stored by `EventManager` on the winning branch of
   `transitionRun` (one run end, one write), removed from the retained log. Several lines: the points
   accumulate, the last one of a same (name, dimensions) wins.
2. **Bounds** (`RunMeasures`, any out-of-bounds point is discarded and counted, never fatal): 64 KiB per line, 200 points
   per run, 4 dimensions per point, dimension value 64 characters, name `^[a-z][a-z0-9_.]{0,63}$`, dimension key
   `^[a-z][a-z0-9_]{0,31}$`, finite value, unit in a closed list (`count`, `rows`, `bytes`, `seconds`,
   `milliseconds`, `percent`, `ratio`, `core_hours`, `gib_hours`).
3. **The platform sets its own measures**, reserved names `run.*` (a declared name starting with `run.` is
   ignored): `run.duration_seconds`, `run.queue_seconds`, `run.cpu_core_hours`, `run.memory_gib_hours` (the last
   two from instance usage, like billing). The duration is also stored server-side in
   `metadata.duration_seconds`: it is no longer left to the client.
4. **Storage**: `s_system.run_metric (tenant_id, job_id, run_id, name, dims JSONB, value, unit, at)`, key
   `(tenant_id, run_id, name, dims)`, index by (job, name, date); 400 days, purged by `RunRetentionManager`.
5. **Contract, three additive read routes** (the word `metrics` is taken by resource metrics, hence
   `measures`): `GET /jobs/{id}/runs/{run_id}/measures`, `GET /jobs/{id}/measures` (known names), `GET
   /jobs/{id}/measures/{name}?from&to` (one point per run, 500 at most, oldest to newest; additive units
   summed over the dimensions of a run, the others averaged). Permission: that of reading the run.
6. **Emitters delivered**: dbt (`dbt.nodes{command,status}`, `dbt.elapsed_seconds`, `dbt.rows_affected`,
   `dbt.nodes_seconds`), sqoop (`sqoop.rows`), hdfs-copy (`hdfs.copy.{directories,files,bytes}`). dlt: since
   2026-11-06, the `dlt` job type ([ADR 0110](0110-dlt-job-type-pulled-from-git.md) §7) emits `dlt.rows_loaded`,
   `dlt.table.rows_loaded{table}`, `dlt.tables`, `dlt.load_packages`, `dlt.failed_jobs`, `dlt.pipeline_runs`,
   `dlt.phase_seconds{phase}`; a `docker`/`python` job that uses dlt prints the line from `load_info`. A custom
   image emits the same line.
7. **Visibility (console)**: run detail, "Declared metrics" section (name, dimensions, value, unit);
   job detail, p50/p95 and failure rate (already served by `/jobs/{id}/stats`) and 30-day curve of a chosen
   measure; run list, column pinnable on a measure.

## Consequences

- Without the line, nothing changes: a run that emits nothing only has the platform's four measures.
- A declared measure is **declared**: it only commits the run (like `GRAAL_RUN_RESULTS`); the state comes from the Job.
- Past runs only have what the platform can reconstruct: nothing is replayed.
- **Not verified**: k3d, dev, prod; a real dlt job.

## What would change our mind

- A need for high-frequency measures (several points per second): a time-series store would be needed, not a log line.
- A run that must emit BEFORE its end (threshold alert during the run): the log channel is only read at the end of the Job.
