# ADR 0031 — Dates move to `timestamptz`, and the home-grown `Instant` codec disappears

**Date**: 2026-10-03 · **Status**: proposed (scoping, no code) · **Scope**: `backend/` (Liquibase
changelogs of the nine schemas, `GraalInstantCodec`, `GraalCodecRegistrar`, `AuditActionCursor`,
R2DBC and JDBC connections), `deploy/graal` (`JAVA_TOOL_OPTIONS`) · **Answers**: debt 9 of
`backend/CLAUDE.md` · **Partly replaces**: the "forked codec" reservation of [ADR 0008](0008-boot-4-java-25.md)

## Context

**Measured on 2026-10-03** on the local database (`graal-dev-postgres-1`, database `graal`, schemas `s_*`):

| | |
|---|---|
| `timestamp without time zone` columns | **117** (and not 99, a stale figure from `backend/CLAUDE.md` and the codec's javadoc): `s_system` 58, `s_iam` 18, `s_billing` 15, `s_meta` 10, `s_firewall` 4, `s_notification` 4, `s_support` 4, `s_tenant` 4 |
| `timestamp with time zone` columns | **3**: `s_system.job_schedule.{next_fire_at, last_fired_at, updated}` (R2.3 scheduler, which binds `OffsetDateTime`s in UTC for this reason) |
| Total size of the tables concerned | **4.3 MB** locally. Dev and prod: **not measured** |
| Server `TimeZone` | `UTC` locally, `Etc/UTC` on the **dev** Spilo (`show timezone`). Prod: **not read** (rule: no reading of prod) |
| JVM time zone | UTC forced by **`GraalApplication.main()`** (`TimeZone.setDefault(UTC)`, since c4c3a57e, 2026-09-30) and by the chart (`-Duser.timezone=UTC` in `JAVA_TOOL_OPTIONS`). Integration tests (failsafe) set `-Duser.timezone=UTC`; **surefire does not**. Real-context tests go through `main()` (`useMainMethod = ALWAYS`); unit and repository tests, and contexts started by `GraalApplication.application()` (part of `FeatureFlagsContractTest`), do **not**: they take the workstation's time zone, or the one an earlier `main()` set in the same JVM — dependent on test order |
| `TimeZone` of R2DBC and JDBC sessions | **not set** by graal-api: the server's |
| `now()` / `current_timestamp` on the SQL side | **none** in the code or in the changelogs: all dates come from Java (`InstantFactory`) |

How it holds today. `GraalInstantCodec` (registered at the head of the R2DBC registry) sends an
`Instant` with OID `TIMESTAMP` (1114), as UTC text: **writing** does not depend on the server.
**Reading** converts the zone-less value to an `Instant` with `ZoneId.systemDefault()`, hence the
**JVM** time zone. Correctness relies on three invariants that nothing checks:

1. **the JVM runs in UTC** — true for every startup through `main()` (production, `dev/api-image.sh`,
   real-context tests); **not guaranteed** outside `main()`: unit and repository tests under
   surefire on a workstation in `Europe/Paris`, a context started by `application()`, any other future
   entry point. There, every date read back is **shifted by one or two hours**, with no error;
2. **nobody writes `now()` in SQL** — the first `default now()` or `where created < now() - interval …`
   would depend on the session's `TimeZone`;
3. **an `Instant` bound to a `timestamptz` column** goes through an assignment cast that
   depends on the session's `TimeZone`: that is why `job_schedule` bypasses the codec with
   `OffsetDateTime`s, and why `AuditActionCursor` encodes its cursor as zone-less text instead
   of a decoded `Instant`.

The codec also lives in the package `io.r2dbc.postgresql.codec` (package visibility of
`AbstractTemporalCodec`): every r2dbc-postgresql upgrade can break it.

## Decision

**All date columns of the `s_*` schemas move to `timestamptz` in a single version,
then the home-grown codec is removed.** Steps, in this order, each shippable and verifiable on its own:

1. **Remove the implicit invariants, before the migration** (small code lot):
   - `GraalInstantCodec` **decodes in `ZoneOffset.UTC`**, no longer in `ZoneId.systemDefault()`: it
     already writes in UTC, reading stops depending on the JVM time zone, whatever the entry
     point (the `TimeZone.setDefault` of `main()` stays, for the rest of the code);
   - surefire sets `-Duser.timezone=UTC` like failsafe, so that tests no longer depend on
     execution order or on the workstation;
   - the **R2DBC and JDBC** connections (Liquibase, `ReplicaBus`, `LeaderElection`) impose
     `TimeZone=UTC` on the session, independently of the server and the JVM: startup option
     `options` on the r2dbc-postgresql side, `SET TIME ZONE 'UTC'` on open on the JDBC side — not
     `options=-c TimeZone=UTC`, which the `TimeZone` parameter sent by pgjdbc (the JVM's)
     overrides (measured on 2026-10-03). This is what makes the transition safe (step 4).

   **Done on 2026-10-03** (branch `fix/dates-utc`, `UtcEverywhereContextTest`: red on main —
   date read back `11:00Z` instead of `12:00Z`, JDBC session in `Europe/Paris` — green afterwards).
   **Correction of the same day**: on the R2DBC side, the option had no effect — `R2dbcConfiguration` short-
   circuited the autoconfiguration (and graal-api had **no pool**); the UTC came from the driver, which
   sends the JVM time zone. Effective since `fix/delais-base` (2eb44025), with a real pool and
   session `lock_timeout`/`statement_timeout`.
2. **Liquibase migration, one changeset PER TABLE** (`<schema>-updates-…-timestamptz-<table>`):
   `ALTER TABLE … ALTER COLUMN … TYPE timestamptz USING <col> AT TIME ZONE 'UTC'`, all the
   columns of a table in **one** `ALTER TABLE` (a single rewrite per table), preceded in the
   same changeset by `SET LOCAL lock_timeout = '10s'`: the migration does not wait indefinitely for a
   long application transaction (it fails, and is replayed at the next deployment). **Not one
   changeset per schema**: Liquibase runs each changeset in ONE transaction, the locks and
   the old copy of each table would be held until the whole schema commits (measurements below). The property
   `timestamp.type` moves to `timestamptz` for future changesets; the `mssql` entry
   (`datetime2`) is removed — graal only targets PostgreSQL. **Rollback written**:
   `TYPE timestamp USING <col> AT TIME ZONE 'UTC'`, replayed on the test bench (schema only, synthetic data) before being accepted.
3. **Guard**: a real-context test (`guards` execution) requires **0**
   `timestamp without time zone` columns in `s_*` after migrations — otherwise the next table created with
   a hard-coded `type="timestamp"` reopens the debt.
4. **Removal of the codec, in the same version as the migration**: `GraalInstantCodec` and
   `GraalCodecRegistrar` deleted; the native codec binds `Instant` as `TIMESTAMPTZ` (1184), exact
   whatever the time zone. `AuditActionCursor` goes back to an `Instant`; the `OffsetDateTime`s of
   `job_schedule` remain valid. **During the deployment** with two replicas (debt 23), an
   old replica still writes with OID 1114 into a column already `timestamptz`: the assignment
   cast follows the session, which step 1 set to UTC — the value is correct.
5. **Verification before dev, then before prod**:
   - **never a copy of dev or prod data** (accounts, emails, encrypted secrets: a
     local copy is a data exfiltration): the bench below runs on the schema only and synthetic
     volumes; the equality of `extract(epoch from col)` before/after, row by row, is checked
     on this synthetic data, then on dev after deployment by sampling;
   - the **real counts** come from Vincent, on dev and in prod (statistics reads only):
     `select schemaname, relname, n_live_tup, pg_size_pretty(pg_total_relation_size(relid)) from
     pg_stat_user_tables where schemaname like 's\_%' order by pg_total_relation_size(relid) desc;`;
   - dev: ordinary deployment (ArgoCD), then `seed --check` and the real run of act 4;
   - prod: **action for Vincent**, with a backup (snapshot of the Zalando cluster) just before, and the
     duration estimated by the bench (≈ 10 s per GB rewritten) applied to the real sizes as an order of magnitude of the window.

## Measurements (bench of 2026-10-03, no real data)

**Bench**: disposable PostgreSQL 16 (`postgres:16-alpine`, development workstation, load average 5 to 6
during the measurement — k3d was running), `main` schema (`pg_dump --schema-only` of stack A, no
rows), the **70 tables** that carry the 117 columns filled by `generate_series` (`md5`
text, integers, spread-out dates; 2 foreign keys removed and audit triggers disabled
for filling). Each measurement holds the lock `/tmp/graal-pile-a.lock` (machine alone). The
absolute durations depend on the disk: the **ratio** (≈ 10 s per GB rewritten) is what transposes.

**A — one `ALTER TABLE` per transaction (one changeset per table)**:

| Rows per table | Size of the 70 tables | Sum of the 70 `ALTER`s | Longest table |
|---|---|---|---|
| 10⁴ | 270 MB | 3.2 s | `s_iam.audit_action`: 0.1 s (8.9 MB) |
| 10⁵ | 2.7 GB | 21 s | `s_system.event`: 0.7 s (77 MB) |
| 10⁶ | 26.7 GB | 262 s | `s_iam.audit_action`: 8.8 s (893 MB) |

Each table is only locked (`ACCESS EXCLUSIVE`) for the duration of **its** `ALTER`; extra disk
peak = the biggest table being rewritten (< 1 GB at 10⁶).

**B — one changeset per schema (one transaction for the whole schema), at 10⁶ rows per table**:

| Schema | Tables | Transaction duration (locks held) | Disk: before → peak → after | WAL written |
|---|---|---|---|---|
| `s_system` | 32 | 136 s | 25 → 38 → 25 GB | 13 GB |
| `s_iam` | 11 | 45 s | 26 → 30 → 26 GB | 4.5 GB |
| `s_meta` | 6 | 26 s | 26 → 28 → 25 GB | 2.3 GB |
| `s_billing` | 8 | 25 s | 26 → 29 → 26 GB | 2.6 GB |
| `s_tenant`, `s_support`, `s_firewall`, `s_notification` | 3–4 | 5 to 7 s | +1 GB | 0.6 to 0.8 GB |

In mode B, the **32 tables of `s_system`** stay locked for 136 s, and the old copy of each one
stays on disk until commit (+13 GB). The WAL written is the same in both modes (≈ the size
rewritten, ≈ 27 GB at 10⁶): it weighs on WAL-G archiving and on a replica.

**A concurrent query** (another session, during an `ALTER` held for 12 s): without a timeout, the
`SELECT` **waits** for the end of the transaction (11.2 s); with `lock_timeout = 1s`, it fails in 1.1 s
(`canceling statement due to lock timeout`, SQLSTATE `55P03`). Since 2eb44025, graal-api carries
`lock_timeout = 5s`: a query on a table being migrated returns **503 `DATABASE_BUSY`**
after 5 s, the other tables are served (`DatabaseTimeoutsContextTest`).

**Effect on graal-api during the migration**, depending on how it is run:

| | 1 replica (today) | 2 replicas |
|---|---|---|
| Migration at pod startup (today) | API **down** for the whole duration (`maxSurge: 0`). The `startupProbe` allows 30 × 10 s = **5 min**, startup included: beyond that, the pod is killed, the ongoing migration cancelled, and it restarts **in a loop** (at 10⁶ rows per table, 262 s of migration: at the limit) | The other pod serves; a table being rewritten returns 503 during its `ALTER` (mode A: a few seconds per table; mode B: up to 136 s for all of `s_system`) |
| ArgoCD PreSync Job | The old pod **serves during the migration** (503 table by table), then the rollout | Same |

## Running the migration: two options (Vincent decides)

| | **Option 1 — `startupProbe` margin** | **Option 2 — ArgoCD `PreSync` Job** |
|---|---|---|
| Principle | `failureThreshold` of the `startupProbe` raised to the measured duration × 3 (on these measurements: 90 × 10 s = 15 min); migrations stay at graal-api startup | A `PreSync` hook `Job` launches the graal-api image in **migration-only mode** (`GraalMigrations`, then exit), before the rollout; a Job failure **blocks the sync** |
| Outage with 1 replica | the whole migration duration | none, apart from 503 table by table |
| Cost | one value in `values.yaml` | a "migrate and exit" entry mode in `GraalApplication`, a `Job` template (PSA restricted, same `envFrom` as the API, no Secret of its own), the hook and its cleanup (`hook-delete-policy`), an admission rule to check on the paved road |
| Risk | a really stuck startup is seen 15 min later; the next version's migration stays coupled to startup | the old code runs against the new schema during the rollout — accepted here (step 4: session in UTC) but to be rechecked for every non-additive changeset; two execution paths for migrations to maintain (Job and startup, or remove the startup one) |
| Reversibility | immediate | removing the hook puts the migration back at startup |

**Recommendation**: mode A (one changeset per table, migration `lock_timeout`) in both cases;
option 1 for this migration if the prod counts put it under 5 minutes with margin, option 2
otherwise — and in all cases before moving to 2 replicas in prod.

## Options set aside

- **Status quo + guards only (step 1 without the rest)**: cheap and useful, but keeps the codec in
  a third-party package, the workarounds (`job_schedule`, audit cursor) and semantics that every
  external reader (psql, a BI tool plugged into the database) has to guess. Kept as the **first
  step**, not as an end.
- **Column-by-column migration, over several versions**: an R2DBC codec chooses by **Java
  type**, not by column; a lasting mixed state would force binding `Instant` differently depending on the
  table, or relying entirely on the session `TimeZone` — exactly the implicit invariant
  we want to remove.
- **`LocalDateTime` everywhere on the Java side**: moves the problem into 117 domain fields, and the
  `Instant`s of the REST contract would still have to be converted by hand.

## Consequences

- `ALTER COLUMN … TYPE` rewrites each table under an `ACCESS EXCLUSIVE` lock: the tables are
  small locally (4.3 MB); the bench gives ≈ 10 s per GB rewritten (see "Measurements"), the real duration
  follows the sizes of dev and prod, to be obtained from Vincent. Migrations are already serialized between replicas (`pg_advisory_lock`, debt 23).
- The values read back are identical (same instant); the API JSON does not change (`Instant`
  ISO-8601 in `Z`); no contract change.
- A value written by hand in SQL without a time zone is now interpreted in the session's `TimeZone`
  (UTC by step 1) instead of being taken as UTC by construction.

## What would change our mind

- **A prod database far larger** than the dev one, to the point that the rewrite under
  lock exceeds an acceptable window: then migrate table by table, with
  `TimeZone=UTC` imposed on sessions (step 1) as the only guarantee during the mixed state.
- **An external reader of the `s_*` schemas** that expects zone-less `timestamp`s: list it and
  migrate it first, or expose a view to it.
- **r2dbc-postgresql offering a public, maintained `Instant` → `TIMESTAMP` codec**: step 4
  would lose its maintenance benefit, not its semantic benefit.

## Not verified

The `TimeZone` and volume of the **prod** database; the number of columns on dev and prod (the seed
contexts differ, see debt 12); the real duration on the dev and prod disks (the bench
runs on a loaded workstation, on synthetic data); option 2 is neither written nor tried; the
behavior of tools that would read the `s_*` schemas directly (none known to date).
