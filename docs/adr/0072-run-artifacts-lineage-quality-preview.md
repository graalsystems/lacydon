# ADR 0072 — OpenLineage lineage, quality checks and per-step preview: lines of the run log, read back when the Job ends

**Date**: 2026-10-10 · **Status**: proposed (lot L07) · **Scope**: `lowcode/` engine
(`graal_runtime.py`, `expect` and `preview` tasks), `backend/app` (`RunArtifacts`, `RunEventWatcher`,
`EventManager`, `LineageManager`, `LowCodePreviewManager`, `MetaBridges`), console, MCP

## Context

F5.5 (column lineage), F2.5 (built-in quality checks), F2.4 (per-step preview) and F5.3 (synchronized
catalog) require graal to learn, when a run ends, what the run read, wrote, checked or
showed. Yet a run's container has **no token** to graal-api (ADR 0025, rule 9); an OpenLineage sidecar
per pod (legacy, Pulsar) or a Marquez would add a service and a write permission.

## Decision

1. **The run prints, the platform reads back.** The generated low-code prints on exit (atexit, success
   or failure) at most one line per artifact: `GRAAL_OPENLINEAGE <RunEvent OpenLineage 2-0-2>` (`schema`
   and `columnLineage` facets), `GRAAL_QUALITY_REPORT <report>`, `GRAAL_PREVIEW <preview>`.
   `RunEventWatcher` reads back the end of the main container's log ONCE (`pods/log`, already granted;
   2,000 lines, 1 MiB per object, 20 events) with `GRAAL_RUN_RESULTS`, and the end event hands them over
   to the domain (removed from the event metadata).
2. **Declared facts, platform identity**: the identity of the run, job and project comes from graal,
   never from the event (a spoofed `run.runId` or `job.namespace` is ignored); everything is stored
   in the run's tenant.
3. **Lineage stored and served by graal** (`s_system.lineage_*`): raw event, run → dataset edges,
   schemas, column lineage; a replayed run replaces its projection. Reading: `/catalog/read` for a
   dataset and its graph, permission to read the run for its events. No Marquez.
4. **Quality**: `expect` task (non-null, uniqueness, range, regex, row count, freshness, set),
   severity `error` (fails the run, after the report) or `warning`; the status is set on the
   datasets WRITTEN by the run (catalog badge).
5. **Catalog**: at the end of a run, each written dataset enters the `lineage` layer, and the tenant's
   Iceberg tables the `iceberg` layer (JDBC catalog of ADR 0020, §4); `GET /tables?search=`
   searches the catalog (PostgreSQL), filtered by read access to each layer.
6. **Per-step preview on an ephemeral run** (`POST /jobs/{jobId}/previews`): the DAG reduced to the step and
   its ancestors plus a `preview` task, launched through the ordinary run path (permissions, quotas,
   secrets, egress, freezing) with a definition set in the Reactor context — the stored job does not
   change. Zeppelin `/sessions` stay at 501 (reason unchanged).

## Consequences

- A run that does not go through the low-code engine (hand-written python, spark) can print the
  same lines; Spark's OpenLineage listener (console transport) remains to be wired up.
  **Update of 2026-11-01 (ADR 0105, lot H9)**: wired up, with **`file`** transport and not `console` — Spark's
  log interleaves its lines, and `RunArtifacts` only reads back the last 2,000. The listener
  (`openlineage-spark_2.12` 1.54.0 in the `spark-py` image) writes to `/tmp/graal-lineage/events.jsonl` (emptyDir);
  at the end of the run, `lineage.spark.sh.ftl` reprints as `GRAAL_OPENLINEAGE` the `COMPLETE`/`FAIL` events that
  carry datasets, 20 at most, each under 1 MiB (bash builtins only). Set up for `spark` (local and
  distributed), `hive`, `apachesqoop`, `compare` and `iceberg-migration`; **not** for `pyspark`/`java` low-code, which
  already emits its own event (two namings would create duplicate nodes). `spark.openlineage.*` is reserved for the
  platform; the user's `spark.extraListeners` are merged into a single `--conf`. Image without the jar:
  no listener set up. No route, no token, no egress.
- A lost log (pod collected before the read) loses the run's artifacts, not its state.
- Volumes are bounded; lineage larger than 1 MiB per event is ignored and logged.

## What would change our mind

A need for continuous lineage (streaming) or for a producer external to graal: a `POST /lineage`
compatible with OpenLineage's HTTP transport, authenticated by an application token.
