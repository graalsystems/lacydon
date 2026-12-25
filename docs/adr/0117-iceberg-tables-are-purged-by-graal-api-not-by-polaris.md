# ADR 0117 — Iceberg tables are purged by graal-api, with bounds, and never again by Polaris

**Date**: 2026-11-12 · **Status**: proposed · **Scope**: `backend/app` (`system.iceberg`: relay, purge queue and
loop; `system.sql`: `replace` output of a SQL job), changelog `job-updates-2026-11-12-iceberg-table-purge`,
Polaris catalog (`polaris.config.drop-with-purge.enabled`), tenant metadata `iceberg-table-purge` ·
**Closes** [#446](https://github.com/graalsystems/lacydon/issues/446) (gap DP-4) · **Amends**
[ADR 0087](0087-iceberg-catalog-polaris-rather-than-lakekeeper.md): §2 (purge on DROP is no longer enabled on the
catalog) and graal-api's use of the `POLARIS_S3_*` keys (they are now also used to delete, under a session policy
bounded to the table).

## Context

On 2026-10-29 on dev, several `DROP TABLE … PURGE` from a single tenant (`retail-extraction`, ~1,300 files per table)
made **all** tenants fail: Iceberg commits in 500 (`CommitStateUnknownException`), `DELETE` in 503
(`iceberg.polaris unreachable`, graal-api's relay), reconciler failing; 50 connections from Polaris to the RGW in
`CLOSE_WAIT`; back to normal only after recreating the pod (#446). An agent driving graal through MCP can trigger the
same thing (`upload_code` + `run_job` of a `purge_table` script).

### Diagnosis, proven (2026-11-12)

Reproduced on `apache/polaris:1.8.0` with `--cpus=1 --memory=1g` (the chart's limit) with a MinIO: three tables of 1,300
files purged by pyiceberg while another tenant commits. Read in the sources of Polaris 1.8.0, Iceberg 1.11.0 and
httpcore 4.4.16 (the versions in the image), and confirmed by a thread dump (`jcmd 1 Thread.dump_to_file -format=json`).

1. **The pool**: that of the AWS SDK v2 **Apache** HTTP client used by Polaris's `S3FileIO`, **50 connections** by
   default, acquisition timeout 10 s. Iceberg 1.11 **shares** it between ALL the `S3FileIO` of the process with the same
   HTTP configuration (`HttpClientCache`, key = HTTP parameters, not the tenant, nor the table, nor the credentials). So
   it is **a single pool for all of Polaris**: the cleanup tasks AND the writing of the `metadata.json` of every commit,
   of every tenant.
2. **Why a purge exhausts it**: `ManifestFileCleanupTaskHandler` starts **one virtual thread per file** of the manifest
   (`Executors.newVirtualThreadPerTaskExecutor()`, unbounded). Beyond 50 deletions in flight, a thread waiting for a
   connection goes to sleep in `AbstractConnPool$2.get` of httpcore 4.4.16, **inside a `synchronized`**: on the image's
   JDK 21, it **pins** its carrier (`VirtualThread.parkOnCarrierThread`). With one CPU, the carriers (2 measured) are all
   pinned by waiting threads; the 50 threads that **hold** a connection (response received, waiting to resume) are never
   rescheduled and never give it back; the storage closes the idle connection: `CLOSE_WAIT`. Each wait lasts 10 s, then
   the next one pins again: with 3,874 threads queued, the exhaustion is nearly permanent.
   Measured dump: 3,874 virtual threads in the deletion executor, **2 carriers pinned** in `AbstractConnPool`,
   **50 threads holding a connection** parked on a socket read, 3,782 never started; **50 connections in `CLOSE_WAIT`** to
   the S3 port — exactly the reading from dev.
3. **Why it is global**: a commit from any tenant (Quarkus worker thread, not virtual) waits for a connection from the
   same pool, fails after 10 s (`SdkClientException: Timeout waiting for connection from pool` →
   `CommitStateUnknownException`, 500); graal-api's relay, for its part, waits up to 2 min for Polaris then returns 503.
   The test bench saw tenant B **blocked for more than two minutes** as soon as A's purge started.
4. graal-api's pool (relay, 64 connections) is not the cause: it suffers from Polaris's waiting.

What Polaris 1.8.0 lets you tune is not enough: `polaris.tasks.max-concurrent-tasks` bounds the tasks, not the fan-out of
ONE manifest (1,300 threads for a single one); enlarging the pool (`http-client.apache.max-connections`) pushes the
threshold back without removing it, and the pool would stay shared; JDK 24 (JEP 491, no more pinning on `synchronized`)
is not in the upstream UBI image and would in any case still let one tenant's purge occupy everyone's pool. Fixing Polaris
means a fork (the derived image of ADR 0087 only changes `ca-certificates`).

## Options considered

| Option | Isolates tenants? | Cost | What remains |
|---|---|---|---|
| A. Tune Polaris (tasks, pool, JDK) | No (see above) | low | the shared pool, the fan-out per manifest |
| B. Fix Polaris (bounded executor) in the derived image | Yes for the purge, not for the shared pool | a Java fork to maintain at every version | to be proposed upstream (ticket drafted below) |
| C. Forbid all purges | Yes | low | orphan files forever; `DROP TABLE` from Trino broken (Trino 483 ALWAYS purges on DROP on a REST catalog, `TrinoRestCatalog#dropTable`, checked with `javap`) |
| **D. graal-api purges instead of Polaris** (chosen) | **Yes**: Polaris never purges again; the purge has its own client, with no shared pool | ~1 d, one table, one loop | files referenced outside the table's location remain (as with Polaris's bounded purge) |

## Decision

1. **Polaris no longer purges.** The `graal` catalog carries `polaris.config.drop-with-purge.enabled=false`
   (`PolarisCatalog.DROP_WITH_PURGE_VALUE`); reconciliation sets it back if someone changes it. Polaris answers **403** to
   any purge request, whatever the client (relay off, `runRelay: false`, the platform's Trino): no path creates a cleanup
   task anymore.
2. **The relay rewrites the purge** (`IcebergPolarisRelay`): a `DELETE …/tables/<t>?purgeRequested=true` (pyiceberg
   `purge_table`, Spark `DROP TABLE … PURGE`, `DROP TABLE` from a dedicated Trino) goes to Polaris as
   `purgeRequested=false`, under the client's token (Polaris judges `TABLE_DROP`). The table is read BEFORE, under
   graal-api's administration account (`metadata-location`, `location`); if Polaris accepts the DROP, the purge is queued,
   otherwise nothing.
3. **The `replace` output of a SQL job on the platform's Trino** (the only DROP that graal-api composes on a Trino that
   talks to Polaris directly) goes through graal-api in `rest` mode: DROP without purge through the Polaris API, purge
   queued, AFTER the read check (`IcebergTableDropAdapter`).
4. **The queue**: `s_system.iceberg_table_purge` (one row per table, `done`/`failed` kept). **The loop**
   (`IcebergPurgeWorker`, each replica): at most one purge per tick (`interval` PT5S), taken under a lease renewed at each
   batch (`FOR UPDATE SKIP LOCKED`), **only one purge in progress per tenant** across all replicas; failure → retry after
   1, 2, 4… min (≤ 1 h), beyond `max-attempts` (5) or on a refusal → `failed`, ERROR log, files left.
5. **The purge** (`IcebergTablePurger`): an S3 client **dedicated to the purge** (`UrlConnectionHttpClient`, no pool shared
   with Polaris or with the rest of graal-api), **one request at a time**, `DeleteObjects` in batches of 500 keys, **at
   most 500 objects/s** per replica (`graal.iceberg.purge.*`); Iceberg's order (`CatalogUtil#dropTableData`): data (if
   `gc.enabled`), manifests, lists, previous metadata, statistics, and the current `metadata.json` **last** (a retry reads
   what is left; absent = already done). **Nothing outside the table**: the location must be strictly under
   `[<prefix>/]t_<tenant>/`, any key outside `<table>/`, in another bucket or with a `.`/`..` segment is counted and left.
   With STS (dev, prod), the SESSION policy also tells the storage: `s3:GetObject` under the tenant,
   `s3:DeleteObject` under the table, nothing else. If the RGW refuses `DeleteObjects` under this policy (it may evaluate
   it against the bucket ARN), the purge switches on its own to object-by-object deletion.
6. **The tenant's rule**: metadata `iceberg-table-purge` (set by the PLATFORM administrator, like all tenant metadata),
   otherwise `graal.iceberg.purge.default-policy` (`allowed`):
   - `allowed`: whoever can delete the table (`/catalog/delete`, `TABLE_DROP` in Polaris) can purge it;
   - `admins`: a purge requested by a run whose identity does not have `/tenant/admin` (judged by graal's RBAC, groups
     included, under the run's identity) gets **403 before any call to Polaris**; a DROP without purge is still allowed;
   - unknown value: `admins` (fail closed, WARNING log).
   A dedicated warehouse's engine is not subject to it: its DROP is the `replace` output that graal-api composes after
   checking the launcher's `/catalog/delete`.
7. **MCP**: the server has **no tool** that drops or purges a table (checked on 2026-11-12, `web/apps/mcp/src/tools`). An
   agent's only path is a run (`upload_code` + `run_job`), which goes through the relay: same bounded queue, same `admins`
   rule. `run_job` and `upload_code` stay what they are; nothing is added to the tool catalog.

## Consequences

- **Iceberg semantics preserved**: Polaris's purge was already asynchronous (task); the client receives the same 204.
- **What is not deleted**: a file referenced outside the table's location (`write.data.path` elsewhere, forged manifest)
  remains — this was already the case with Polaris's purge, bounded to the location by its STS credentials. A commit that
  slips in between the read and the DROP leaves its files (orphans, never someone else's).
- **graal-api deletes** with Polaris's RGW account (`POLARIS_S3_*`), under a session policy bounded to the table: an
  accepted deviation from ADR 0087 ("to READ, never to write"). The bucket's STS role must allow `s3:DeleteObject`, which
  it already does for Polaris.
- **A client that reaches Polaris without the relay** (`runRelay: false`) gets 403 on a purge: it can do a plain DROP, its
  files remain. This is intended: no purge must reach Polaris's pool.
- **Throughput**: 1,300 files ≈ 3 s; 1 million ≈ 35 min per replica (lease renewed at each batch). The files of a dropped
  table stay visible in the bucket until then (not readable through the catalog).
- **Observability**: logs (`Purge Iceberg : …` at INFO, ERROR for an abandonment) and the table itself (`status`,
  `deleted_objects`, `last_error`). No metric yet.
- **Upstream ticket** (drafted, not filed — Vincent's action): "Polaris 1.8.0: `ManifestFileCleanupTaskHandler` starts one
  virtual thread per file against the shared S3 HTTP pool (Iceberg `HttpClientCache`, 50); on JDK 21, threads waiting for
  a connection get pinned in `AbstractConnPool$2.get` (httpcore 4.4.16, `synchronized`) and starve those holding it:
  pool exhausted for the whole process, connections in `CLOSE_WAIT`. Reproduction: purge of 3 tables × 1,300 files with
  `--cpus=1`. Proposal: bounded (configurable) executor for deletions, or batch deletion
  (`SupportsBulkOperations`)."

## Evidence

| # | Evidence | Status |
|---|---|---|
| 1 | Reproduction on Polaris 1.8.0 `--cpus=1`: 50 `CLOSE_WAIT`, thread dump (2 pinned carriers, 50 threads holding a connection, 3,874 threads) | done (2026-11-12, throwaway pyiceberg test bench) |
| 2 | `IcebergPurgeIsolationLiveTest` (`dev/lock.sh heavy 40m -- dev/smoke/purge-isolee.sh`): before / after, table below | done (2026-11-12, 257 s, green) |
| 3 | `IcebergTablePurgerMinioTest` (real Iceberg table, real MinIO, STS) · `IcebergPolarisRelayPurgeTest` · `IcebergPurgeWorkerOnPostgresTest` · `PolarisCatalogTest` | done |
| 4 | `cd backend && ./mvnw -T1C verify` (2026-11-12, 43 min) | guards 486/0, integration 94/0, unit 3,445 of which 3 red, all `HttpConnectionProbeOAuthTest` ("API unreachable": the probe targets the workstation's IPv4 address, unreachable here; same red on the same day in another worktree, unrelated to this workstream) |
| 5 | On dev: a real purge from a run, `drop-with-purge=false` read back in Polaris, `done` row | to do (after merge and sync, Vincent's action) |
| 6 | RGW of `data`: `DeleteObjects` under the session policy (otherwise object-by-object fallback, to be read in the log) | to do |

### Before / after, measured (2026-11-12, `IcebergPurgeIsolationLiveTest`)

Polaris 1.8.0 `--cpus=1 --memory=1g`, MinIO; A drops with purge 3 tables of 1,300 files (3,912 objects); B does a
load + an append every 200 ms, at most 15 s per operation; 10 s of baseline, then 75 s of observation.

| | B before the purge | B during and after (75 s) | B's p95 | Polaris → S3 `CLOSE_WAIT` | "Timeout waiting for connection from pool" | A's objects remaining |
|---|---|---|---|---|---|---|
| **before** (Polaris purges, `drop-with-purge=true`) | 24 ok / 0 failures | **3 ok / 5 failures** (15 s timeout exceeded) | 799 ms | **50** | 8 | 3,852 |
| **after** (graal-api purges, Polaris on `false`) | 23 ok / 0 failures | **193 ok / 0 failures** | 285 ms | 1 | 0 | **0** |

A first pass (same day) had given 2 ok / 5 failures before and 195 ok / 0 failures after, and had found a defect in the
loop (slot freed after the completion signal: a tick chained right away found it taken), fixed before this pass.

## What would change our mind

- **Polaris bounds its deletions** (bounded executor, or batches) and runs on a JDK ≥ 24: the purge could go back to
  Polaris — graal-api's queue would remain useful for the `admins` rule and the capped per-tenant throughput.
- **The RGW also refuses single-object deletion** under the session policy: widen the policy to the tenant's prefix
  (graal-api's bound remains), or delete with the account without a session.
- **A need for synchronous purge** (compliance: "the data is deleted when the response arrives"): wait for the `done` row
  on the client side, do not change the queue.

## Addition of 2026-12-25: the purge of a whole tenant

Deleting a tenant removed its objects and rows and left its lake: namespace, tables, principals and roles in Polaris,
rows of the JDBC catalog, and every file under `t_<tenant>/`. It now goes with the tenant, after its warehouses, jobs,
workspaces and streams and before its projects (`TenantLakeInputPort`, `IcebergTenantLake`).

- **One row of the same queue** stands for all the files: `table_name` is `*`, `table_location` the tenant's prefix. The
  same worker, rate, lease, retries and states apply. It is queued first, so that an interrupted removal never leaves
  files that nothing remembers.
- **Bounds**: the prefix is computed from the tenant's identifier and the row must hold exactly that, slash included,
  otherwise it is refused (terminal); only objects last modified before `requested_at` are deleted; a key with a `.` or
  `..` segment is left and counted. With STS, the session of this purge only lists and deletes under the prefix
  (`s3:ListBucket` conditioned on `s3:prefix`); the session of a table purge does not change.
- **In both catalog modes**: the worker now also runs in `jdbc` mode, on the `warehouse` with the account of the JDBC
  catalog; in `rest` mode on the storage profile of Polaris with its account; failing its own, each takes the other's.
- **Catalog**: in Polaris the principals go first, then tables without purge, views and namespaces, deepest first, then
  the roles by their exact names (the prefix `t_ab__` would also match the namespace of a tenant `ab--cd`). In the JDBC
  catalog, the rows of the namespace and of its children, compared with `=` and `starts_with`, never `LIKE`. In `rest`
  mode without an account for the JDBC catalog, there is none and nothing is asked of it.
- **A failure does not stop the deletion of the tenant**: it is logged as ERROR with what remains. A Polaris that does not
  answer leaves its entries behind, to be removed by hand: the tenant no longer exists to call the deletion again.
- **Limits**: versions of a versioned bucket and unfinished multipart uploads are not erased; Polaris 1.8.0 keeps in its own
  database one task row per role dropped, which names the role (`entityCleanup_*`, no API removes it); the other replicas keep in
  memory that the namespace of the tenant exists until they restart, which matters only for a tenant created again with
  the same identifier.
