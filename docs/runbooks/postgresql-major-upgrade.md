# Runbook — upgrading the PostgreSQL major version of a managed warehouse

**Scope**: PostgreSQL warehouses MANAGED by graal (ADR 0100: StatefulSet on the official image; ADR 0119: adopted Zalando
cluster). Decision and design: addendum of 2026-12-16 to [ADR 0100](../adr/0100-managed-warehouses-in-the-customer-namespace.md).
The target is the platform configuration (`managed.images.postgresql`; `zalando.default-version`), never a parameter
of the call. A configuration change touches no existing database.

**Local proof (Docker only)**: `dev/postgres/proof-major-upgrade.sh [17 [18]]` replays the Job's three scripts, extracted from the
code, under its conditions (uid 999, read-only root, no capability), then starts the new major version on `pgdata<N>`
and the old one on `pgdata`. To be run before accepting a new target major version (image `postgres:<N>`).

## Before

1. **Deploy graal-api** with the wanted target (image `postgres:<N>`, `defaultVersion`, the target's Spilo image): existing
   databases do not move, new ones are born in N.
2. **A backup you know you can restore.** Managed database: the volume is kept as is (the copy does not modify it), but take
   a `pg_dumpall` outside the cluster if the database is valuable. Adopted cluster: `adopt.backup_secret` set AND a visible base backup
   (the operation refuses otherwise).
3. **Space**: the managed database requires room for a second copy on its volume (the `precheck` refuses before any write).
4. **Warn**: a managed database is STOPPED during the copy (on the order of the time of a `pg_dumpall` + restore + count).
5. Adopted cluster: the operator's major upgrade mode must be `manual` or `full`, and the configured Spilo image
   must ship the target's binaries (Spilo N: N-3 to N).

## Launch (one database at a time)

```sh
curl -X POST -H "Authorization: Bearer $TOKEN" -H "X-Tenant: $TENANT" "$API/datawarehouses/$ID/upgrade"   # 202
curl -s ... "$API/datawarehouses/$ID" | jq '.status,.version'     # starting → running ; version = the target
```

Managed database, cluster side (read):

```sh
kubectl -n $NS get sts dw-<sig> -o jsonpath='{.metadata.annotations}'        # graal.systems/upgrade-phase
kubectl -n $NS logs job/dw-<sig>-upgrade-<N> -c copy                          # precheck, comparison, "copy: done"
```

The copy prints the comparison (`diff -u`) in case of a discrepancy: nothing is switched over until the Job has succeeded.

## If the copy fails (`status: failed`)

The database is STOPPED on its old major version, intact. Read the Job log, fix (space, missing extension…) then:
- **rerun**: `POST …/upgrade` (removes the Job and the partial copy, starts again);
- **abandon**: `POST …/start` (removes the upgrade, the old database starts again).

## After the switchover: validate, then clean up

The previous directory (`pgdata`) stays on the volume; `graal.systems/previous-image` and `previous-pgdata` keep track of it.
Validate first: client connections, a migration run, business counts, a week of real load.

**Rollback** (only before writes have been taken in N, otherwise they are lost): stop the database, put back
the `previous-image` image on the `database` and `accounts` containers and `PGDATA` to `previous-pgdata`, restart.
**Cleanup** (after validation): delete `pgdata` and the `.graal-upgrade-<N>.ok` markers from the volume with an ephemeral pod in the
namespace. Nothing does it automatically: the space is the price of the rollback.

## Adopted cluster (operator)

`POST …/upgrade` patches `spec.postgresql.version` and `spec.dockerImage`; the operator does the `pg_upgrade` in place (the cluster
must be running). Follow the CR state (`Updating` → `Running`) and `SELECT version()`. Explicit 409 refusal: standby, without
archive, stopped, already at the target. Rolling back an operator `pg_upgrade` is a restore from the archive.
