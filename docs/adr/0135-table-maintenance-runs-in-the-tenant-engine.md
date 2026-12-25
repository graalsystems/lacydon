# ADR 0135 — Lake table maintenance runs in the tenant's SQL engine, on demand

**Date**: 2026-12-24 · **Status**: proposed · **Scope**: backend (`system`, `meta`, engine rules), console (table
page) · **Completes**: ADR 0104 and ADR 0113 (the tenant's Trino on the lake), ADR 0117 (purge).

## Context

A table fed in small batches piles up small data files, snapshots and, after failed writes, files no snapshot
refers to. Reads slow down and storage grows. Iceberg has a procedure for each, and Trino exposes them as
`ALTER TABLE ... EXECUTE`. The platform already runs a Trino per tenant that reads and writes the lake
([ADR 0113](0113-the-tenant-trino-and-its-iceberg-catalog.md)).

## Decision

1. **The tenant's running Trino does the work**, under the engine's write account `graal_writer`, with three
   operations: `optimize` (merge small files), `expire_snapshots`, `remove_orphan_files`. graal-api writes no
   maintenance code of its own on table files. The engine is **never started** for a maintenance.
2. **On demand, asynchronous.** `POST .../tables/{t}/maintenance` queues a request (202); `GET` lists the last ones
   with state, requester, duration and the figures before and after (data files, average size, bytes of the current
   snapshot, snapshots); `DELETE .../maintenance/{id}` cancels one that has not started. **The core schedules
   nothing**: the input port `TableMaintenanceInputPort.enqueue` is there for add-on modules.
3. **One queued or running request per table** (partial unique index, 409), one at a time per tenant (one engine),
   run by the leader replica under a lease with a heartbeat. A lost worker is taken over and resumes after the
   operations already done; after three takeovers the request fails. A lost commit race is run again twice. A
   request that finds no running engine waits, and fails after 24 h.
4. **Rights**: `/catalog/edit` to merge files; `/catalog/delete` for the two operations that destroy history or
   files. Checked before the body is validated.
5. **Retention of at least 7 days**, refused below by the API and by the engine. The engine's floor can be lowered
   by a session property, so the engine rules now **deny** `expire_snapshots_min_retention` and
   `remove_orphan_files_min_retention` on the lake to everybody. An engine deployed before this change receives
   the rule at its next deployment.

   How it was measured: Trino 483 with an Iceberg REST catalog (Polaris 1.8.0) and MinIO, under `graal_writer` and
   the engine's `rules.json`. `EXECUTE expire_snapshots(retention_threshold => '1d')` is refused, and the refusal
   itself names the way round it (`INVALID_PROCEDURE_ARGUMENT`):

   ```
   Retention specified (1.00d) is shorter than the minimum retention configured in the system (7.00d).
   Minimum retention can be changed with iceberg.expire-snapshots.min-retention configuration property or
   iceberg.expire_snapshots_min_retention session property
   ```

   `remove_orphan_files` answers the same with `remove_orphan_files_min_retention`. Before the rule, nothing in
   `rules.json` restricted session properties, so any account allowed to run the procedure could lower the floor.
6. **History is bounded**: finished requests are erased after 180 days
   (`graal.iceberg.maintenance.history-retention-days`, `0` keeps them); a deleted tenant's rows are erased with it.
7. **Switch**: `graal.iceberg.maintenance.enabled` (default on). Off, or without a lake a dedicated engine can
   write to: 501 `feature_disabled`.

`merge_below_mb` is the size **below which** files are merged (Trino's `file_size_threshold`), not a target size.

## Measured

`IcebergMaintenanceLiveTest` (run by hand, `GRAAL_LIVE_TRINO`) on 2026-12-24: the platform's queue, worker and
statements on Trino 483, Polaris 1.8.0, MinIO and PostgreSQL 16, with the engine rules of one tenant. The path to the
engine is plain HTTP there; the TLS and password path is that of the other dedicated-engine queries. Durations are
those of a heavily loaded workstation.

**A table written by 200 single-row INSERTs**, the three operations with 7 days of retention, succeeded in 7.5 s
(28 s on another run):

| Current table          | Before | After |
| ---------------------- | ------ | ----- |
| data files             | 200    | 1     |
| average size (bytes)   | 361    | 1 008 |
| total size (bytes)     | 72 250 | 1 008 |
| snapshots              | 201    | 202   |

Nothing was older than the retention, so nothing was deleted, not even an orphan file planted in the table's
directory. To see what the two destructive operations delete, an `admin` account added to the rules for the
measurement lowered the floor to `0s`. Objects in the table's directory:

| Objects               | 200 INSERTs | after the 7-day run | after `expire_snapshots` 0s | after `remove_orphan_files` 0s |
| --------------------- | ----------- | ------------------- | --------------------------- | ------------------------------ |
| data (`parquet`)      | 201 (1 planted) | 202             | 202                         | 1                              |
| manifests (`avro`)    | 401         | 405                 | 4                           | 4                              |
| metadata (`json`)     | 201         | 202                 | 203                         | 101                            |
| statistics (`stats`)  | 200         | 201                 | 1                           | 1                              |

The snapshots went down to 1 with `expire_snapshots`, but **the merged data files stayed until
`remove_orphan_files`**. Freeing storage takes both.

**A table written during `optimize`**: 105 data files became 4 in 4.7 s, 5 INSERTs committed while the request ran,
none failed and every row was there afterwards.

**Two `optimize` at once** on one table: one succeeds, the other fails with `Failed to commit the transaction during
optimize: Missing required files to delete: ...`, which the worker takes for a lost commit race and runs again.

## Consequences

- Maintenance needs a running Trino and uses its resources while users query it.
- `total_size_bytes` counts the current snapshot only: merged files stay in storage until a later
  `expire_snapshots` past the retention, so merging alone first **increases** the stored volume.
- `$files` and `$snapshots` are read before and after: two more queries per request.
- **The engine rules do not restrain table procedures**: measured, `graal_reader` (catalog `read-only`, `SELECT`
  only) is refused an `INSERT` but allowed all three `EXECUTE`, and its `optimize` did rewrite the files. Trino's
  file access control has no rule for them. No user statement reaches that account with an `ALTER` today (the SQL
  classifier accepts reads only): that classifier, not the rules, is the boundary.

## Alternatives set aside

- **Iceberg actions inside graal-api**: a second engine to size, in the process that serves the API.
- **A Spark job per maintenance**: a cluster start for a few seconds of work, and run tokens to manage.
- **Scheduling in the core**: which tables, how often and at which hour is a policy; the port is enough for a
  module to apply one.
